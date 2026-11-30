package com.pynapli.app.location

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

/**
 * G3-F destination map on Android: MapLibre Native (org.maplibre.gl:android-sdk-opengl) reading the
 * Protomaps archive through its built-in `pmtiles://` support (MapLibre Android 11.7.0+,
 * maplibre.org/maplibre-native/android/examples/data/PMTiles). No API key, no Google services.
 *
 * - Rotation and tilt are off: the pin picks a point, nothing more.
 * - A tap recentres on the tapped spot; [onCameraIdle] reports where the camera rests.
 * - No location component is ever activated, so the map never asks for or shows the device's position.
 * - MapLibre's own attribution control stays on (the OSM/Protomaps credit is also under the map).
 *
 * UNVERIFIED on a device (no Gradle run in this slice): touch handling inside the sheet's scroll,
 * and lifecycle with the sheet dismissed mid-load. See docs/SWIPE_IMPLEMENTATION_SPEC.md "Browse a city".
 */
class AndroidDestinationMapRenderer : DestinationMapRenderer {
    @Composable
    override fun Map(
        styleJson: String,
        center: MapPoint,
        onCameraIdle: (MapCamera) -> Unit,
        modifier: Modifier,
    ) {
        val context = LocalContext.current
        val latestOnIdle by rememberUpdatedState(onCameraIdle)
        val latestCenter by rememberUpdatedState(center)
        val holder = remember { MapHolder() }
        val mapView = remember(context) { createMapView(context) }

        DisposableEffect(mapView) {
            val lifecycle = (context as? LifecycleOwner)?.lifecycle
            val observer =
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> mapView.onStart()
                        Lifecycle.Event.ON_RESUME -> mapView.onResume()
                        Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                        Lifecycle.Event.ON_STOP -> mapView.onStop()
                        else -> Unit
                    }
                }
            // Replays START/RESUME up to the activity's current state.
            lifecycle?.addObserver(observer)
            if (lifecycle == null) {
                mapView.onStart()
                mapView.onResume()
            }
            onDispose {
                lifecycle?.removeObserver(observer)
                val state = lifecycle?.currentState
                if (state == null || state.isAtLeast(Lifecycle.State.RESUMED)) mapView.onPause()
                if (state == null || state.isAtLeast(Lifecycle.State.STARTED)) mapView.onStop()
                holder.map = null
                mapView.onDestroy()
            }
        }

        DisposableEffect(mapView, styleJson) {
            mapView.getMapAsync { map ->
                holder.map = map
                map.uiSettings.isRotateGesturesEnabled = false
                map.uiSettings.isTiltGesturesEnabled = false
                map.cameraPosition =
                    CameraPosition
                        .Builder()
                        .target(LatLng(latestCenter.latitude, latestCenter.longitude))
                        .zoom(INITIAL_ZOOM)
                        .build()
                map.setStyle(Style.Builder().fromJson(styleJson))
                map.addOnCameraIdleListener {
                    val target = map.cameraPosition.target ?: return@addOnCameraIdleListener
                    latestOnIdle(MapCamera(MapPoint(target.latitude, target.longitude), map.cameraPosition.zoom))
                }
                map.addOnMapClickListener { point ->
                    map.animateCamera(CameraUpdateFactory.newLatLng(point))
                    true
                }
            }
            onDispose { }
        }

        // A new search pick, or the snap after a drag: move the camera there.
        LaunchedEffect(center) {
            holder.map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(center.latitude, center.longitude)))
        }

        AndroidView(factory = { mapView }, modifier = modifier)
    }

    private fun createMapView(context: Context): MapView {
        // Must run before the first MapView; no API key (MapLibre needs none).
        MapLibre.getInstance(context.applicationContext)
        return MapView(context).also { it.onCreate(null) }
    }

    private class MapHolder {
        var map: MapLibreMap? = null
    }

    private companion object {
        // A few km across the 240dp map: the ~1 km circle (~70dp here) and its neighbourhood in view.
        const val INITIAL_ZOOM = 12.0
    }
}
