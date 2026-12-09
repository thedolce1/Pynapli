package com.pynapli.web

import com.pynapli.app.grid.GridStateHolder
import com.pynapli.app.location.DeviceLocation
import com.pynapli.app.location.ForegroundLocationFollower
import com.pynapli.app.location.LocationStateHolder
import com.pynapli.app.location.refreshInBackground
import com.pynapli.app.location.submitAndRefresh
import com.pynapli.web.platform.geolocationAvailable
import com.pynapli.web.platform.requestBrowserGeolocation
import com.pynapli.web.platform.startBrowserGeolocationWatch
import com.pynapli.web.platform.stopBrowserGeolocationWatch
import com.pynapli.web.platform.whenGeolocationAlreadyGranted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Browser Geolocation adapter (WEB_PWA_GAMEPLAN.md W2.3): the web twin of
 * `MainActivity.requestCurrentLocation` — one-shot fix on explicit user action,
 * same `LocationStateHolder` state machine (denied/unavailable copy included),
 * same movement-thresholded grid refresh. The browser shows its own permission
 * prompt; nothing here stores raw coordinates client-side, and the state holder sends only the
 * fix's 0.01-degree cell (no accuracy) to the server.
 */
class WebLocationAdapter(
    private val locationStateHolder: LocationStateHolder,
    private val gridStateHolder: GridStateHolder,
    private val scope: CoroutineScope,
    /**
     * `PynapliAppGraph.silentLocationRefreshAllowed`, given whether the site already holds the
     * permission. Null disables the silent refresh.
     */
    private val silentRefreshAllowed: ((permissionGranted: Boolean) -> Boolean)?,
    /**
     * The foreground watch's common half (G3-E): every watched fix goes through it (eligibility,
     * cell-only, changed cells only, 45 s throttle, Grid follow). Null disables the watch.
     */
    private val follower: ForegroundLocationFollower? = null,
) {
    /** The shell wants the watch (tab visible and the account eligible); see [setWatchWanted]. */
    private var watchWanted = false

    /** A `watchPosition` is running (its id is kept on the JS side). */
    private var watching = false

    fun requestCurrentLocation() {
        if (!geolocationAvailable()) {
            // LOC-1: no Geolocation API at all; asking again cannot help, so say what can.
            locationStateHolder.markUnavailable(message = WEB_GEOLOCATION_UNSUPPORTED_MESSAGE)
            return
        }
        // LOC-1: tied to the account signed in now (the shared guard): a fix that lands after a sign-out
        // here or in another tab, or for another account, is dropped. Null (signed out): no fix.
        val ticket = locationStateHolder.beginFix() ?: return
        requestBrowserGeolocation(
            onSuccess = { latitude, longitude, accuracyMeters ->
                scope.launch {
                    locationStateHolder.submitAndRefresh(
                        DeviceLocation(
                            latitude = latitude,
                            longitude = longitude,
                            accuracyMeters = accuracyMeters.toInt(),
                        ),
                        gridStateHolder,
                        ticket,
                    )
                }
                // The member just granted (or re-granted) the permission: follow them from now on.
                if (watchWanted && !watching) startWatchIfGranted()
            },
            // A browser remembers a refusal for the site and will not prompt again from a click, so
            // the screen explains where its switch is (LocationSettingsAccess.blockedHint).
            onPermissionDenied = { locationStateHolder.markPermissionDenied(permanently = true, ticket = ticket) },
            // Position unavailable or timed out: most often the device's own location setting keeps
            // the browser out (macOS Location Services, Windows location), so name it.
            onUnavailable = { locationStateHolder.markUnavailable(ticket, WEB_LOCATION_UNAVAILABLE_MESSAGE) },
        )
    }

    /**
     * LOC-1: the silent heal (the Grid answered `LOCATION_REQUIRED` outside the sign-up stepper) and the
     * retry on return (the last ask ended without a location and the tab is visible again). Runs the
     * same fix as the Share button, but only once the Permissions API reports `granted` and [allowed]
     * still holds, so it never prompts. The browser's refusal hint stays for everyone else. The fix
     * carries the shared account guard ([LocationStateHolder.beginFix]), so one that lands after a
     * sign-out (here or in another tab) is dropped.
     */
    fun askIfAlreadyGranted(allowed: () -> Boolean) {
        if (!geolocationAvailable()) return
        whenGeolocationAlreadyGranted {
            if (allowed()) requestCurrentLocation()
        }
    }

    /**
     * Foreground location watch (G3-E). [wanted] is "the tab is visible and the account is eligible"
     * (signed in, no sign-up stepper, the server already holding this account's location). The watch
     * itself starts only once the Permissions API reports `granted`, so it never prompts; a hidden
     * tab, a sign-out or a revoked permission clears it. Fixes are never logged.
     */
    fun setWatchWanted(wanted: Boolean) {
        watchWanted = wanted
        if (wanted) startWatchIfGranted() else stopWatch()
    }

    private fun startWatchIfGranted() {
        val follower = follower ?: return
        if (!geolocationAvailable() || watching) return
        whenGeolocationAlreadyGranted {
            // The permission query is asynchronous: the tab may have been hidden meanwhile.
            if (!watchWanted || watching) return@whenGeolocationAlreadyGranted
            watching = true
            startBrowserGeolocationWatch(
                onFix = { latitude, longitude, accuracyMeters ->
                    if (watching) {
                        follower.onFix(
                            DeviceLocation(
                                latitude = latitude,
                                longitude = longitude,
                                accuracyMeters = accuracyMeters.toInt(),
                            ),
                        )
                    }
                },
                // Revoked in the site settings: stop quietly; the Grid's own denial copy covers the rest.
                onPermissionDenied = { stopWatch() },
            )
        }
    }

    private fun stopWatch() {
        if (watching) stopBrowserGeolocationWatch()
        watching = false
        follower?.stop()
    }

    /**
     * Tab visible again (or the page just loaded signed in): only when the site already holds the
     * permission and [silentRefreshAllowed] says so (signed in, no sign-up stepper, and the last live
     * Grid answer showed the server already holds this account's location). Then a fresh fix is sent
     * silently, only if its cell changed. Never prompts, never shows progress or errors; a refused or
     * failed fix is simply dropped.
     */
    fun refreshIfAlreadyGranted() {
        if (!geolocationAvailable()) return
        val allowed = silentRefreshAllowed ?: return
        whenGeolocationAlreadyGranted {
            if (!allowed(true)) return@whenGeolocationAlreadyGranted
            requestBrowserGeolocation(
                onSuccess = { latitude, longitude, accuracyMeters ->
                    // Checked again: the fix can take seconds, and a sign-up or sign-out may have happened.
                    if (allowed(true)) {
                        scope.launch {
                            locationStateHolder.refreshInBackground(
                                DeviceLocation(
                                    latitude = latitude,
                                    longitude = longitude,
                                    accuracyMeters = accuracyMeters.toInt(),
                                ),
                                gridStateHolder,
                            )
                        }
                    }
                },
                onPermissionDenied = {},
                onUnavailable = {},
            )
        }
    }
}

/** LOC-1: a browser with no Geolocation API. Required location, so the way on is another browser or the app. */
internal const val WEB_GEOLOCATION_UNSUPPORTED_MESSAGE = "Your browser can't share your location. Try another browser or the app."

/** LOC-1: the browser could not get a position (unavailable or timed out). */
internal const val WEB_LOCATION_UNAVAILABLE_MESSAGE =
    "We couldn't get your location. Check that your device's location setting lets this browser use it, then try again."
