package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.SwipeCardDto

@Immutable
data class SwipeDeckUi(
    val deckSessionId: String? = null,
    val cards: List<SwipeCardDto>,
    val nextCursor: String? = null,
    val advancedFiltersApplied: Boolean = false,
    // S2-2: how far the viewer may like without Select (null on Select or from an older server).
    val contactReachMeters: Int? = null,
    // S2-4a: this "Matches you" deck is empty, and "Everyone" would not be.
    val everyoneWouldShowMore: Boolean = false,
    // S2-6a: the Free like allowance (null on Social / Select, or from an older server).
    val likesRemaining: Int? = null,
)

@Immutable
data class SwipeRewindUi(
    val deckSessionId: String,
    val card: SwipeCardDto,
    // RT-4 (R7): false when the rewound Pineapple Like carried a note, so its unit stayed spent.
    val pineappleRefunded: Boolean? = null,
)

@Immutable
data class QueuedSwipeAction(
    val actionId: String,
    val deckSessionId: String?,
    val card: SwipeCardDto,
    val action: String,
    val noteText: String? = null,
    // G3-C: the browse token of the deck the card came from, so a queued action replays against it.
    val browseToken: String? = null,
)
