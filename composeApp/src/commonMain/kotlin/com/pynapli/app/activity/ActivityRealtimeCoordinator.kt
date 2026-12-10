package com.pynapli.app.activity

import com.pynapli.shared.network.ActivityStreamClient

class ActivityRealtimeCoordinator(
    private val client: ActivityStreamClient,
    private val activityStateHolder: ActivityStateHolder,
    /** A match delta (either side of a new match): refetch the unseen "It's a match" moments. */
    private val onMatch: suspend () -> Unit = {},
) {
    suspend fun run() {
        try {
            // Back after a drop: anything that happened meanwhile had no delta, so refetch (HTTP is canonical).
            client
                .connect(
                    onReconnected = {
                        activityStateHolder.onRealtimeReconnected()
                        onMatch()
                    },
                    // AC-2 badges (A10): the slow summary poll runs only while this socket is down.
                    onSessionChanged = activityStateHolder::setRealtimeConnected,
                ).collect { delta ->
                    // AC-2 badges (A6, A9): the delta's own tab refetches; the summary decides the badge and banner.
                    activityStateHolder.onRealtimeDelta(delta)
                    if (delta.type == MATCH_DELTA_TYPE) onMatch()
                }
        } finally {
            activityStateHolder.setRealtimeConnected(false)
        }
    }

    private companion object {
        const val MATCH_DELTA_TYPE = "match"
    }
}
