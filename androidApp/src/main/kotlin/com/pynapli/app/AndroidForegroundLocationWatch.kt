package com.pynapli.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.pynapli.app.location.DeviceLocation

/**
 * The Android OS half of the foreground location watch (G3-E, GRID_IMPLEMENTATION_SPEC "Location
 * Strategy"). Started by `MainActivity` only while the activity is started, the account is eligible
 * and the permission is already granted (it never asks); stopped in `MainActivity.onStop`, which
 * `scripts/android-location-policy-check.ps1` enforces. While-in-use only: no background location
 * permission, no foreground service.
 *
 * Balanced power: the network provider when it is on (GPS only when it is the one left), an update
 * at most every 30 s and only after 200 m of movement. The rules about what is sent (cell only,
 * changed cells only, 45 s throttle) live in the common `ForegroundLocationFollower`; this only
 * forwards fixes. Coordinates are never logged.
 *
 * `LocationListenerCompat`, not a plain `LocationListener`: below API 30 the framework calls
 * `onStatusChanged` and the provider callbacks, which a plain lambda does not implement on
 * minSdk 23 devices.
 */
internal class AndroidForegroundLocationWatch(
    private val context: Context,
    private val onFix: (DeviceLocation) -> Unit,
    // The provider was switched off (e.g. Location off in quick settings) while the app is in front:
    // the follower must forget its last fix, or the Tonight check-in heartbeat would keep asserting an
    // old place (T4c review). The watch restarts on the next onStart or eligibility flip.
    private val onLost: () -> Unit = {},
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var listener: LocationListenerCompat? = null

    /** Starts the watch unless it runs already or no provider is on. The caller checked the permission. */
    @SuppressLint("MissingPermission")
    fun start() {
        if (listener != null) return
        val provider = preferredProvider() ?: return
        val next =
            object : LocationListenerCompat {
                override fun onLocationChanged(location: Location) {
                    onFix(
                        DeviceLocation(
                            latitude = location.latitude,
                            longitude = location.longitude,
                            accuracyMeters = if (location.hasAccuracy()) location.accuracy.toInt() else null,
                        ),
                    )
                }

                override fun onProviderDisabled(disabled: String) {
                    if (disabled != provider) return
                    stop()
                    onLost()
                }
            }
        val request =
            LocationRequestCompat
                .Builder(WATCH_INTERVAL_MILLIS)
                .setQuality(LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY)
                .setMinUpdateIntervalMillis(WATCH_INTERVAL_MILLIS)
                .setMinUpdateDistanceMeters(WATCH_MIN_DISTANCE_METERS)
                .build()
        try {
            LocationManagerCompat.requestLocationUpdates(
                locationManager,
                provider,
                request,
                ContextCompat.getMainExecutor(context),
                next,
            )
            listener = next
        } catch (_: SecurityException) {
            // Revoked between the check and the call: no watch, and nothing to show.
        } catch (_: IllegalArgumentException) {
            // The provider went away between the check and the call.
        }
    }

    /** Stops the watch; safe to call when it is not running. */
    fun stop() {
        val running = listener ?: return
        listener = null
        try {
            LocationManagerCompat.removeUpdates(locationManager, running)
        } catch (_: SecurityException) {
            // Permission revoked while watching: Android already stopped delivering fixes.
        }
    }

    private fun preferredProvider(): String? =
        listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { provider -> runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false) }

    private companion object {
        const val WATCH_INTERVAL_MILLIS = 30_000L
        const val WATCH_MIN_DISTANCE_METERS = 200f
    }
}
