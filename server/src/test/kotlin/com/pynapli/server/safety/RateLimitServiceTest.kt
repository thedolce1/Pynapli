package com.pynapli.server.safety

import com.pynapli.server.testsupport.CountingRateLimitRepository
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RateLimitServiceTest {
    @Test
    fun outageFallbackAnswersOnlyOptedInChecksWhileRedisIsDownAndStepsAsideWhenItIsBack() =
        runBlocking {
            val redis = CountingRateLimitRepository()
            val service = RateLimitService(redis)
            redis.down = true

            assertFailsWith<IllegalStateException> { service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP) }
            assertFalse(service.outageFallback.active, "checks that didn't opt in still fail as before")

            repeat(10) { assertTrue(service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true).allowed) }
            assertFalse(service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true).allowed)
            assertTrue(service.outageFallback.active)
            assertEquals(11, service.outageFallback.fallbackChecks)

            redis.down = false
            assertTrue(service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true).allowed)
            assertFalse(service.outageFallback.active)
            assertEquals(0, service.outageFallback.repository.size(), "in-process counters are dropped once Redis is back")
        }

    @Test
    fun aRedisThatStopsAnsweringIsAnOutageAfterTheTimeoutNotAfterLettucesMinute() =
        runBlocking {
            // SEC-6 review: a hung connection used to hold each check for Lettuce's 60 s default.
            val hung = HungRateLimitRepository()
            val service = RateLimitService(hung, redisCallTimeout = 50.milliseconds)

            assertTrue(service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true).allowed)
            assertTrue(service.outageFallback.active)
            assertEquals(1, service.outageFallback.fallbackChecks)
            assertFailsWith<RateLimitStoreTimeoutException> { service.checkSubject("someone", RateLimitedAction.AUTH_SIGNUP) }
            // Per-user limits too: an async Redis future never times out on its own.
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000731")
            assertFailsWith<RateLimitStoreTimeoutException> { service.check(userId, RateLimitedAction.REPORT) }
            assertFailsWith<RateLimitStoreTimeoutException> { service.peek(userId, RateLimitedAction.REPORT) }
            assertEquals(4, hung.calls)
        }

    @Test
    fun whetherACheckFellBackIsReportedPerCallNotReadFromTheSharedFlag() =
        runBlocking {
            // SEC-6 review: another request's failure must not make this one think it fell back.
            val redis = CountingRateLimitRepository()
            val service = RateLimitService(redis)
            service.outageFallback.markUnavailable(IllegalStateException("another request saw Redis fail"))

            val answeredByRedis = service.checkSubjectReportingFallback("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true)
            assertFalse(answeredByRedis.answeredInProcess)
            assertFalse(service.outageFallback.active, "a Redis answer ends the outage")

            redis.down = true
            val answeredInProcess = service.checkSubjectReportingFallback("someone", RateLimitedAction.AUTH_SIGNUP, fallbackOnOutage = true)
            assertTrue(answeredInProcess.answeredInProcess)
        }

    @Test
    fun requestLevelFallbackCountsAsAnOutageAndAnyRedisAnswerClearsItsCounters() =
        runBlocking {
            // SEC-6 review: checks the request plugin sends straight to the in-process limiter must show
            // on /metrics, and their counters must not outlive the outage.
            val redis = CountingRateLimitRepository()
            val service = RateLimitService(redis)
            redis.down = true
            service.checkSubjectInProcess("ip:203.0.113.7", RateLimitedAction.AUTH_LOGIN_IP)
            assertTrue(service.outageFallback.active)
            assertEquals(1, service.outageFallback.fallbackChecks)
            assertEquals(1, service.outageFallback.repository.size())

            redis.down = false
            // A check with no fallback (a global ceiling) is enough to see that Redis is back.
            service.checkSubject("ip:203.0.113.7", RateLimitedAction.GLOBAL_IP)
            assertFalse(service.outageFallback.active)
            assertEquals(0, service.outageFallback.repository.size())
        }

    @Test
    fun inProcessCountersStayBounded() =
        runBlocking {
            val repository = InProcessRateLimitRepository(maxKeys = 3)
            listOf("a", "b", "c", "d").forEach { repository.increment(it, 60) }

            assertEquals(3, repository.size())
            assertEquals(null, repository.current("a"), "least recently used goes first")
            assertEquals(1, repository.current("d")?.count)
        }

    @Test
    fun checkAllowsActionsWithinPolicyLimit() =
        runBlocking {
            val repository = SequencedRateLimitRepository(listOf(1, 2))
            val service = RateLimitService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000701")

            val first = service.check(userId, RateLimitedAction.REPORT)
            val second = service.check(userId, RateLimitedAction.REPORT)

            assertTrue(first.allowed)
            assertTrue(second.allowed)
            assertEquals("pynapli:rate:report:$userId", repository.keys.single())
        }

    @Test
    fun checkDeniesWhenPolicyLimitIsExceededAndRecordsRiskSignal() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000711")
            val riskSignals = CapturingRateLimitRiskSignalPublisher()
            val service =
                RateLimitService(
                    repository = SequencedRateLimitRepository(listOf(31)),
                    riskSignalPublisher = riskSignals,
                )

            val decision = service.check(userId, RateLimitedAction.REPORT)

            assertFalse(decision.allowed)
            assertEquals(31, decision.count)
            assertEquals(30, decision.limit)
            assertEquals(1, riskSignals.captured.size)
            assertEquals(userId, riskSignals.captured.single().userId)
            assertEquals(RateLimitedAction.REPORT, riskSignals.captured.single().action)
        }

    @Test
    fun checkDeniesProfileViewVelocityWhenLimitIsExceeded() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000721")
            val repository = SequencedRateLimitRepository(listOf(241))
            val riskSignals = CapturingRateLimitRiskSignalPublisher()
            val service =
                RateLimitService(
                    repository = repository,
                    riskSignalPublisher = riskSignals,
                )

            val decision = service.check(userId, RateLimitedAction.PROFILE_VIEW)

            assertFalse(decision.allowed)
            assertEquals(241, decision.count)
            assertEquals(240, decision.limit)
            assertEquals(RateLimitedAction.PROFILE_VIEW, riskSignals.captured.single().action)
            assertEquals("pynapli:rate:profile_view:$userId", repository.keys.single())
        }

    @Test
    fun subjectRateLimitsHashTheSubjectBeforeWritingCounterKey() =
        runBlocking {
            val repository = SequencedRateLimitRepository(listOf(1))
            val service = RateLimitService(repository)

            val decision = service.checkSubject("Alex@Example.com", RateLimitedAction.AUTH_SIGNUP)

            assertTrue(decision.allowed)
            assertEquals(RateLimitedAction.AUTH_SIGNUP, decision.action)
            val key = repository.keys.single()
            assertTrue(key.startsWith("pynapli:rate:${RateLimitedAction.AUTH_SIGNUP}:subject:"))
            assertFalse(key.contains("alex", ignoreCase = true))
            assertFalse(key.contains("example", ignoreCase = true))
        }
}

/** A Redis connection that never answers: every call suspends until it is cancelled. */
private class HungRateLimitRepository : RateLimitRepository {
    var calls = 0

    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter {
        calls += 1
        awaitCancellation()
    }

    override suspend fun current(key: String): RateLimitCounter? {
        calls += 1
        awaitCancellation()
    }
}

private class SequencedRateLimitRepository(
    private val counts: List<Long>,
) : RateLimitRepository {
    val keys = mutableSetOf<String>()
    private var index = 0

    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter {
        keys += key
        val count = counts.getOrElse(index++) { counts.last() }
        return RateLimitCounter(count = count, ttlSeconds = windowSeconds)
    }

    override suspend fun current(key: String): RateLimitCounter? = null
}

private class CapturingRateLimitRiskSignalPublisher : RateLimitRiskSignalPublisher {
    val captured = mutableListOf<CapturedRateLimitRiskSignal>()

    override suspend fun recordRateLimitHit(
        userId: UUID,
        action: String,
        count: Long,
        limit: Long,
        windowSeconds: Long,
    ) {
        captured += CapturedRateLimitRiskSignal(userId, action, count, limit, windowSeconds)
    }
}

private data class CapturedRateLimitRiskSignal(
    val userId: UUID,
    val action: String,
    val count: Long,
    val limit: Long,
    val windowSeconds: Long,
)
