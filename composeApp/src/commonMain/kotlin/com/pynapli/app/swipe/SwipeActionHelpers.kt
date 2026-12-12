package com.pynapli.app.swipe

import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeRewindResponseDto
import kotlin.random.Random

internal const val MAX_PENDING_ACTIONS = 10
internal const val PINEAPPLE_NOTE_NOT_ACCEPTED = "PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED"
internal const val DESTINATION_SELECT_REQUIRED = "DESTINATION_SELECT_REQUIRED"
internal const val RATE_LIMITED = "RATE_LIMITED"
internal const val INVALID_BROWSE_TOKEN = "INVALID_BROWSE_TOKEN"
internal const val PINEAPPLE_NOTE_TOO_LONG_MESSAGE = "Notes with a Pineapple Like are 140 characters or less."

// Stale deck recovery (S2-1). The deck session (30 minutes) or a card token the server no longer
// accepts (24 hours after the deal): deal a fresh deck, keep the queue.
internal val STALE_DECK_CODES =
    setOf("STALE_SWIPE_DECK_SESSION", "INVALID_SWIPE_DECK_SESSION", "INVALID_SWIPE_CARD_TOKEN", "INVALID_SWIPE_CURSOR")
internal const val INVALID_SWIPE_TARGET = "INVALID_SWIPE_TARGET"

// S2-1: the card was already swiped (another device got there first): the swipe is saved, drop the copy.
internal const val SWIPE_CARD_ALREADY_USED = "SWIPE_CARD_ALREADY_USED"

/** Client-side code for the notice about queued swipes the server could no longer accept. */
internal const val SWIPE_ACTIONS_DROPPED = "SWIPE_ACTIONS_DROPPED"
internal const val NOTHING_TO_REWIND_MESSAGE = "Only your last swipe from the past 24 hours can be rewound."

// RT-4 (R7), SEC-4 (#20): a rewound Pineapple Like keeps its unit spent (it was already delivered).
// Client-side notice code; the copy never says when anything comes back and shows no count.
internal const val PINEAPPLE_NOTE_NOT_REFUNDED = "PINEAPPLE_NOTE_NOT_REFUNDED"

// SEC-4 (#20): said for every rewound Pineapple Like, with or without a note (it was delivered at once).
internal const val PINEAPPLE_NOTE_NOT_REFUNDED_MESSAGE = "Your Pineapple Like was already delivered, so it stays used."

/** RT-4 review: inline notices that report what happened, not a failure (drawn neutral, not in error red). */
internal fun isInformationalSwipeNotice(code: String?): Boolean = code == PINEAPPLE_NOTE_NOT_REFUNDED

// A deck this old is replaced when the app comes back (the server's deck session lasts 30 minutes).
internal const val DECK_REFRESH_AFTER_MILLIS: Long = 25L * 60L * 1000L

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun swipeNowMillis(): Long =
    kotlin.time.Clock.System
        .now()
        .toEpochMilliseconds()

/** Queued swipes one flush had to drop for good, for honest copy and the follow-up. */
internal class DroppedSwipeActions(
    var stale: Int = 0,
    var unavailable: Int = 0,
    // Swipes made in a city browse that ended server-side (INVALID_BROWSE_TOKEN).
    var browseEnded: Int = 0,
) {
    fun isEmpty(): Boolean = stale == 0 && unavailable == 0 && browseEnded == 0

    fun message(): String? {
        val total = stale + unavailable + browseEnded
        if (total == 0) return null
        return when {
            browseEnded == total && total == 1 -> "Your city browse ended, so your swipe wasn't saved."
            browseEnded == total -> "Your city browse ended, so $total swipes weren't saved."
            unavailable == 0 && browseEnded == 0 && total == 1 -> "One swipe was too old to save, so we refreshed your deck."
            unavailable == 0 && browseEnded == 0 -> "$total swipes were too old to save, so we refreshed your deck."
            stale == 0 && browseEnded == 0 && total == 1 -> "That profile isn't available any more, so your swipe wasn't saved."
            stale == 0 && browseEnded == 0 -> "$total of those profiles aren't available any more, so those swipes weren't saved."
            else -> "$total swipes couldn't be saved. We refreshed your deck."
        }
    }
}

// Prefetch the next 30-card page once this many cards remain. Tuned for "never wait for a card"
// (SWIPE_IMPLEMENTATION_SPEC perf goal): a 10-card runway is several seconds even for very fast
// swipers, so the next page lands well before the deck empties on normal networks.
internal const val LOAD_MORE_THRESHOLD = 10

internal fun QueuedSwipeAction.paywallMessageFor(
    errorCode: String,
    browsePlaceLabel: String? = null,
): String? =
    when (errorCode) {
        "ENTITLEMENT_REQUIRED" -> "Social or Select is required."
        // G3-C / S2-2: browsing another city is free; liking people there, or anyone beyond the viewer's
        // reach at home, is Select. The copy says which (one server code for both).
        DESTINATION_SELECT_REQUIRED -> swipeReachUpsellMessage(browsing = browseToken != null, placeLabel = browsePlaceLabel)
        "PINEAPPLE_LIKE_INVENTORY_REQUIRED" ->
            if (action == SwipeAction.PINEAPPLE_LIKE && noteText != null) {
                "You're out of Pineapple Likes. Get more to send your note."
            } else {
                "You're out of Pineapple Likes. Get more to stand out."
            }
        else -> null
    }

/**
 * S2-2: why a like on a beyond-reach card opens the Select upsell. At home: "Liking people this far
 * away needs Select"; in a city browse: "Liking people in Lisbon needs Select".
 */
internal fun swipeReachUpsellMessage(
    browsing: Boolean,
    placeLabel: String?,
): String =
    if (browsing) {
        "Liking people in ${placeLabel ?: "another city"} needs Select"
    } else {
        "Liking people this far away needs Select"
    }

/**
 * S2-2: the deck line, like the Grid's "Messaging people farther than 100 km away needs Select", shown
 * while the deck holds cards the server marked beyond reach. Null otherwise (Select, all within reach).
 */
internal fun swipeContactReachNote(
    hasBeyondReachCards: Boolean,
    contactReachMeters: Int?,
    browsing: Boolean,
    browsePlaceLabel: String?,
    distanceUnit: String,
): String? {
    if (!hasBeyondReachCards) return null
    if (browsing) return swipeReachUpsellMessage(browsing = true, placeLabel = browsePlaceLabel)
    val reach =
        contactReachMeters?.let {
            formatDistanceForUnit(distanceMeters = it, fallbackLabel = null, distanceUnit = distanceUnit)
        } ?: return swipeReachUpsellMessage(browsing = false, placeLabel = null)
    return "Liking people farther than $reach away needs Select"
}

internal fun SwipeRewindResponseDto.toUi(): SwipeRewindUi? {
    val restoredCard = card ?: return null
    if (!rewound) return null
    return SwipeRewindUi(deckSessionId = deckSessionId, card = restoredCard, pineappleRefunded = pineappleRefunded)
}

internal fun List<SwipeCardDto>.withRestoredTopCard(card: SwipeCardDto): List<SwipeCardDto> =
    if (any { it.userId == card.userId }) {
        this
    } else {
        listOf(card) + this
    }

internal fun newSwipeActionId(random: Random = Random.Default): String {
    val bytes = random.nextBytes(16)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    val hex =
        bytes.joinToString(separator = "") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    return buildString(36) {
        append(hex.substring(0, 8))
        append('-')
        append(hex.substring(8, 12))
        append('-')
        append(hex.substring(12, 16))
        append('-')
        append(hex.substring(16, 20))
        append('-')
        append(hex.substring(20, 32))
    }
}

/** Shown while queued swipes wait for the connection; cleared as soon as the server answers again. */
internal const val SWIPE_RETRY_NOTICE = "Swipe saved. We will retry when the connection is back."

/** Drops the offline "we will retry" notice once the server has answered a queued swipe. */
internal fun SwipeUiState.withoutStaleRetryNotice(): SwipeUiState = if (errorMessage == SWIPE_RETRY_NOTICE) copy(errorCode = null, errorMessage = null) else this
