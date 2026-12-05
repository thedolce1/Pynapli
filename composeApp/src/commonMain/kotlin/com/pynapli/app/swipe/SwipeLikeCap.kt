package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.MatchDto

/**
 * S2-6a, the Free like cap (MONETIZATION_SPEC: 50 likes per 12 hours from the first like). The server is
 * the authority; the app only mirrors the likes left that the deck and each swipe answer carry. Founder
 * rule 2026-12-04: the app never says when or how soon the likes refill: no time, no countdown, no number.
 * The server sends no reset time at all. Pass and the Pineapple Like (its own inventory) stay free.
 */
internal const val OUT_OF_LIKES = "OUT_OF_LIKES"

/** The "You're out of likes" sheet's body: warm and vague on purpose (no time, no number). */
internal const val OUT_OF_LIKES_BODY = "Your likes refill soon. Check back in a little while, or get unlimited likes now."

/**
 * What a swipe answered. [allowanceReported] false: the repository could not say (a test fake, or an
 * implementation without the S2-6a field), so the known allowance is left as it is.
 */
@Immutable
data class SwipeActionOutcome(
    val match: MatchDto?,
    val likesRemaining: Int? = null,
    val allowanceReported: Boolean = false,
)

internal object SwipeOutOfLikesTags {
    const val SHEET = "swipe-out-of-likes-sheet"
    const val BODY = "swipe-out-of-likes-body"
    const val GET_UNLIMITED = "swipe-out-of-likes-get-unlimited"
    const val KEEP_BROWSING = "swipe-out-of-likes-keep-browsing"
}
