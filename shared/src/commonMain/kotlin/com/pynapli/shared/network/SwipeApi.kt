package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MarkMatchesCelebratedResponseDto
import com.pynapli.shared.network.dto.MatchCelebrationsResponseDto
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import com.pynapli.shared.network.dto.SwipeRewindResponseDto

/**
 * Swipe slice of the API surface, split out of the monolithic [PynapliApiClient]
 * (which now composes the per-feature interfaces). Covers the swipe deck, swipe
 * actions, rewind, and like-back. Signatures are unchanged.
 */
interface SwipeApi {
    suspend fun querySwipeDeck(request: SwipeDeckRequestDto = SwipeDeckRequestDto()): AppResult<SwipeDeckResponseDto>

    suspend fun submitSwipeAction(request: SwipeActionRequestDto): AppResult<SwipeActionResponseDto>

    suspend fun rewindSwipeAction(): AppResult<SwipeRewindResponseDto>

    /** Like back [targetUserId], who has liked the viewer. A match comes back when it makes one. */
    suspend fun likeBack(targetUserId: String): AppResult<SwipeActionResponseDto>

    /**
     * P-3b: answer a Psync couple's "liked you together" card ([targetUserId] is the card's person, the
     * session is ActivityEventDto.pairSessionId) in ONE call. The response's `match` and `pairMatch` name
     * exactly who matched. Default for test fakes.
     */
    suspend fun likeBackCouple(
        targetUserId: String,
        pairSessionId: String,
    ): AppResult<SwipeActionResponseDto> = AppResult.Failure(AppError("UNSUPPORTED", "Not available."))

    /**
     * Unmatch [targetUserId] (S2-1): the match and its conversation go for both people, silently.
     * Idempotent. [conversationId] (P-8): the open conversation the Unmatch came from; in a Psync couple group
     * the target ends both partners' matches at once. Default for test fakes.
     */
    suspend fun unmatch(
        targetUserId: String,
        conversationId: String? = null,
    ): AppResult<com.pynapli.shared.network.dto.UnmatchResponseDto> = AppResult.Failure(AppError("UNSUPPORTED", "Not available."))

    /** Matches the viewer has not seen the "It's a match" moment for yet (server-owned, cross-device). */
    suspend fun getMatchCelebrations(): AppResult<MatchCelebrationsResponseDto> = AppResult.Failure(AppError("UNSUPPORTED", "Not available."))

    /** Idempotent: marks those moments seen for the viewer on every device. */
    suspend fun markMatchesCelebrated(matchIds: List<String>): AppResult<MarkMatchesCelebratedResponseDto> = AppResult.Failure(AppError("UNSUPPORTED", "Not available."))
}
