package com.pynapli.app.time

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The device clock now, in epoch milliseconds. */
@OptIn(ExperimentalTime::class)
internal fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

/** How often [rememberNowMillis] moves on: the finest step [relativeTimeLabel] shows is a minute. */
internal const val NOW_TICK_MILLIS = 60_000L

/**
 * A clock for a screen of relative time labels (Activity comb A13: "now", "4m"), read once at screen level and passed
 * down to [relativeTimeLabel], so the labels move on each minute without a refetch. Ticks only while [active] (the app
 * is visible and the screen is in front); turning active again reads the clock at once, so a label never shows a
 * stale age on return.
 */
@Composable
internal fun rememberNowMillis(active: Boolean = true): Long {
    val now by produceState(initialValue = currentTimeMillis(), active) {
        if (!active) return@produceState
        while (true) {
            value = currentTimeMillis()
            delay(NOW_TICK_MILLIS)
        }
    }
    return now
}
