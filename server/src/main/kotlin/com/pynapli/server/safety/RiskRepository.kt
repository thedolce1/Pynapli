package com.pynapli.server.safety

import java.time.Duration
import java.time.Instant
import java.util.UUID

interface RiskRepository {
    suspend fun recordEvent(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String = "{}",
        eventIdFactory: () -> UUID = UUID::randomUUID,
    ): RiskMutationRecord

    /**
     * Records the event only if the account has never had an event with this [reason] (a one-time
     * adjustment such as the photo-verification reduction). Returns null, changing nothing, when it
     * already has. Concurrent calls for the same account are serialized on its risk row.
     */
    suspend fun recordEventOnce(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String = "{}",
        eventIdFactory: () -> UUID = UUID::randomUUID,
    ): RiskMutationRecord?

    /**
     * RT-3 review: records the event unless the account already has one with this [reason] that matches:
     * with [metadataKey], only events whose metadata carries [metadataValue] under that key (one per
     * pair, say); with [within], only events recorded in that long before now. Null, changing nothing,
     * when it already has. Concurrent calls for the same account are serialized on its risk row. The
     * default records unconditionally, for fakes.
     */
    suspend fun recordEventUnlessRecorded(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String = "{}",
        metadataKey: String? = null,
        metadataValue: String? = null,
        within: Duration? = null,
        eventIdFactory: () -> UUID = UUID::randomUUID,
    ): RiskMutationRecord? = recordEvent(userId, actorUserId, source, reason, delta, metadataJson, eventIdFactory)

    /**
     * Records a user report's risk event under [ReportScoringPolicy] (TRUST_AND_SAFETY_SPEC, AUDIT-15):
     * the delta actually applied may be smaller than [requestedDelta], or zero. The event is always
     * written, with the requested and counted deltas in its metadata, so moderators see every report.
     */
    suspend fun recordReportEvent(
        userId: UUID,
        reporterUserId: UUID,
        reason: String,
        requestedDelta: Int,
        metadataJson: String = "{}",
        policy: ReportScoringPolicy = ReportScoringPolicy(),
        eventIdFactory: () -> UUID = UUID::randomUUID,
    ): RiskMutationRecord

    /** The account's risk state, with any decay that has fallen due applied first (RiskDecayPolicy). */
    suspend fun getState(userId: UUID): AccountRiskStateRecord?
}

/**
 * How much a user report may move the reported account's risk score. Reports are easy to file and
 * easy to coordinate, so on their own they never take an account past what a human should decide:
 * - a reporter counts once per reason per [window] (repeats are kept, at zero weight);
 * - with fewer than [quarantineMinDistinctReporters] distinct reporters in the window, a report can
 *   lift the score to [singleReporterCeiling] at most (just under quarantine);
 * - with more, to [reportCeiling] at most (just under terminate). Terminate needs a moderator.
 * RT-4 (red team R8, report brigading): a report adds risk points only from a qualified reporter, one
 * with prior contact with the reported person (a match, a visible message from them, or a like, Spark or
 * album request from them) or with [reporterMinTenure] of account age and photo verification. Every
 * category follows this rule, an underage report included: age is confirmed at sign-up, as on Tinder and
 * Grindr, and an underage report goes to moderators like any other (founder 2026-12-08). Reporters count as distinct only on distinct devices. An uncounted report is still stored, in
 * the moderation queue and in the ledger at zero weight.
 * RT-4 review: the tenure path needs a reporter outside quarantine and terminate, and at most
 * [maxTenureOnlyReporters] tenure-only reporter counts toward [quarantineMinDistinctReporters], so
 * quarantine needs a reporter with contact. Linked partners count as one reporter,
 * and so do all reporters with no device record. One reporter's counted points against one target in the
 * window stop at their largest single counted report ([reporterCapped]), not the sum across categories.
 * Other risk signals (media scans, rate limits, location, devices) are unaffected.
 */
data class ReportScoringPolicy(
    val window: java.time.Duration = java.time.Duration.ofDays(30),
    val quarantineMinDistinctReporters: Int = 2,
    val singleReporterCeiling: Int = 69,
    val reportCeiling: Int = 89,
    val reporterMinTenure: java.time.Duration = java.time.Duration.ofDays(7),
    val alwaysCountedReasons: Set<String> = emptySet(),
    val maxTenureOnlyReporters: Int = 1,
) {
    /**
     * RT-4 review: what this report may add given what the same reporter already added against the same
     * person in the window ([reporterPriorCounted]): their total stops at their largest single counted
     * report.
     */
    fun reporterCapped(
        counted: Int,
        reporterPriorCounted: Int,
    ): Int = (counted - reporterPriorCounted.coerceAtLeast(0)).coerceAtLeast(0)

    /** RT-4 review: distinct reporters toward the quarantine minimum; tenure-only ones count at most once. */
    fun quarantineReporterCount(
        fullReporters: Int,
        tenureOnlyReporters: Int,
    ): Int = fullReporters + minOf(tenureOnlyReporters, maxTenureOnlyReporters)

    /** RT-4 (R8): whether a report for [reason] from a reporter who is (not) [qualifiedReporter] adds points. */
    fun countsTowardRisk(
        reason: String,
        qualifiedReporter: Boolean,
    ): Boolean = qualifiedReporter || reason in alwaysCountedReasons

    /** The delta to apply for a report given the current score and what the window already holds. */
    fun countedDelta(
        currentScore: Int,
        requestedDelta: Int,
        duplicate: Boolean,
        distinctReporters: Int,
        countsTowardRisk: Boolean = true,
    ): Int {
        if (!countsTowardRisk || duplicate || requestedDelta <= 0) return 0
        val ceiling = if (distinctReporters >= quarantineMinDistinctReporters) reportCeiling else singleReporterCeiling
        return (minOf(currentScore + requestedDelta, ceiling) - currentScore).coerceAtLeast(0)
    }
}

data class RiskMutationRecord(
    val event: RiskEventRecord,
    val state: AccountRiskStateRecord,
)

data class AccountRiskStateRecord(
    val userId: UUID,
    val score: Int,
    val tier: String,
    val lastEventAt: Instant?,
    val lastReviewedAt: Instant?,
    val updatedAt: Instant,
)

data class RiskEventRecord(
    val id: UUID,
    val userId: UUID,
    val actorUserId: UUID?,
    val source: String,
    val reason: String,
    val delta: Int,
    val scoreAfter: Int,
    val tierAfter: String,
    val metadataJson: String,
    val createdAt: Instant,
)
