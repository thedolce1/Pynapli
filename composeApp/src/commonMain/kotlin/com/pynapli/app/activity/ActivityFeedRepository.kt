package com.pynapli.app.activity

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto

interface ActivityFeedRepository {
    suspend fun loadActivity(
        tab: ActivityTabUi,
        cursor: String? = null,
        limit: Int = ActivityFeedUi.DEFAULT_PAGE_SIZE,
    ): AppResult<ActivityFeedUi>

    suspend fun loadSummary(): AppResult<ActivitySummaryUi>

    /**
     * AC-2 badges (A5): the member opened [tab]; the server marks every row of it up to [through] (the feed's
     * seenThrough) seen, gated rows included.
     */
    suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto>

    suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto>

    /** Like back someone who liked the viewer; carries the match when it makes one. */
    suspend fun likeBack(userId: String): AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto>

    /**
     * P-3b: answer a couple's "liked you together" card in one call ([userId] the card's person,
     * [pairSessionId] its session). Default: the server's single like-back (fakes that don't model couples).
     */
    suspend fun likeBackCouple(
        userId: String,
        pairSessionId: String,
    ): AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto> = likeBack(userId)

    suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto>
}
