package com.pynapli.server.safety

import com.pynapli.shared.network.dto.ReportCategory
import com.pynapli.shared.network.dto.ReportTargetType
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RiskServiceTest {
    @Test
    fun recordReportCreatedStoresReportRiskSignal() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val reportId = UUID.fromString("00000000-0000-0000-0000-000000000301")
            val reporterId = UUID.fromString("00000000-0000-0000-0000-000000000302")
            val reportedId = UUID.fromString("00000000-0000-0000-0000-000000000303")

            service.recordReportCreated(
                reportId = reportId,
                reporterUserId = reporterId,
                reportedUserId = reportedId,
                targetType = ReportTargetType.PROFILE,
                category = ReportCategory.UNDERAGE_USER,
            )

            val event = repository.events.single()
            assertEquals(reportedId, event.userId)
            assertEquals(reporterId, event.actorUserId)
            assertEquals(RiskService.SOURCE_REPORT, event.source)
            assertEquals("report.${ReportCategory.UNDERAGE_USER}", event.reason)
            assertEquals(35, event.delta)
            assertTrue(event.metadataJson.contains(reportId.toString()))
            assertEquals("watch", repository.states.getValue(reportedId).tier)
        }

    @Test
    fun repeatedSevereReportsFromOneReporterCountOnceAndNeverTerminate() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val reporterId = UUID.fromString("00000000-0000-0000-0000-000000000312")
            val reportedId = UUID.fromString("00000000-0000-0000-0000-000000000313")

            repeat(3) { index ->
                service.recordReportCreated(
                    reportId = UUID.fromString("00000000-0000-0000-0000-00000000031${index + 4}"),
                    reporterUserId = reporterId,
                    reportedUserId = reportedId,
                    targetType = ReportTargetType.PROFILE,
                    category = ReportCategory.UNDERAGE_USER,
                )
            }

            val state = repository.states.getValue(reportedId)
            assertEquals(35, state.score)
            assertEquals("watch", state.tier)
            assertEquals(listOf(35, 0, 0), repository.events.map { it.delta })
        }

    @Test
    fun reportScoringPolicyCapsSingleReporterBelowQuarantineAndEveryoneBelowTerminate() {
        val policy = ReportScoringPolicy()
        assertEquals(0, policy.countedDelta(currentScore = 10, requestedDelta = 35, duplicate = true, distinctReporters = 1))
        assertEquals(4, policy.countedDelta(currentScore = 65, requestedDelta = 25, duplicate = false, distinctReporters = 1))
        assertEquals(24, policy.countedDelta(currentScore = 65, requestedDelta = 25, duplicate = false, distinctReporters = 2))
        assertEquals(4, policy.countedDelta(currentScore = 85, requestedDelta = 35, duplicate = false, distinctReporters = 9))
        assertEquals(0, policy.countedDelta(currentScore = 95, requestedDelta = 35, duplicate = false, distinctReporters = 9))
    }

    @Test
    fun reportScoringPolicyCountsOnlyQualifiedReportersInEveryCategory() {
        // RT-4 (R8): an unqualified reporter adds nothing, in every category (age is confirmed at sign-up).
        val policy = ReportScoringPolicy()
        assertEquals(true, policy.countsTowardRisk("report.spam_or_fake_profile", qualifiedReporter = true))
        assertEquals(false, policy.countsTowardRisk("report.spam_or_fake_profile", qualifiedReporter = false))
        assertEquals(false, policy.countsTowardRisk("report.harassment_or_threats", qualifiedReporter = false))
        assertEquals(false, policy.countsTowardRisk("report.underage_user", qualifiedReporter = false))
        assertEquals(
            0,
            policy.countedDelta(currentScore = 0, requestedDelta = 30, duplicate = false, distinctReporters = 2, countsTowardRisk = false),
        )
    }

    @Test
    fun reportScoringPolicyCapsOneReporterAndCountsOneTenureOnlyReporter() {
        // RT-4 review: one reporter's total stops at their largest single report; tenure-only reporters
        // count once toward the quarantine minimum.
        val policy = ReportScoringPolicy()
        assertEquals(30, policy.reporterCapped(counted = 30, reporterPriorCounted = 0))
        assertEquals(0, policy.reporterCapped(counted = 25, reporterPriorCounted = 30))
        assertEquals(20, policy.reporterCapped(counted = 35, reporterPriorCounted = 15))
        assertEquals(1, policy.quarantineReporterCount(fullReporters = 0, tenureOnlyReporters = 3))
        assertEquals(2, policy.quarantineReporterCount(fullReporters = 1, tenureOnlyReporters = 3))
        assertEquals(2, policy.quarantineReporterCount(fullReporters = 2, tenureOnlyReporters = 0))
    }

    @Test
    fun recordRateLimitHitStoresActionSignal() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000321")

            service.recordRateLimitHit(
                userId = userId,
                action = RateLimitedAction.FIRST_MESSAGE,
                count = 31,
                limit = 30,
                windowSeconds = 3_600,
            )

            val event = repository.events.single()
            assertEquals(userId, event.userId)
            assertEquals(null, event.actorUserId)
            assertEquals(RiskService.SOURCE_RATE_LIMIT, event.source)
            assertEquals("rate_limit.${RateLimitedAction.FIRST_MESSAGE}", event.reason)
            assertEquals(6, event.delta)
            assertTrue(event.metadataJson.contains("first_message"))
        }

    @Test
    fun recordProfileViewRateLimitHitStoresVelocitySignal() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000322")

            service.recordRateLimitHit(
                userId = userId,
                action = RateLimitedAction.PROFILE_VIEW,
                count = 241,
                limit = 240,
                windowSeconds = 3_600,
            )

            val event = repository.events.single()
            assertEquals(userId, event.userId)
            assertEquals(RiskService.SOURCE_RATE_LIMIT, event.source)
            assertEquals("rate_limit.${RateLimitedAction.PROFILE_VIEW}", event.reason)
            assertEquals(3, event.delta)
            assertTrue(event.metadataJson.contains("profile_view"))
        }

    @Test
    fun recordMessageHeldStoresReviewSignal() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000331")
            val messageId = UUID.fromString("00000000-0000-0000-0000-000000000332")

            service.recordMessageHeld(
                userId = userId,
                messageId = messageId,
                reason = "link_first_message",
            )

            val event = repository.events.single()
            assertEquals(userId, event.userId)
            assertEquals(RiskService.SOURCE_MESSAGE_REVIEW, event.source)
            assertEquals("message_review.link_first_message", event.reason)
            assertEquals(8, event.delta)
            assertTrue(event.metadataJson.contains(messageId.toString()))
        }

    @Test
    fun recordImpossibleTravelStoresCoarseLocationSignal() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000331")

            service.recordImpossibleTravel(
                userId = userId,
                distanceKm = 5234.7,
                elapsedSeconds = 600,
                speedKmh = 31408.2,
            )

            val event = repository.events.single()
            assertEquals(userId, event.userId)
            assertEquals(RiskService.SOURCE_LOCATION, event.source)
            assertEquals("location.impossible_travel", event.reason)
            assertEquals(RiskService.IMPOSSIBLE_TRAVEL_DELTA, event.delta)
            // Coarse facts only — never exact coordinates.
            assertTrue(event.metadataJson.contains("\"distanceKm\":\"5235\""))
            assertTrue(event.metadataJson.contains("\"elapsedSeconds\":\"600\""))
        }

    @Test
    fun ageVerificationPassedLowersScoreWithoutGoingNegative() =
        runBlocking {
            val repository = InMemoryRiskRepository()
            val service = RiskService(repository)
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000332")

            // Some prior risk, then verification.
            service.recordMessageHeld(userId, UUID.randomUUID(), "link_first_message")
            service.recordAgeVerificationPassed(userId)

            val event = repository.events.last()
            assertEquals(RiskService.SOURCE_VERIFICATION, event.source)
            assertEquals("verification.age_verified", event.reason)
            assertEquals(RiskService.AGE_VERIFIED_DELTA, event.delta)
            assertEquals(0, repository.states.getValue(userId).score)

            // Verification on a clean account stays clamped at zero.
            val cleanUserId = UUID.fromString("00000000-0000-0000-0000-000000000333")
            service.recordAgeVerificationPassed(cleanUserId)
            assertEquals(0, repository.states.getValue(cleanUserId).score)
        }
}

private class InMemoryRiskRepository : RiskRepository {
    val states = mutableMapOf<UUID, AccountRiskStateRecord>()
    val events = mutableListOf<RiskEventRecord>()
    private val now = Instant.parse("2026-05-01T00:00:00Z")

    override suspend fun recordEvent(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord {
        val currentScore = states[userId]?.score ?: 0
        val nextScore = (currentScore + delta).coerceIn(0, 100)
        val state =
            AccountRiskStateRecord(
                userId = userId,
                score = nextScore,
                tier = nextScore.toRiskTier(),
                lastEventAt = now,
                lastReviewedAt = null,
                updatedAt = now,
            )
        states[userId] = state

        val event =
            RiskEventRecord(
                id = eventIdFactory(),
                userId = userId,
                actorUserId = actorUserId,
                source = source,
                reason = reason,
                delta = delta,
                scoreAfter = nextScore,
                tierAfter = state.tier,
                metadataJson = metadataJson,
                createdAt = now,
            )
        events += event
        return RiskMutationRecord(event = event, state = state)
    }

    override suspend fun recordEventOnce(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord? {
        if (events.any { it.userId == userId && it.reason == reason }) return null
        return recordEvent(userId, actorUserId, source, reason, delta, metadataJson, eventIdFactory)
    }

    override suspend fun recordReportEvent(
        userId: UUID,
        reporterUserId: UUID,
        reason: String,
        requestedDelta: Int,
        metadataJson: String,
        policy: ReportScoringPolicy,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord {
        val reportEvents = events.filter { it.userId == userId && it.source == RiskService.SOURCE_REPORT }
        val duplicate = reportEvents.any { it.actorUserId == reporterUserId && it.reason == reason }
        val distinct = (reportEvents.mapNotNull { it.actorUserId } + reporterUserId).toSet().size
        val counted = policy.countedDelta(states[userId]?.score ?: 0, requestedDelta, duplicate, distinct)
        return recordEvent(userId, reporterUserId, RiskService.SOURCE_REPORT, reason, counted, metadataJson, eventIdFactory)
    }

    override suspend fun getState(userId: UUID): AccountRiskStateRecord? = states[userId]

    private fun Int.toRiskTier(): String =
        when {
            this >= 90 -> "terminate"
            this >= 70 -> "quarantine"
            this >= 50 -> "friction"
            this >= 30 -> "watch"
            else -> "clean"
        }
}
