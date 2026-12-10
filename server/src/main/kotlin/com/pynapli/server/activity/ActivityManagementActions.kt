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

    /**
     * [cap]: the member's plan caps Likes You / Viewed Me (ActivityFeedActions.summaryRevealCap). Then no count tells
     * them how many gated people liked, flirted or viewed: an unseen flirt or like inside the reveal window counts as
     * usual, and every gated one together adds exactly 1 (to its own count, and once to badgeCount). Views count up
     * to the reveal limit, plus 1 past it.
     */
    suspend fun getActivitySummary(
        recipientUserId: UUID,
        cap: SummaryRevealCap? = null,
    ): ActivitySummaryDto {
        val summary =
            if (cap == null) {
                repository.getActivitySummary(recipientUserId)
            } else {
                repository.getActivitySummary(recipientUserId, cap.revealedEventIds)
            }
        val flirtCount = if (cap == null) summary.flirtCount else revealedPlusOne(summary.revealedFlirtCount, summary.flirtCount)
        val likeCount = if (cap == null) summary.likeCount else revealedPlusOne(summary.revealedLikeCount, summary.likeCount)
        val badgeCount =
            if (cap == null) {
                summary.badgeCount
            } else {
                val revealedFlirts = summary.revealedFlirtCount.coerceAtMost(summary.flirtCount)
                val revealedLikes = summary.revealedLikeCount.coerceAtMost(summary.likeCount)
                val anyGated = summary.flirtCount > revealedFlirts || summary.likeCount > revealedLikes
                summary.badgeCount - summary.flirtCount - summary.likeCount + revealedFlirts + revealedLikes + if (anyGated) 1 else 0
            }
        val profileViewCount =
            if (cap == null) {
                summary.profileViewCount
            } else {
                summary.profileViewCount
                    .toLong()
                    .coerceAtMost(cap.revealLimit.coerceAtLeast(0).toLong() + 1)
                    .toInt()
            }
        return ActivitySummaryDto(
            badgeCount = badgeCount,
            profileViewCount = profileViewCount,
            flirtCount = flirtCount,
            likeCount = likeCount,
            // Kept on the wire for installed clients; matches are not counted in Activity any more.
            matchCount = 0,
            albumRequestCount = summary.albumRequestCount,
            partnerInviteCount = summary.partnerInviteCount,
            latestBadgeOccurredAt = summary.latestBadgeOccurredAt?.toString(),
            countsCapped = cap != null,
            // AC-8 (A15): never gated (Requests), so plain counts; the Requests pill's dot reads them.
            psyncInviteCount = summary.psyncInviteCount,
            albumGrantedCount = summary.albumGrantedCount,
            // A tab name, never a count: which pill Activity opens on.
            latestBadgeTab = summary.latestBadgeTab,
        )
    }

    private fun revealedPlusOne(
        revealed: Int,
        total: Int,
    ): Int {
        val shown = revealed.coerceAtMost(total)
        return shown + if (total > shown) 1 else 0
    }

    /**
     * AC-2 badges (A5): the tab watermark. Marks every row of [tabText]'s seen types (ActivityFeedTab.seenEventTypes)
     * up to [throughText] (the feed's seenThrough, clamped to now in SQL) seen, gated rows included, so opening
     * a tab always clears its part of the badge on a capped plan. The count it returns stays on the server (it only
     * gates the "seen" delta): the response carries no ids and no count, which would tell a capped plan how many
     * gated people there are.
     */
    suspend fun markActivityTabSeen(
        recipientUserId: UUID,
        tabText: String,
        throughText: String?,
    ): Int {
        val tab = ActivityFeedTab.from(tabText)
        val through =
            throughText
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { value -> runCatching { Instant.parse(value) }.getOrElse { throw ActivityException("INVALID_ACTIVITY_SEEN_THROUGH") } }
                ?: throw ActivityException("INVALID_ACTIVITY_SEEN_THROUGH")
        // The rows marked, server-internal only: ActivityService always answers markedCount = 0.
        return repository.markActivityTabSeen(recipientUserId, tab.seenEventTypes, through)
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
