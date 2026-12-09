package com.pynapli.app.location

import com.pynapli.app.grid.GridStateHolder
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.location.snapToLocationCell
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.CurrentLocationDto
import com.pynapli.shared.network.dto.UpdateCurrentLocationRequestDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
class LocationStateHolder(
    private val repository: LocationUpdateRepository,
    /** The device clock, for the check-in heartbeat's 5-minute floor; a parameter so tests can move it. */
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val _state = MutableStateFlow(LocationUiState())
    val state: StateFlow<LocationUiState> = _state.asStateFlow()
    private var lastSubmittedDeviceLocation: DeviceLocation? = null

    /** When a send last succeeded (any kind), for the heartbeat's floor. Memory only. */
    private var lastSentAtMillis: Long? = null

    private val _checkInHeartbeat = MutableStateFlow(false)

    /**
     * Tonight T4c (PLAYING_TONIGHT_SPEC "Location heartbeat (client, T4c)"): true while the member
     * holds a venue check-in (pending or live), and while the venue picker or the check-in
     * confirmation is open (checking in needs a location reported in the last 10 minutes, which a
     * member sitting still would otherwise never send). The server drops a check-in whose own location is
     * older than 10 minutes from the roster and the crowd, and checks it out after 30, so while this
     * is on a fix is sent at least every [CHECK_IN_HEARTBEAT_MILLIS] even when the member has not
     * moved: the 250 m movement floor and the same-cell skip don't apply to that send. Turned on and
     * off by the Playing Tonight holder only; [reset] (sign-out) turns it off.
     */
    val checkInHeartbeat: StateFlow<Boolean> = _checkInHeartbeat.asStateFlow()

    fun setCheckInHeartbeat(enabled: Boolean) {
        _checkInHeartbeat.value = enabled
    }

    /**
     * Whether a heartbeat send is due now: the heartbeat is on and nothing was sent in the last
     * [CHECK_IN_HEARTBEAT_MILLIS]. Never more often than that, whatever asks.
     */
    fun heartbeatDue(): Boolean {
        if (!_checkInHeartbeat.value) return false
        val last = lastSentAtMillis ?: return true
        return nowMillis() - last >= CHECK_IN_HEARTBEAT_MILLIS
    }

    /**
     * T1: the cell this device last sent (what the server already holds for this member), for
     * centring the member's own Tonight map. Read on this device only; never sent or logged.
     */
    val lastSentCell: DeviceLocation?
        get() = lastSubmittedDeviceLocation?.toCell()

    /**
     * Bumped by [reset]. A submit that started under an older epoch belongs to the account that
     * signed out, so its answer must not write that account's anchor or location into the next one.
     */
    private var epoch = 0

    /**
     * The signed-in account's id, or null while signed out. Bound once by the app graph
     * ([bindAccount]); unbound (tests, a holder used on its own) every fix counts as the same account.
     */
    private var accountSource: () -> String? = { UNBOUND_ACCOUNT }

    /** Wires the account check of [beginFix] / [isCurrent] to the session. Called once by the app graph. */
    fun bindAccount(source: () -> String?) {
        accountSource = source
    }

    /**
     * LOC-1, the one guard every shell's fix goes through (Android, iOS, web, desktop). A fix can take
     * seconds (two providers at 15 s each on Android, a browser prompt, CoreLocation): starting one
     * records the signed-in account and this holder's [epoch]. When the answer lands, [submitAndRefresh]
     * and the `mark*` calls given the ticket drop it if the member signed out (or another account signed
     * in) meanwhile, so a fix is never sent for the wrong account or while signed out, and a late
     * failure never writes an error onto the next account's fresh state. Null while signed out: take no
     * fix. [visible] fixes show progress ([beginUpdate]); the heal and the retry are visible too.
     */
    fun beginFix(visible: Boolean = true): LocationFixTicket? {
        val account = accountSource() ?: return null
        if (visible) beginUpdate()
        return LocationFixTicket(epoch = epoch, account = account)
    }

    /** Same account still signed in, and no sign-out since [ticket] was issued. */
    fun isCurrent(ticket: LocationFixTicket): Boolean = ticket.epoch == epoch && accountSource() == ticket.account

    /** A null ticket is a caller with no fix of its own to check (the tests, the foreground watch). */
    private fun stale(ticket: LocationFixTicket?): Boolean = ticket != null && !isCurrent(ticket)

    /**
     * Signed out (or the session died): forget the previous account's location, so the next account
     * on this device gets its own Location step and its first fix is always sent. Without this the
     * movement anchor would drop a fix under 250 m from where the last account stood, and the
     * non-null `currentLocation` would auto-continue the next account's Location step.
     */
    fun reset() {
        epoch += 1
        lastSubmittedDeviceLocation = null
        lastSentAtMillis = null
        _checkInHeartbeat.value = false
        servicesOffNoticeDismissed = false
        _state.value = LocationUiState()
    }

    /** The member closed the services-off banner: it stays away until sign-out. */
    private var servicesOffNoticeDismissed = false

    fun beginUpdate() {
        _state.update { current ->
            current.copy(isUpdating = true, errorMessage = null, blockedReason = null, permissionDenied = false)
        }
    }

    /**
     * LOC-1 services-off banner. The shell calls this on each return to the foreground with whether the
     * banner is wanted ([servicesOffNoticeWanted]); it shows unless the member closed it this session.
     * Separate from [markServicesOff], which answers a member's own ask (error copy, Open Settings) and
     * would otherwise leak into the location-required card and the retry on return.
     */
    fun setServicesOffNotice(wanted: Boolean) {
        _state.update { current -> current.copy(servicesOffNotice = wanted && !servicesOffNoticeDismissed) }
    }

    fun dismissServicesOffNotice() {
        servicesOffNoticeDismissed = true
        _state.update { current -> current.copy(servicesOffNotice = false) }
    }

    /**
     * The OS (or browser) said no. [permanently] when asking again would not show a prompt (Android
     * "Don't allow" twice or "Don't ask again", a browser that remembers the block): the screen then
     * offers the way to Settings instead of a button that can no longer ask. Dropped when [ticket] is
     * stale ([beginFix]).
     */
    fun markPermissionDenied(
        permanently: Boolean = false,
        ticket: LocationFixTicket? = null,
    ) {
        if (stale(ticket)) return
        _state.update { current ->
            current.copy(
                isUpdating = false,
                errorMessage = "Location permission is required to load nearby profiles.",
                blockedReason = if (permanently) LocationBlockedReason.PermissionBlocked else null,
                permissionDenied = true,
            )
        }
    }

    /**
     * LOC-1: the permission is granted again (iOS reports it from `locationManagerDidChangeAuthorization`).
     * A "blocked for good" from an earlier refusal no longer holds, so the screens offer Share again
     * instead of Settings only. The error stays, so the ask still counts as unanswered and the retry
     * on return answers it.
     */
    fun permissionGrantedAgain() {
        _state.update { current ->
            if (current.blockedReason == LocationBlockedReason.PermissionBlocked || current.permissionDenied) {
                current.copy(
                    blockedReason = current.blockedReason.takeIf { it != LocationBlockedReason.PermissionBlocked },
                    permissionDenied = false,
                )
            } else {
                current
            }
        }
    }

    /** Device location services are switched off for the whole device, so no app can get a fix. */
    fun markServicesOff(ticket: LocationFixTicket? = null) {
        if (stale(ticket)) return
        _state.update { current ->
            current.copy(
                isUpdating = false,
                errorMessage = "Location services are turned off on this device.",
                blockedReason = LocationBlockedReason.ServicesOff,
            )
        }
    }

    /**
     * No fix came back (no provider answered in time, the browser had none). [message] says what to
     * check; the Location step then offers "Try again" (LOC-1: never a skip). Dropped when [ticket] is
     * stale ([beginFix]).
     */
    fun markUnavailable(
        ticket: LocationFixTicket? = null,
        message: String = LOCATION_UNAVAILABLE_MESSAGE,
    ) {
        if (stale(ticket)) return
        _state.update { current ->
            current.copy(
                isUpdating = false,
                errorMessage = message,
                blockedReason = null,
            )
        }
    }

    /**
     * Sends [location] when it moved far enough (see [gridRefreshFor]). [silent] is the resume path
     * (the member did not ask): nothing on screen shows progress or an error, and a fix still in the
     * last sent cell is not sent at all, since the server would see the same cell.
     */
    suspend fun submitLocation(
        location: DeviceLocation,
        silent: Boolean = false,
    ): LocationUpdateResult {
        if (!silent) {
            _state.update { current ->
                current.copy(isUpdating = true, errorMessage = null, blockedReason = null, permissionDenied = false)
            }
        }

        val previous = lastSubmittedDeviceLocation
        val sameCell = previous != null && previous.toCell() == location.toCell()
        val gridRefresh = if (silent && sameCell) GridLocationRefresh.None else gridRefreshFor(location)
        // T4c heartbeat: while a venue check-in is held, a fix that would otherwise be skipped (same
        // cell, under 250 m) is still sent once the 5-minute floor has passed, so the server keeps
        // seeing a fresh own location. It refreshes nothing on screen and keeps the movement anchor.
        val heartbeat = gridRefresh == GridLocationRefresh.None && heartbeatDue()
        if (gridRefresh == GridLocationRefresh.None && !heartbeat) {
            if (!silent) {
                _state.update { current ->
                    current.copy(isUpdating = false, errorMessage = null)
                }
            }
            return LocationUpdateResult(submitted = false, gridRefresh = GridLocationRefresh.None)
        }

        // Location privacy: only the cell centre leaves the device, with no accuracy figure. The
        // precise fix stays in memory as the movement anchor so the 250 m / 1 km decisions above
        // behave exactly as before; it is never persisted or logged.
        val startedEpoch = epoch
        val result = repository.updateCurrentLocation(location.toCell())
        if (startedEpoch != epoch) {
            // Signed out while this was in flight: the answer belongs to the previous account.
            return LocationUpdateResult(submitted = false, gridRefresh = GridLocationRefresh.None, attempted = true)
        }
        return when (result) {
            is AppResult.Success -> {
                if (!heartbeat) lastSubmittedDeviceLocation = location
                lastSentAtMillis = nowMillis()
                _state.update { current ->
                    current.copy(
                        // A silent send never ends a share the member started meanwhile.
                        isUpdating = if (silent) current.isUpdating else false,
                        currentLocation = result.value,
                        // Location works now (back from Settings, say): drop any stale denial copy.
                        errorMessage = null,
                        blockedReason = null,
                        permissionDenied = false,
                    )
                }
                LocationUpdateResult(submitted = true, gridRefresh = gridRefresh)
            }

            is AppResult.Failure -> {
                if (!silent) {
                    _state.update { current ->
                        current.copy(
                            isUpdating = false,
                            errorMessage = result.error.message,
                        )
                    }
                }
                LocationUpdateResult(submitted = false, gridRefresh = GridLocationRefresh.None, attempted = true)
            }
        }
    }

    private fun gridRefreshFor(location: DeviceLocation): GridLocationRefresh {
        val previous = lastSubmittedDeviceLocation ?: return GridLocationRefresh.Refresh
        val movementMeters = previous.distanceMetersTo(location)
        return when {
            movementMeters < SMALL_MOVEMENT_THRESHOLD_METERS -> GridLocationRefresh.None
            movementMeters < LARGE_MOVEMENT_THRESHOLD_METERS -> GridLocationRefresh.QuietRefresh
            else -> GridLocationRefresh.Refresh
        }
    }

    companion object {
        private const val UNBOUND_ACCOUNT = ""
        private const val SMALL_MOVEMENT_THRESHOLD_METERS = 250.0
        private const val LARGE_MOVEMENT_THRESHOLD_METERS = 1_000.0

        /** T4c: the heartbeat's floor and target, at least one send every 5 minutes while checked in. */
        const val CHECK_IN_HEARTBEAT_MILLIS = 5L * 60_000L
    }
}

/**
 * Submits [location], then refreshes [grid] the way the result asks: quietly for a small move (cards
 * stay on screen), fully for a big one, not at all when nothing changed. Every shell's location adapter
 * calls this instead of repeating the dispatch.
 */
suspend fun LocationStateHolder.submitAndRefresh(
    location: DeviceLocation,
    grid: GridStateHolder,
    ticket: LocationFixTicket? = null,
): LocationUpdateResult {
    // LOC-1: the fix was started for an account that is no longer the one signed in (or nobody is):
    // drop it, sending nothing and writing nothing (sign-out already reset this holder).
    if (ticket != null && !isCurrent(ticket)) return LocationUpdateResult(submitted = false, gridRefresh = GridLocationRefresh.None)
    val result = submitLocation(location)
    when (result.gridRefresh) {
        GridLocationRefresh.None -> Unit
        GridLocationRefresh.QuietRefresh -> grid.load(quiet = true)
        GridLocationRefresh.Refresh -> grid.load()
    }
    return result
}

/**
 * The resume path (app back in the foreground, browser tab visible again), for a member who already
 * granted location: sends the fix silently and only when its cell changed, then refreshes [grid]
 * quietly so the cards on screen swap in place, never behind a spinner. Shells call this only when
 * [silentLocationRefreshAllowed] says so, which includes the permission already being granted, so it
 * can never prompt.
 */
suspend fun LocationStateHolder.refreshInBackground(
    location: DeviceLocation,
    grid: GridStateHolder,
): LocationUpdateResult {
    val result = submitLocation(location, silent = true)
    if (result.gridRefresh != GridLocationRefresh.None) grid.load(quiet = true)
    return result
}

/** What [LocationStateHolder.beginFix] hands a shell: the account and session a running fix belongs to. */
class LocationFixTicket internal constructor(
    internal val epoch: Int,
    internal val account: String,
)

/** No fix came back. The Location step shows it with "Try again". */
const val LOCATION_UNAVAILABLE_MESSAGE = "We couldn't get your location. Check that location is on, then try again."

data class LocationUpdateResult(
    val submitted: Boolean,
    val gridRefresh: GridLocationRefresh,
    /**
     * The fix went to the server, whatever it answered (a refused or failed send included). The
     * foreground watch throttles on this, so a failing server is not asked again on every fix.
     */
    val attempted: Boolean = submitted,
)

enum class GridLocationRefresh {
    None,
    QuietRefresh,
    Refresh,
}

/** The fix snapped to its 0.01-degree cell (the server's `pynapli_location_cell`), without accuracy. */
internal fun DeviceLocation.toCell(): DeviceLocation {
    val cell = snapToLocationCell(latitude = latitude, longitude = longitude)
    return DeviceLocation(latitude = cell.latitude, longitude = cell.longitude, accuracyMeters = null)
}

/** Receives only cell-snapped locations from [LocationStateHolder]. */
interface LocationUpdateRepository {
    suspend fun updateCurrentLocation(location: DeviceLocation): AppResult<CurrentLocationDto>
}

class ApiLocationUpdateRepository(
    private val apiClient: PynapliApiClient,
) : LocationUpdateRepository {
    override suspend fun updateCurrentLocation(location: DeviceLocation): AppResult<CurrentLocationDto> {
        // Snapping is idempotent, so snapping again here costs nothing and keeps the request
        // cell-only even if a future caller skips the state holder.
        val cell = location.toCell()
        return apiClient.updateCurrentLocation(
            UpdateCurrentLocationRequestDto(
                latitude = cell.latitude,
                longitude = cell.longitude,
                accuracyMeters = null,
                source = "gps",
            ),
        )
    }
}
