package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.core.result.map
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto

interface SwipeRepository {
    suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi>

    suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?>

    /**
     * S2-6a: the swipe with the like allowance the server answered with. This default knows only the
     * match ([SwipeActionOutcome.allowanceReported] false); [ApiSwipeRepository] reports the allowance.
     */
    suspend fun submitActionOutcome(action: QueuedSwipeAction): AppResult<SwipeActionOutcome> =
        submitAction(action).map { match -> SwipeActionOutcome(match = match) }

    suspend fun rewind(): AppResult<SwipeRewindUi?>
}
