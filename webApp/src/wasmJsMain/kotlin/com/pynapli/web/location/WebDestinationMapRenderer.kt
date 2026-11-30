package com.pynapli.web.location

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import com.pynapli.app.location.DestinationMapRenderer
import com.pynapli.app.location.MapCamera
import com.pynapli.app.location.MapPoint

/**
 * G3-F destination map on the web: MapLibre GL JS (vendored, first-party) in a DOM element kept over
 * this composable's placeholder by `/pynapli-map.js`, loaded only when the map is first shown. The
 * DOM layer draws the pin and circle itself ([drawsCenterPin]): nothing in Compose can paint over it.
 *
 * UNVERIFIED in a browser (no wasm build in this slice): overlay tracking while the sheet animates
 * and scrolls, and stacking under Compose dialogs (the sheet hides the map while the date picker is
 * open for that reason). Covered by the web QA checklist item for the destination map.
 */
class WebDestinationMapRenderer : DestinationMapRenderer {
    override val drawsCenterPin: Boolean = true

    @Composable
    override fun Map(
        styleJson: String,
        center: MapPoint,
        onCameraIdle: (MapCamera) -> Unit,
        modifier: Modifier,
    ) {
        val latestOnIdle by rememberUpdatedState(onCameraIdle)
        val latestCenter by rememberUpdatedState(center)
        val density = LocalDensity.current.density
        var mapId by remember { mutableStateOf("") }
        // The placeholder's last bounds in CSS pixels, replayed once the map exists.
        val placement = remember { PlacementHolder() }

        DisposableEffect(styleJson) {
            var id = ""
            var disposed = false
            loadMapHelper(
                onReady = {
                    if (!disposed) {
                        id =
                            mapOpen(
                                styleJson = styleJson,
                                latitude = latestCenter.latitude,
                                longitude = latestCenter.longitude,
                                onIdle = { latitude, longitude, zoom -> latestOnIdle(MapCamera(MapPoint(latitude, longitude), zoom)) },
                                onFailed = { },
                            )
                        mapId = id
                    }
                },
                onFailed = { },
            )
            onDispose {
                disposed = true
                if (id.isNotEmpty()) mapClose(id)
                mapId = ""
            }
        }

        LaunchedEffect(mapId) {
            val bounds = placement.bounds
            if (mapId.isNotEmpty() && bounds != null) mapPlace(mapId, bounds[0], bounds[1], bounds[2], bounds[3])
        }

        // A new search pick, or the snap after a drag.
        LaunchedEffect(mapId, center) {
            if (mapId.isNotEmpty()) mapRecentre(mapId, center.latitude, center.longitude)
        }

        Box(
            modifier =
                modifier.onGloballyPositioned { coordinates ->
                    // Compose lays out in device pixels on the web; the DOM wants CSS pixels.
                    val rect = coordinates.boundsInWindow()
                    val bounds =
                        doubleArrayOf(
                            (rect.left / density).toDouble(),
                            (rect.top / density).toDouble(),
                            (rect.width / density).toDouble(),
                            (rect.height / density).toDouble(),
                        )
                    placement.bounds = bounds
                    val id = mapId
                    if (id.isNotEmpty()) mapPlace(id, bounds[0], bounds[1], bounds[2], bounds[3])
                },
        )
    }

    private class PlacementHolder {
        var bounds: DoubleArray? = null
    }
}

// Kotlin/Wasm JS interop requires js() to be the whole body of a top-level function.

/** Injects `/pynapli-map.js` once (first-party, same origin). Absolute path: deep links nest. */
private fun loadMapHelper(
    onReady: () -> Unit,
    onFailed: () -> Unit,
): Unit =
    js(
        """{
        if (window.__pynapliMap) { onReady(); return; }
        var script = document.createElement('script');
        script.src = '/pynapli-map.js';
        script.async = true;
        script.onload = function () { if (window.__pynapliMap) { onReady(); } else { onFailed(); } };
        script.onerror = function () { script.remove(); onFailed(); };
        document.head.appendChild(script);
    }""",
    )

private fun mapOpen(
    styleJson: String,
    latitude: Double,
    longitude: Double,
    onIdle: (Double, Double, Double) -> Unit,
    onFailed: () -> Unit,
): String = js("window.__pynapliMap.open(styleJson, latitude, longitude, onIdle, onFailed)")

private fun mapPlace(
    id: String,
    left: Double,
    top: Double,
    width: Double,
    height: Double,
): Unit = js("window.__pynapliMap.place(id, left, top, width, height)")

private fun mapRecentre(
    id: String,
    latitude: Double,
    longitude: Double,
): Unit = js("window.__pynapliMap.recentre(id, latitude, longitude)")

private fun mapClose(id: String): Unit = js("{ if (window.__pynapliMap) { window.__pynapliMap.close(id); } }")

/** The basemap archive set at deploy time in index.html (`window.__PYNAPLI_MAP_TILES_URL__`), or null. */
internal fun webMapTilesUrl(): String? = js("(typeof window.__PYNAPLI_MAP_TILES_URL__ === 'string') ? window.__PYNAPLI_MAP_TILES_URL__ : null")
