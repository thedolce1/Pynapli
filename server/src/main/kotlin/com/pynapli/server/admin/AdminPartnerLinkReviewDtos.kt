package com.pynapli.server.admin

import kotlinx.serialization.Serializable

/**
 * Admin partner-link review for support/abuse (ADMIN_MODERATION_CONSOLE_SPEC "Partner Link Review").
 * Read-only: shows current + past links, churn, partner visibility, and report context. Force-unlink
 * and benefit-disable actions are a separate follow-up.
 */
@Serializable
data class AdminPartnerLinkReviewDto(
    val userId: String,
    val partnerVisibility: String,
    val currentLink: AdminPartnerLinkDto? = null,
    val history: List<AdminPartnerLinkDto> = emptyList(),
    val activeLinkCount: Int,
    val pastLinkCount: Int,
    // Links unlinked within the last 30 days: a relink/subscription-cycling abuse signal.
    val recentUnlinkCount: Int,
    val reportsAgainstUserCount: Int,
    val reportsAgainstCurrentPartnerCount: Int,
    // RT-3 (C2): the current link was activated while the two accounts shared a device.
    val currentLinkDeviceOverlap: Boolean = false,
    // RT-3 (C4): every partner on record (profile_link_history) and when active links ended
    // (profile_link_unlinks), newest first. Partner hopping and the escalating cooldown read these.
    val pairHistory: List<AdminPartnerLinkHistoryDto> = emptyList(),
    val unlinkedAts: List<String> = emptyList(),
    val unlinksLast90Days: Int = 0,
    // RT-3 review (C4): survivor-safe. Each ended link with its partner (null: that account was deleted,
    // so pairHistory no longer names them) and the distinct-partner count partner_hopping reads.
    val unlinks: List<AdminPartnerUnlinkDto> = emptyList(),
    val distinctPartnersLast90Days: Int = 0,
)

@Serializable
data class AdminPartnerUnlinkDto(
    val otherUserId: String? = null,
    val unlinkedAt: String,
)

@Serializable
data class AdminPartnerLinkHistoryDto(
    val otherUserId: String,
    val firstInvitedByUserAt: String? = null,
    val firstInvitedByOtherAt: String? = null,
    val firstAcceptedAt: String? = null,
)

@Serializable
data class AdminPartnerLinkDto(
    val linkId: String,
    val otherUserId: String,
    val status: String,
    // "initiated" when this user sent the link, "received" when the other user did.
    val direction: String,
    val createdAt: String,
    val acceptedAt: String? = null,
    val unlinkedAt: String? = null,
    // RT-3 (C2): shared device at activation (a boolean; no device value is ever stored or shown).
    val deviceOverlap: Boolean = false,
)
