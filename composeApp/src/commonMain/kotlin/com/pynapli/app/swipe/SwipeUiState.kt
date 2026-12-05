package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeCardDto

@Immutable
data class SwipeUiState(
    val deckSessionId: String? = null,
    val cards: List<SwipeCardDto> = emptyList(),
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
    // S2-2: cards whose like the server refused for reach in this deck (DESTINATION_SELECT_REQUIRED, or
    // the far-attempt cap). The next like on one of them upsells without a request; cleared on a new
    // deck. A `beyondReach` card not in here still sends its like (founder decision 2026-12-02).
    val reachRefusedUserIds: Set<String> = emptySet(),
    // S2-4a: the "Matches you" deck came back empty but "Everyone" would deal people, so the empty
    // state offers "Show everyone". Set by a fresh deck only.
    val everyoneWouldShowMore: Boolean = false,
    // S2-6a, the Free like cap: likes left and when the window resets, as the server last said (null:
    // unlimited, or not known yet). [outOfLikes] is the open "You're out of likes" sheet.
    val likesRemaining: Int? = null,
    val likesResetAtMillis: Long? = null,
    val outOfLikes: OutOfLikesUi? = null,
) {
    // S2-6b: the quick chips' active states come from the filters, never from a stored chip.
    val filters: List<SwipeFilterUi> get() = swipeFilters.quickChips()

    // S2-6a: no like left as last known: until this time a plain like springs back and opens the sheet
    // instead of leaving the deck. Null: likes are not locked. Clock-aware by design (S2-6a review): the
    // card compares it with the clock at the moment of the gesture, so the first like after the window
    // resets goes through even if nothing has recomposed since.
    val plainLikeLockedUntilMillis: Long?
        get() = likesResetAtMillis?.takeIf { likesRemaining != null && likesRemaining <= 0 }

    /** S2-6a: a plain like is locked at [nowMillis] (none left, and the window has not reset yet). */
    fun plainLikeLockedAt(nowMillis: Long): Boolean = likesExhausted(likesRemaining, likesResetAtMillis, nowMillis)

    val topCard: SwipeCardDto? get() = cards.firstOrNull()
    val hasMore: Boolean get() = cards.isNotEmpty() || nextCursor != null
    val actionQueueFull: Boolean get() = pendingActionCount >= pendingActionLimit

    // S2-2: the deck holds people the viewer needs Select to like (the server marked them).
    val hasBeyondReachCards: Boolean get() = cards.any { it.beyondReach }
}
