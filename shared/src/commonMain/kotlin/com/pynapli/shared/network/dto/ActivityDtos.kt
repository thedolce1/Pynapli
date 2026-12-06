package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class ActivityFeedResponseDto(
    val items: List<ActivityEventDto>,
    val nextCursor: String? = null,
    val entitlementTier: String? = null,
    val revealLimit: Int? = null,
    val gatedCount: Int = 0,
)

@Serializable
data class ActivitySummaryDto(
    val badgeCount: Int,
    val profileViewCount: Int = 0,
    val flirtCount: Int = 0,
    val likeCount: Int = 0,
    val matchCount: Int = 0,
    val albumRequestCount: Int = 0,
    val partnerInviteCount: Int = 0,
    val latestBadgeOccurredAt: String? = null,
)

@Serializable
data class MarkActivitySeenRequestDto(
    val eventIds: List<String>,
)

@Serializable
data class MarkActivitySeenResponseDto(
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
    // psync_invite / psync_started / psync_recap / psync_expired: the session it is about.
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
)
