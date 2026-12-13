package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class ActivityFeedResponseDto(
    val items: List<ActivityEventDto>,
    val nextCursor: String? = null,
    val entitlementTier: String? = null,
    val revealLimit: Int? = null,
    // AC-7 (A12): more Likes You / Viewed Me rows are waiting behind the plan's reveal. A flag, never how many.
    val hasGated: Boolean = false,
    // Older clients read this instead: always 0 or 1 (the same flag), never a count. Kept for wire compatibility.
    val gatedCount: Int = 0,
    // AC-2 badges (A5): first page only. The server's clock, read before this page was read (never a row's time);
    // the client echoes it back as MarkActivitySeenRequestDto.through when the member opens the tab.
    val seenThrough: String? = null,
)

@Serializable
data class ActivitySummaryDto(
    val badgeCount: Int,
    val profileViewCount: Int = 0,
    val flirtCount: Int = 0,
    val likeCount: Int = 0,
    val matchCount: Int = 0,
    val albumRequestCount: Int = 0,
    // AC-6 (plan AC-9): open partner chat invites and open Playing Tonight proposals from the linked partner.
    val partnerInviteCount: Int = 0,
    val latestBadgeOccurredAt: String? = null,
    // AC-2 badges (capped counts): the plan caps Likes You / Viewed Me. The counts are clamped (revealed rows count,
    // every gated row together adds at most 1), and clients show a dot, never a number, on the Activity badge and
    // the Likes You heart.
    val countsCapped: Boolean = false,
    // AC-8 (A15): the Requests badge types that had no count of their own (badgeCount always included them): open Psync
    // invites and album grants. Never gated, so plain counts; clients draw the Requests pill's dot from them.
    val psyncInviteCount: Int = 0,
    val albumGrantedCount: Int = 0,
    // AC-8 (A15): the Activity tab ("flirts" or "requests") holding the newest unseen badge row, the one latestBadgeOccurredAt
    // dates; null when nothing is unseen. A tab name, never a count. Activity opens there when entered with no deep link.
    val latestBadgeTab: String? = null,
)

/**
 * Two forms on one route (POST /v1/activity/seen):
 *  - AC-2 badges (A5), the tab watermark: [tab] plus [through] (the feed's seenThrough). Marks every row of
 *    that tab up to [through] seen, gated rows included, and returns no ids and no count.
 *  - Older clients: [eventIds], the rows it was sent (a couple card's lead id also marks the folded partner).
 */
@Serializable
data class MarkActivitySeenRequestDto(
    val eventIds: List<String> = emptyList(),
    val tab: String? = null,
    val through: String? = null,
)

@Serializable
data class MarkActivitySeenResponseDto(
    // The id form: how many of the ids sent were marked. Always 0 for the tab watermark, which must never
    // tell a capped plan how many gated rows it cleared.
    val markedCount: Int,
)

@Serializable
data class SendFlirtRequestDto(
    val targetUserId: String,
    val source: String? = null,
)

@Serializable
data class SendFlirtResponseDto(
    val sent: Boolean,
)

@Serializable
data class RequestAlbumAccessRequestDto(
    val targetUserId: String,
)

@Serializable
data class RequestAlbumAccessResponseDto(
    val requested: Boolean,
)

@Serializable
data class RespondAlbumAccessRequestDto(
    val approve: Boolean,
)

@Serializable
data class RespondAlbumAccessResponseDto(
    val eventId: String,
    val status: String,
)

@Serializable
data class DismissActivityEventResponseDto(
    val eventId: String,
    val dismissed: Boolean,
)

@Serializable
data class ActivityDeltaDto(
    val type: String,
    val tab: String,
    val occurredAt: String,
    val eventId: String? = null,
)

@Serializable
data class ActivityEventDto(
    val eventId: String,
    val type: String,
    val actorUserId: String,
    val actorDisplayName: String,
    val actorPhotoUrl: String? = null,
    // G2-2: stable cache key for [actorPhotoUrl] (names the bytes; the URL still guards access).
    val actorPhotoCacheKey: String? = null,
    val count: Int = 1,
    val occurredAt: String,
    val seen: Boolean = false,
    val distanceLabel: String? = null,
    val distanceMeters: Int? = null,
    val albumRequestStatus: String? = null,
    val matchId: String? = null,
    val conversationId: String? = null,
    val source: String? = null,
    // psync_invite / psync_recap: the session it is about.
    val psyncSessionId: String? = null,
    // A like made together in Psync: the actor's linked partner also liked you ("Maya & Alex").
    // Liking back answers both; each partner's match is still its own conversation.
    val pairUserId: String? = null,
    val pairDisplayName: String? = null,
    // pineapple_like: the note the sender added, shown to the recipient with the like.
    val noteText: String? = null,
    // P-3b: the Psync session of a "liked you together" row (set only with [pairUserId]); sent back as
    // LikeBackRequestDto.pairSessionId so one Like back answers the couple.
    val pairSessionId: String? = null,
    // P-3b (likes only): whether Like back can still be answered: the like is live (not rewound, retired
    // or past its Travel 24-hour tail) and not already matched. Null from older servers (offer it).
    val likeBackAvailable: Boolean? = null,
    // P-3b (likes only): the like is already answered by a match (every person on the row is matched).
    val matched: Boolean = false,
    // AC-8 (A21): the actor is online now, through the Grid's presence gate (Grid-visible, not incognito, not hidden
    // while travelling, not quarantined; blocked and hiding actors never reach the feed). Never a time or a place.
    val actorOnline: Boolean = false,
)
