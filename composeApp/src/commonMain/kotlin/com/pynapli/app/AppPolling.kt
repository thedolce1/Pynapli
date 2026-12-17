package com.pynapli.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * AC-2 badges (A10): runs [action] every [intervalMillis] while every flag in [gates] is true, and stops the
 * moment one turns false (the app hidden, a socket back up). Runs until cancelled. A poll never runs while the
 * app is hidden, so a backgrounded member never keeps looking "Online" through one.
 */
internal suspend fun pollWhile(
    gates: List<Flow<Boolean>>,
    intervalMillis: Long,
    action: suspend () -> Unit,
) {
    combine(gates) { values -> values.all { it } }
        .distinctUntilChanged()
        .collectLatest { open ->
            if (!open) return@collectLatest
            while (true) {
                delay(intervalMillis)
                action()
            }
        }
}

/**
 * MC-5 (P6): runs [action] every interval [intervals] currently gives, and not at all while it gives null (the app
 * hidden). A new interval restarts the wait. Runs until cancelled.
 */
internal suspend fun pollEvery(
    intervals: Flow<Long?>,
    action: suspend () -> Unit,
) {
    intervals
        .distinctUntilChanged()
        .collectLatest { intervalMillis ->
            if (intervalMillis == null) return@collectLatest
            while (true) {
                delay(intervalMillis)
                action()
            }
        }
}
