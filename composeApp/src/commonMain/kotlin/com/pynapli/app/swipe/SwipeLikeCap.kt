package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.MatchDto
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * S2-6a, the Free like cap (MONETIZATION_SPEC: 50 likes per 12 hours from the first like). The server is
 * the authority; the app only mirrors the allowance the deck and each swipe answer carry, so a like at 0
 * is stopped without a request and the "out of likes" sheet says when the likes refill. Pass and the
 * Pineapple Like (its own inventory) stay free. No running counter is shown on the card.
 */
internal const val OUT_OF_LIKES = "OUT_OF_LIKES"

/** ApiErrorDto.details key on an OUT_OF_LIKES refusal: when the window resets (ISO instant). */
internal const val LIKES_RESET_AT_DETAIL = "likesResetAt"

/** The open "You're out of likes" sheet; [resetAtMillis] null when the server did not say. */
@Immutable
data class OutOfLikesUi(
    val resetAtMillis: Long?,
)

/**
 * What a swipe answered. [allowanceReported] false: the repository could not say (a test fake, or an
 * implementation without the S2-6a fields), so the known allowance is left as it is.
 */
@Immutable
data class SwipeActionOutcome(
    val match: MatchDto?,
    val likesRemaining: Int? = null,
    val likesResetAt: String? = null,
    val allowanceReported: Boolean = false,
)

/** "2026-12-04T21:40:00Z" to epoch millis; null for null or anything unparseable. */
@OptIn(ExperimentalTime::class)
internal fun parseInstantMillis(iso: String?): Long? =
    iso?.let { value -> runCatching { Instant.parse(value).toEpochMilliseconds() }.getOrNull() }

/**
 * A plain like must be stopped on the device: none left in a window that has not reset yet. A window
 * that has reset (its time passed) lets the like go to the server, which answers for the new window.
 */
internal fun likesExhausted(
    likesRemaining: Int?,
    likesResetAtMillis: Long?,
    nowMillis: Long,
): Boolean = likesRemaining != null && likesRemaining <= 0 && likesResetAtMillis != null && likesResetAtMillis > nowMillis

/**
 * The sheet's body: "Your likes refill at 9:40 pm." the same day, "Your likes refill tomorrow at 9:40 am."
 * on the next day (the window is 12 hours, so never later), on the device's clock.
 */
@OptIn(ExperimentalTime::class)
internal fun outOfLikesRefillText(
    resetAtMillis: Long?,
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): String {
    if (resetAtMillis == null || resetAtMillis <= nowMillis) return "Your likes refill soon."
    val reset = Instant.fromEpochMilliseconds(resetAtMillis).toLocalDateTime(timeZone)
    val now = Instant.fromEpochMilliseconds(nowMillis).toLocalDateTime(timeZone)
    val clock = twelveHourClock(reset.hour, reset.minute)
    return if (reset.date == now.date) "Your likes refill at $clock." else "Your likes refill tomorrow at $clock."
}

/** 21:40 to "9:40 pm", 0:05 to "12:05 am". */
internal fun twelveHourClock(
    hour: Int,
    minute: Int,
): String {
    val displayHour = if (hour % 12 == 0) 12 else hour % 12
    val suffix = if (hour < 12) "am" else "pm"
    return "$displayHour:${minute.toString().padStart(2, '0')} $suffix"
}

internal object SwipeOutOfLikesTags {
    const val SHEET = "swipe-out-of-likes-sheet"
    const val BODY = "swipe-out-of-likes-body"
    const val GET_UNLIMITED = "swipe-out-of-likes-get-unlimited"
    const val KEEP_BROWSING = "swipe-out-of-likes-keep-browsing"
}
