package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeCardDto

@Immutable
data class SwipeUiState(
    val deckSessionId: String? = null,
    val cards: List<SwipeCardDto> = emptyList(),
    val filters: List<SwipeFilterUi> = defaultSwipeFilters,
    val swipeFilters: SwipeFilters = SwipeFilters.defaults,
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    val isRewinding: Boolean = false,
    val isPaging: Boolean = false,
    val nextCursor: String? = null,
    val pendingActionCount: Int = 0,
    val pendingActionLimit: Int = MAX_PENDING_ACTIONS,
    val paywallMessage: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val pendingMatch: MatchDto? = null,
    // The card whose Pineapple Like note was refused (the recipient turned notes off). The screen
    // offers to send the same Pineapple Like without it.
    val noteRefusedCard: SwipeCardDto? = null,
    // S2-2 reach honesty: the viewer's contact reach from the server (null on Select), and whether this
    // deck is a city browse (with its place name), so the deck line and the upsell say the right thing.
    val contactReachMeters: Int? = null,
    val browsing: Boolean = false,
    val browsePlaceLabel: String? = null,
) {
    val topCard: SwipeCardDto? get() = cards.firstOrNull()
    val hasMore: Boolean get() = cards.isNotEmpty() || nextCursor != null
    val actionQueueFull: Boolean get() = pendingActionCount >= pendingActionLimit

    // S2-2: the deck holds people the viewer needs Select to like (the server marked them).
    val hasBeyondReachCards: Boolean get() = cards.any { it.beyondReach }
}
