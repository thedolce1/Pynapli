package com.pynapli.server.subscriptions

import java.time.Duration

/**
 * Boost's timing, in one place (MONETIZATION_SPEC "Boost", founder decision 2026-11-27).
 *
 * [DURATION] is how long a new Boost runs: activation writes `ends_at = starts_at + DURATION`, and the
 * app's countdown and the Boost report read that row's own window, so a Boost started before a change
 * keeps the length it started with. [VIEWED_ME_UNLOCK_AFTER_END] is how long after a Boost ENDS the
 * booster's Viewed Me stays fully revealed whatever their plan (it is revealed for the Boost itself
 * too): the window is `[starts_at, ends_at + VIEWED_ME_UNLOCK_AFTER_END)`.
 */
object BoostPolicy {
    val DURATION: Duration = Duration.ofMinutes(60)

    val VIEWED_ME_UNLOCK_AFTER_END: Duration = Duration.ofHours(24)

    /** "60 minutes", for the store copy, from [DURATION]. */
    fun durationLabel(): String = "${DURATION.toMinutes()} minutes"
}
