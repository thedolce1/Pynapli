package com.pynapli.app.location

import com.pynapli.app.PynapliAppGraph
import com.pynapli.app.grid.GridStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The common half of the foreground location watch (G3-E, GRID_IMPLEMENTATION_SPEC "Location
 * Strategy"): every shell's OS watch (Android `LocationManagerCompat`, iOS `CLLocationManager`, the
 * browser's `watchPosition`) hands its fixes to [onFix] and nothing else. The rules live here, once:
 *
 * - Each fix passes [allowed] first ([silentLocationRefreshAllowed]: signed in, no sign-up stepper,
 *   the permission already granted, the server already holding a location for this account). An
 *   account the server holds no location for is healed by one visible fix instead
 *   ([silentLocationHealAllowed]); the watch starts after the next live Grid answer.
 * - It goes through the silent path ([LocationStateHolder.submitLocation] with `silent = true`), so
 *   only the snapped cell ever leaves the device, and only when the cell changed (and the move
 *   passed the 250 m floor). Nothing is shown, nothing is logged.
 * - At most one send every [minSendInterval] (45 s, counted from each attempt, a failed one
 *   included). Fixes arriving meanwhile are conflated: the newest one is sent when the window ends,
 *   so the last cell of a trip is never lost. On a highway that is at most 80 sends an hour, well
 *   under the server's 360 an hour.
 * - When a send moved the server's cell, the Grid follows it ([GridStateHolder.followMovement]:
 *   swapped in place at the top, otherwise held behind the pill), never with a spinner. Unless
 *   [movementMovesGrid] says no: in Travel mode the Grid is centred on the travel place, so device
 *   movement still updates the home cell silently but never refetches the Grid.
 *
 * - Tonight T4c heartbeat: while [LocationStateHolder.checkInHeartbeat] is on (a venue check-in is
 *   held, or the member has the venue picker or check-in confirmation open), the last fix this watch delivered is sent again once [LocationStateHolder.heartbeatDue]
 *   says 5 minutes have passed, even though the member has not moved (the OS watch only reports
 *   after 200 m, so a member standing in a club gets no new fix). Only while the watch is running:
 *   [stop] forgets the fix, so a backgrounded app or a hidden tab never re-asserts an old place; the
 *   server then lets the check-in go stale (off the roster after 10 minutes, checked out after 30).
 *
 * Main-thread only, like the shells' callbacks that feed it ([latest] and [worker] are not
 * synchronised; every read-and-return happens without a suspension in between).
 */
class ForegroundLocationFollower(
    private val locationStateHolder: LocationStateHolder,
    private val grid: GridStateHolder,
    private val scope: CoroutineScope,
    private val allowed: () -> Boolean,
    private val movementMovesGrid: () -> Boolean,
    private val minSendInterval: Duration = MIN_SEND_INTERVAL,
    private val heartbeatTick: Duration = HEARTBEAT_TICK,
) {
    private var latest: DeviceLocation? = null
    private var worker: Job? = null

    // The newest fix of the running watch, kept (unlike [latest]) for the check-in heartbeat.
    private var lastWatchedFix: DeviceLocation? = null
    private var heartbeatWorker: Job? = null

    /** A fix from the shell's foreground watch. Never prompts, never shows anything. */
    fun onFix(location: DeviceLocation) {
        lastWatchedFix = location
        if (heartbeatWorker?.isActive != true) heartbeatWorker = scope.launch { heartbeat() }
        queue(location)
    }

    private fun queue(location: DeviceLocation) {
        latest = location
        if (worker?.isActive == true) return
        worker = scope.launch { drain() }
    }

    /** The OS watch stopped (background, hidden tab, sign-out): drop what is waiting. */
    fun stop() {
        worker?.cancel()
        worker = null
        latest = null
        heartbeatWorker?.cancel()
        heartbeatWorker = null
        lastWatchedFix = null
    }

    /**
     * Checks whether a check-in heartbeat is due when it is switched on (so a member opening the
     * venue picker gets a fresh location to the server at once) and then once per [heartbeatTick];
     * if due, queues the watch's last fix through the usual drain (same throttle, same [allowed]
     * gate). A failed send leaves the heartbeat due, so it is tried again on the next tick rather
     * than 5 minutes later.
     */
    private suspend fun heartbeat() {
        coroutineScope {
            launch {
                locationStateHolder.checkInHeartbeat.collect { on -> if (on) queueHeartbeatIfDue() }
            }
            while (true) {
                delay(heartbeatTick)
                queueHeartbeatIfDue()
            }
        }
    }

    private fun queueHeartbeatIfDue() {
        val fix = lastWatchedFix ?: return
        if (locationStateHolder.heartbeatDue() && latest == null && worker?.isActive != true) queue(fix)
    }

    private suspend fun drain() {
        while (true) {
            val fix = latest ?: return
            latest = null
            if (!allowed()) continue
            val result = locationStateHolder.submitLocation(fix, silent = true)
            if (result.gridRefresh != GridLocationRefresh.None && movementMovesGrid()) grid.followMovement()
            if (result.attempted) delay(minSendInterval)
        }
    }

    companion object {
        /** The client-side floor between two watched sends. */
        val MIN_SEND_INTERVAL: Duration = 45.seconds

        /** How often the check-in heartbeat looks whether a send is due (sends stay 5 minutes apart). */
        val HEARTBEAT_TICK: Duration = 60.seconds
    }
}

/**
 * The follower for this graph; the shell supplies only its [scope] (main thread) and whether the OS
 * or browser permission is granted right now. Device movement moves the Grid only while Travel mode
 * is off and no city is being browsed: then the Grid is centred on the travel place or the browsed city.
 */
fun PynapliAppGraph.foregroundLocationFollower(
    scope: CoroutineScope,
    osPermissionGranted: () -> Boolean,
): ForegroundLocationFollower =
    ForegroundLocationFollower(
        locationStateHolder = locationStateHolder,
        grid = gridStateHolder,
        scope = scope,
        allowed = { silentLocationRefreshAllowed(osPermissionGranted()) },
        movementMovesGrid = {
            val travel = travelLocationStateHolder?.state?.value
            travel?.current == null && travel?.isBrowsing != true
        },
    )

/**
 * Whether a shell should run its foreground watch at all, apart from the OS permission (which each
 * shell checks itself): the account parts of [silentLocationRefreshAllowed], live. A shell starts its
 * watch while this is true and the app is in front with the permission granted, and stops it when
 * any of them flips, so a signed-out app or an account without a server location costs no watch.
 */
fun PynapliAppGraph.foregroundLocationWatchEligible(): Flow<Boolean> =
    combine(
        authStateHolder.state.map { it.authenticated },
        onboardingStateHolder?.state?.map { it.active } ?: flowOf(false),
        gridStateHolder.serverHasLocation,
    ) { signedIn, onboardingActive, serverHasLocation ->
        silentLocationRefreshAllowed(
            signedIn = signedIn,
            onboardingActive = onboardingActive,
            osPermissionGranted = true,
            serverHasLocation = serverHasLocation,
        )
    }.distinctUntilChanged()
