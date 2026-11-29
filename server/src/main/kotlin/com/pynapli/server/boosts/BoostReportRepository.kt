package com.pynapli.server.boosts

import java.time.Instant
import java.util.UUID

/**
 * Storage for the Boost report (G3-B, MONETIZATION_SPEC "Boost result analytics"). Every read is
 * scoped to the booster's own Boosts: a Boost id that is not theirs reads as absent.
 */
interface BoostReportRepository {
    /** The booster's most recent Boost (running or ended); canceled duplicates are skipped. */
    suspend fun findLatestBoost(userId: UUID): BoostReportRow?

    /** [activationId] when it is [userId]'s own Boost, else null. */
    suspend fun findBoost(
        userId: UUID,
        activationId: UUID,
    ): BoostReportRow?

    /**
     * What [boosterId] RECEIVED between [startsAt] and [endsAt]: never anything they sent. Views follow
     * the Viewed Me rules; every count leaves out blocked (either way), contact-blocked,
     * risk-suppressed (quarantine/terminate) and no-longer-visible actors, as the Activity summary
     * does. Counts distinct people, never identities.
     */
    suspend fun countResults(
        boosterId: UUID,
        startsAt: Instant,
        endsAt: Instant,
    ): BoostResultCounts

    /** Stores [counts] as the ended Boost's report unless one is already stored; answers the stored report. */
    suspend fun freezeReport(
        activationId: UUID,
        counts: BoostResultCounts,
        now: Instant,
    ): BoostResultCounts

    /** Marks the report shown (once, across devices). False when the Boost is not [userId]'s. */
    suspend fun markReportSeen(
        userId: UUID,
        activationId: UUID,
        now: Instant,
    ): Boolean
}

data class BoostReportRow(
    val activationId: UUID,
    val userId: UUID,
    val startsAt: Instant,
    val endsAt: Instant,
    // Null until the first report read after the Boost ended.
    val frozenCounts: BoostResultCounts?,
    val reportSeenAt: Instant?,
)

data class BoostResultCounts(
    val profileViews: Int,
    val sparks: Int,
    val likes: Int,
    val newConversations: Int,
)
