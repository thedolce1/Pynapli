package com.pynapli.app.psync

import com.pynapli.shared.network.PresenceStreamClient
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Live online dots on the Psync deck (P-4 L4, S2-7 as on the Swipe deck): one presence socket on the Swipe
 * surface, watching [PsyncStateHolder.presenceWatchedUserIds] while the Psync deck is live, on screen and
 * the app is visible, and closed otherwise. The server follows an id only while it is on the viewer's own
 * live Psync deck (PsyncPresenceWatchLookup), under the Swipe surface's presence gate.
 *
 * Run it only while the Psync surface is composed (AppOverlays); each (re)open gets a snapshot, so dots
 * missed while it was closed are put right.
 */
class PsyncPresenceStreamCoordinator(
    private val client: PresenceStreamClient,
    private val psyncStateHolder: PsyncStateHolder,
    private val appVisible: Flow<Boolean> = flowOf(true),
) {
    suspend fun run() {
        val watched =
            psyncStateHolder.presenceWatchedUserIds
                .combine(appVisible) { ids, visible -> if (visible) ids else emptySet() }
                .distinctUntilChanged()
        watched
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
            .collectLatest { active ->
                if (!active) return@collectLatest
                client
                    .connect(watched.filter { it.isNotEmpty() }, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)
                    .collect { delta -> psyncStateHolder.applyPresenceDelta(delta) }
            }
    }
}
