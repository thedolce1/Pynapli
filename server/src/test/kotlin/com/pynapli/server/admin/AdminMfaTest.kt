package com.pynapli.server.admin

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.ModerationException
import com.pynapli.server.testsupport.InMemoryAdminMfaAttemptStore
import com.pynapli.server.testsupport.testAdminMfaGuard
import com.pynapli.server.testsupport.testServerConfig
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminMfaTest {
    private val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
    private val now = 1_700_000_000L

    @Test
    fun offIsAlwaysSatisfied() {
        assertTrue(adminMfaSatisfied(config(enforced = false), "ops", code = null, nowSeconds = now))
    }

    @Test
    fun enforcedRequiresAValidCodeForAConfiguredActor() {
        val config = config(enforced = true, secrets = mapOf("ops" to secret))
        val code = AdminTotp.generate(secret, now)
        assertTrue(adminMfaSatisfied(config, "ops", code, now))
        assertFalse(adminMfaSatisfied(config, "ops", code = null, nowSeconds = now)) // no code presented
        assertFalse(adminMfaSatisfied(config, "ops", "000000", now)) // wrong code
        assertFalse(adminMfaSatisfied(config, "stranger", code, now)) // actor has no secret
    }

    @Test
    fun aCodeIsAcceptedOnceThenRefusedAsAReplay() =
        runBlocking {
            val guard = testAdminMfaGuard(config(enforced = true, secrets = mapOf("ops" to secret)), nowSeconds = { now })
            val code = AdminTotp.generate(secret, now)

            guard.requireValidCode("ops", code)
            assertEquals("ADMIN_MFA_CODE_REUSED", assertFailsWith<ModerationException> { guard.requireValidCode("ops", code) }.code)
        }

    @Test
    fun anOlderStillValidCodeIsRefusedOnceANewerStepWasUsed() =
        runBlocking {
            val guard = testAdminMfaGuard(config(enforced = true, secrets = mapOf("ops" to secret)), nowSeconds = { now })

            guard.requireValidCode("ops", AdminTotp.generate(secret, now))
            // The previous step's code is still inside the +/-1 skew window, but at or below the last accepted step.
            val previous = AdminTotp.generate(secret, now - 30)
            assertEquals("ADMIN_MFA_CODE_REUSED", assertFailsWith<ModerationException> { guard.requireValidCode("ops", previous) }.code)
        }

    @Test
    fun fiveWrongCodesLockTheActorAndOnlyWrongCodesCount() =
        runBlocking {
            val store = InMemoryAdminMfaAttemptStore()
            val guard = testAdminMfaGuard(config(enforced = true, secrets = mapOf("ops" to secret, "other" to secret)), store, nowSeconds = { now })
            val valid = (-1..1).map { AdminTotp.generate(secret, now + it * 30) }.toSet()
            val wrong = listOf("000000", "111111", "222222", "333333").first { it !in valid }

            // A missing code is refused but is not a guess.
            assertEquals("ADMIN_MFA_REQUIRED", assertFailsWith<ModerationException> { guard.requireValidCode("ops", null) }.code)
            repeat(5) {
                assertEquals("ADMIN_MFA_REQUIRED", assertFailsWith<ModerationException> { guard.requireValidCode("ops", wrong) }.code)
            }
            assertEquals(5L, store.failures["ops"])
            val locked = assertFailsWith<ModerationException> { guard.requireValidCode("ops", AdminTotp.generate(secret, now)) }
            assertEquals("ADMIN_MFA_LOCKED", locked.code)
            // Per actor: another admin is unaffected.
            guard.requireValidCode("other", AdminTotp.generate(secret, now))
        }

    @Test
    fun aDownStoreFailsClosedInProductionLikeEnvironmentsAndOpenLocally() =
        runBlocking {
            val code = AdminTotp.generate(secret, now)
            val staging = config(enforced = true, secrets = mapOf("ops" to secret)).copy(environment = "staging")
            val stagingGuard = testAdminMfaGuard(staging, InMemoryAdminMfaAttemptStore(failing = true), nowSeconds = { now })
            assertEquals("ADMIN_MFA_UNAVAILABLE", assertFailsWith<ModerationException> { stagingGuard.requireValidCode("ops", code) }.code)

            val local = config(enforced = true, secrets = mapOf("ops" to secret))
            testAdminMfaGuard(local, InMemoryAdminMfaAttemptStore(failing = true), nowSeconds = { now }).requireValidCode("ops", code)
        }

    @Test
    fun matchingStepNamesTheStepAndUsableSecretsAreSixteenBase32Characters() {
        assertEquals(now / 30, AdminTotp.matchingStep(secret, AdminTotp.generate(secret, now), now))
        assertEquals(now / 30 + 1, AdminTotp.matchingStep(secret, AdminTotp.generate(secret, now + 30), now))
        assertEquals(null, AdminTotp.matchingStep(secret, "12345", now))
        assertTrue(AdminTotp.isUsableSecret("JBSWY3DPEHPK3PXP"))
        assertFalse(AdminTotp.isUsableSecret("JBSWY3DP"))
        assertFalse(AdminTotp.isUsableSecret("not-base32-at-all!!"))
        assertFalse(AdminTotp.isUsableSecret(null))
    }

    private fun config(
        enforced: Boolean,
        secrets: Map<String, String> = emptyMap(),
    ): ServerConfig =
        testServerConfig().copy(
            adminApiToken = "test-admin-token",
            adminMfaEnforced = enforced,
            adminMfaSecrets = secrets,
        )
}
