package com.pynapli.server.activity

import com.pynapli.server.media.MediaService
import com.pynapli.shared.network.dto.ActivitySummaryDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import java.time.Instant
import java.util.UUID

internal class ActivityManagementActions(
    private val repository: ActivityRepository,
    private val mediaService: MediaService?,
) {
    suspend fun respondToAlbumAccessRequest(
        ownerUserId: UUID,
        eventId: UUID,
        approve: Boolean,
        onGranted: suspend (requesterUserId: UUID) -> Unit = {},
    ): RespondAlbumAccessResponseDto {
        val event =
            repository.getAlbumRequestEvent(ownerUserId, eventId)
                ?: throw ActivityException("ALBUM_REQUEST_NOT_FOUND")
        val status =
            mediaService?.decidePrivateAlbumAccessRequest(
                ownerUserId = event.ownerUserId,
                requesterUserId = event.requesterUserId,
                approved = approve,
            ) ?: throw ActivityException("ALBUM_REQUEST_NOT_FOUND")
        if (approve && status == "approved") onGranted(event.requesterUserId)
        return RespondAlbumAccessResponseDto(
            eventId = event.eventId.toString(),
            status = status,
        )
    }

    suspend fun dismissActivityEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): DismissActivityEventResponseDto {
        if (!repository.dismissActivityEvent(recipientUserId, eventId)) {
            throw ActivityException("ACTIVITY_EVENT_NOT_FOUND")
        }
        return DismissActivityEventResponseDto(eventId = eventId.toString(), dismissed = true)
    }

    suspend fun getActivitySummary(recipientUserId: UUID): ActivitySummaryDto {
        val summary = repository.getActivitySummary(recipientUserId)
        return ActivitySummaryDto(
            badgeCount = summary.badgeCount,
            profileViewCount = summary.profileViewCount,
            flirtCount = summary.flirtCount,
            likeCount = summary.likeCount,
            // Kept on the wire for installed clients; matches are not counted in Activity any more.
            matchCount = 0,
            albumRequestCount = summary.albumRequestCount,
            partnerInviteCount = summary.partnerInviteCount,
            // badgeCount also counts open Psync invites and album grants (ActivityBadgeRules); no field of their own.
            latestBadgeOccurredAt = summary.latestBadgeOccurredAt?.toString(),
        )
    }

    /**
     * AC-2 badges (A5): the tab watermark. Marks every row of [tabText]'s seen types (ActivityFeedTab.seenEventTypes)
     * up to [throughText] (the feed's seenThrough, clamped to now in SQL) seen, gated rows included, so opening
     * a tab always clears its part of the badge on a capped plan. Returns no ids and no count: a count would tell
     * a capped plan how many gated people there are.
     */
    suspend fun markActivityTabSeen(
        recipientUserId: UUID,
        tabText: String,
        throughText: String?,
    ): MarkActivitySeenResponseDto {
        val tab = ActivityFeedTab.from(tabText)
        val through =
            throughText
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { value -> runCatching { Instant.parse(value) }.getOrElse { throw ActivityException("INVALID_ACTIVITY_SEEN_THROUGH") } }
                ?: throw ActivityException("INVALID_ACTIVITY_SEEN_THROUGH")
        repository.markActivityTabSeen(recipientUserId, tab.seenEventTypes, through)
        return MarkActivitySeenResponseDto(markedCount = 0)
    }

    suspend fun markActivityEventsSeen(
        recipientUserId: UUID,
        eventIdTexts: List<String>,
    ): MarkActivitySeenResponseDto {
        if (eventIdTexts.size > ACTIVITY_MAX_MARK_SEEN_IDS) {
            throw ActivityException("TOO_MANY_ACTIVITY_EVENTS")
        }
        val eventIds =
            eventIdTexts
                .map { value ->
                    runCatching { UUID.fromString(value) }
                        .getOrElse { throw ActivityException("INVALID_ACTIVITY_EVENT") }
                }.toSet()
        if (eventIds.isEmpty()) return MarkActivitySeenResponseDto(markedCount = 0)

        return MarkActivitySeenResponseDto(
            markedCount = repository.markActivityEventsSeen(recipientUserId, eventIds),
        )
    }
}
