package com.pynapli.app.activity

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.core.result.map
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenRequestDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessRequestDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto

class ApiActivityFeedRepository(
    private val apiClient: PynapliApiClient,
) : ActivityFeedRepository {
    override suspend fun loadActivity(
        tab: ActivityTabUi,
        cursor: String?,
        limit: Int,
    ): AppResult<ActivityFeedUi> =
        apiClient.listActivity(limit = limit, tab = tab.apiValue, cursor = cursor).map { value ->
            ActivityFeedUi(
                items = value.items,
                nextCursor = value.nextCursor,
                entitlementTier = value.entitlementTier,
                revealLimit = value.revealLimit,
                // AC-7 (A12): an older server sends only gatedCount (0 or 1), the same flag.
                hasGated = value.hasGated || value.gatedCount > 0,
                seenThrough = value.seenThrough,
            )
        }

    override suspend fun loadSummary(): AppResult<ActivitySummaryUi> =
        apiClient.getActivitySummary().map { value ->
            ActivitySummaryUi(
                badgeCount = value.badgeCount,
                flirtCount = value.flirtCount,
                likeCount = value.likeCount,
                albumRequestCount = value.albumRequestCount,
                partnerInviteCount = value.partnerInviteCount,
                latestBadgeOccurredAt = value.latestBadgeOccurredAt,
                countsCapped = value.countsCapped,
                psyncInviteCount = value.psyncInviteCount,
                albumGrantedCount = value.albumGrantedCount,
                latestBadgeTab = ActivityTabUi.fromApiValue(value.latestBadgeTab),
            )
        }

    override suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto> = apiClient.markActivitySeen(MarkActivitySeenRequestDto(tab = tab.apiValue, through = through))

    override suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto> = apiClient.dismissActivityEvent(eventId)

    override suspend fun likeBack(userId: String) = apiClient.likeBack(userId)

    override suspend fun likeBackCouple(
        userId: String,
        pairSessionId: String,
    ) = apiClient.likeBackCouple(userId, pairSessionId)

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> =
        apiClient.respondToAlbumAccessRequest(
            eventId = eventId,
            request = RespondAlbumAccessRequestDto(approve = approve),
        )
}
