package com.pynapli.server.admin

import java.time.Instant
import java.util.UUID

/**
 * Read-only partner-link facts for the admin review view (all from `user_profile_links`,
 * `discovery_settings`, and `safety_reports`), plus the audit write that records the review.
 */
interface AdminPartnerLinkReviewRepository {
    /** Returns null when the user does not exist. */
    suspend fun review(userId: UUID): AdminPartnerLinkReviewFacts?

    suspend fun recordReviewAudit(
        actorId: String,
        userId: UUID,
        reason: String,
    )
}

data class AdminPartnerLinkReviewFacts(
    val partnerVisibility: String,
    val links: List<AdminPartnerLinkFact>,
    val reportsAgainstUserCount: Int,
    val reportsAgainstCurrentPartnerCount: Int,
    // RT-3 (C2, C4): the durable pair history (profile_link_history, V124) and every ended active link
    // (profile_link_unlinks, V169), which the reused link rows above can't show.
    val pairHistory: List<AdminPartnerLinkHistoryFact> = emptyList(),
    val unlinkedAts: List<Instant> = emptyList(),
)

data class AdminPartnerLinkFact(
    val linkId: UUID,
    val otherUserId: UUID,
    val status: String,
    val direction: String,
    val createdAt: Instant,
    val acceptedAt: Instant?,
    val unlinkedAt: Instant?,
    // RT-3 (C2): the two accounts shared a device when this link was last activated.
    val deviceOverlap: Boolean = false,
)

/** One partner from `profile_link_history`: the first invite either way and the first acceptance. */
data class AdminPartnerLinkHistoryFact(
    val otherUserId: UUID,
    val firstInvitedByUserAt: Instant?,
    val firstInvitedByOtherAt: Instant?,
    val firstAcceptedAt: Instant?,
)
