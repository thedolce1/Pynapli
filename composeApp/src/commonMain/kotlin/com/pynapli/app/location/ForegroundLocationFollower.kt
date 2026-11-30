package com.pynapli.app.location

import com.pynapli.app.PynapliAppGraph
import com.pynapli.app.grid.GridStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
 *   the permission already granted, the server already holding a location for this account). A
 *   member who never shared is never sent on another account's grant.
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
) {
    private var latest: DeviceLocation? = null
    private var worker: Job? = null

    /** A fix from the shell's foreground watch. Never prompts, never shows anything. */
    fun onFix(location: DeviceLocation) {
        latest = location
        if (worker?.isActive == true) return
        worker = scope.launch { drain() }
    }

    /** The OS watch stopped (background, hidden tab, sign-out): drop what is waiting. */
    fun stop() {
        worker?.cancel()
        worker = null
        latest = null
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
 * any of them flips, so a signed-out app or a member who never shared costs no location work.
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
