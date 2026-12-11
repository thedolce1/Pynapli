package com.pynapli.server.admin

import com.pynapli.server.moderation.ModerationException
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.testServerConfig
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SEC-2 review: the production admin MFA store (three Lua scripts over Lettuce `eval`) against the
 * shared Redis test container. Every test uses a fresh actor id, because the keys outlive a run by up
 * to 15 minutes in the shared Redis.
 */
class RedisAdminMfaAttemptStoreIntegrationTest {
    @Test
    fun fiveAttemptsAreReservedAndTheSixthIsRefusedWithinABoundedWindow() =
        runBlocking {
            PynapliTestDatabase.redisCache().use { redis ->
                val store = RedisAdminMfaAttemptStore(redis)
                val actor = freshActor()

                repeat(5) { attempt -> assertTrue(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS), "attempt ${attempt + 1}") }
                assertFalse(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS), "the sixth is refused")
                assertEquals("5", redis.commands.get(store.attemptKey(actor)), "a refused attempt is not counted")

                val ttl = redis.commands.ttl(store.attemptKey(actor))
                assertTrue(ttl in 1L..WINDOW_SECONDS, "the lockout ends: ttl=$ttl")
            }
        }

    @Test
    fun releasingGivesAnAttemptBackAndNeverGoesBelowZero() =
        runBlocking {
            PynapliTestDatabase.redisCache().use { redis ->
                val store = RedisAdminMfaAttemptStore(redis)
                val actor = freshActor()

                // Releasing with nothing reserved writes nothing (and never a negative count).
                store.releaseAttempt(actor)
                store.releaseAttempt(actor)
                assertNull(redis.commands.get(store.attemptKey(actor)))

                assertTrue(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS))
                assertTrue(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS))
                store.releaseAttempt(actor)
                assertEquals("1", redis.commands.get(store.attemptKey(actor)))
                store.releaseAttempt(actor)
                store.releaseAttempt(actor)
                store.releaseAttempt(actor)
                assertEquals("0", redis.commands.get(store.attemptKey(actor)), "floored at zero")
                val ttl = redis.commands.ttl(store.attemptKey(actor))
                assertTrue(ttl in 1L..WINDOW_SECONDS, "a released key still expires: ttl=$ttl")

                // From zero, exactly five reserves fit again.
                repeat(5) { assertTrue(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS)) }
                assertFalse(store.reserveAttempt(actor, MAX_ATTEMPTS, WINDOW_SECONDS))
            }
        }

    @Test
    fun aStepIsClaimedOnceAndNeverBelowTheLastAcceptedOne() =
        runBlocking {
            PynapliTestDatabase.redisCache().use { redis ->
                val store = RedisAdminMfaAttemptStore(redis)
                val actor = freshActor()
                val step = 56_666_666L

                assertTrue(store.claimStep(actor, step, STEP_TTL_SECONDS), "a new step is accepted")
                assertFalse(store.claimStep(actor, step, STEP_TTL_SECONDS), "the same step is a replay")
                assertFalse(store.claimStep(actor, step - 1, STEP_TTL_SECONDS), "an older step is a replay")
                assertTrue(store.claimStep(actor, step + 1, STEP_TTL_SECONDS), "the next step is accepted")
                assertEquals((step + 1).toString(), redis.commands.get(store.stepKey(actor)))

                val ttl = redis.commands.ttl(store.stepKey(actor))
                assertTrue(ttl in 1L..STEP_TTL_SECONDS, "the step memory expires: ttl=$ttl")
            }
        }

    @Test
    fun theGuardOverRedisAcceptsACodeOnceAndLocksAfterFiveWrongCodes() =
        runBlocking {
            PynapliTestDatabase.redisCache().use { redis ->
                val store = RedisAdminMfaAttemptStore(redis)
                val actor = freshActor()
                val now = 1_700_000_000L
                val config =
                    testServerConfig().copy(
                        adminMfaEnforced = true,
                        adminRoles = mapOf(actor to ADMIN_ROLE_SENIOR),
                        adminMfaSecrets = mapOf(actor to SECRET),
                    )
                val guard = AdminMfaGuard(config, store, nowSeconds = { now })
                val code = AdminTotp.generate(SECRET, now)

                guard.requireValidCode(actor, code)
                assertEquals("0", redis.commands.get(store.attemptKey(actor)), "a right code gives its attempt back")
                assertEquals("ADMIN_MFA_CODE_REUSED", assertFailsWith<ModerationException> { guard.requireValidCode(actor, code) }.code)

                val validNow = (-1..1).map { AdminTotp.generate(SECRET, now + it * 30) }.toSet()
                val wrong = listOf("000000", "111111", "222222", "333333").first { it !in validNow }
                repeat(5) {
                    assertEquals("ADMIN_MFA_REQUIRED", assertFailsWith<ModerationException> { guard.requireValidCode(actor, wrong) }.code)
                }
                // Locked: even the right code for the next step is refused until the window ends.
                val nextCode = AdminTotp.generate(SECRET, now + 30)
                val guardLater = AdminMfaGuard(config, store, nowSeconds = { now + 30 })
                assertEquals("ADMIN_MFA_LOCKED", assertFailsWith<ModerationException> { guardLater.requireValidCode(actor, nextCode) }.code)
            }
        }

    private fun freshActor(): String = "mfa-it-" + UUID.randomUUID()

    private companion object {
        const val MAX_ATTEMPTS = AdminMfaGuard.MAX_FAILURES
        const val WINDOW_SECONDS = AdminMfaGuard.FAILURE_WINDOW_SECONDS
        const val STEP_TTL_SECONDS = AdminMfaGuard.STEP_MEMORY_SECONDS
        const val SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
    }
}
