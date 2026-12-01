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
import com.pynapli.app.location.BubbleMapRenderer
import com.pynapli.app.location.DestinationMapRenderer
import com.pynapli.app.location.MapBubbleMarker
import com.pynapli.app.location.MapCamera
import com.pynapli.app.location.MapPoint
import com.pynapli.app.location.MapRecentreRequest

/**
 * G3-F destination map on the web: MapLibre GL JS (vendored, first-party) in a DOM element kept over
 * this composable's placeholder by `/pynapli-map.js`, loaded only when the map is first shown. The
 * DOM layer draws the pin and circle itself ([drawsCenterPin]): nothing in Compose can paint over it.
 *
 * UNVERIFIED in a browser (no wasm build in this slice): overlay tracking while the sheet animates
 * and scrolls, and stacking under Compose dialogs (the sheet hides the map while the date picker is
 * open for that reason). Covered by the web QA checklist item for the destination map.
 */
class WebDestinationMapRenderer :
    DestinationMapRenderer,
    BubbleMapRenderer {
    override val drawsCenterPin: Boolean = true

    // Tonight T1: the DOM layer draws the bubble markers itself and floats over the canvas.
    override val drawsBubbles: Boolean = true
    override val floatsOverCompose: Boolean = true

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

    /**
     * Tonight T1 browse map: the same DOM map without the centre pin, with bubble markers drawn by
     * `/pynapli-map.js` (gold pills with up to three thumbnails and the count). Marker taps come back
     * through [onBubbleTap]; the camera moves only when the member moves it or [recentre] changes.
     */
    @Composable
    override fun BubbleMap(
        styleJson: String,
        initialCamera: MapCamera,
        bubbles: List<MapBubbleMarker>,
        recentre: MapRecentreRequest?,
        onCameraMove: (MapCamera) -> Unit,
        onBubbleTap: (String) -> Unit,
        modifier: Modifier,
    ) {
        val latestOnMove by rememberUpdatedState(onCameraMove)
        val latestOnTap by rememberUpdatedState(onBubbleTap)
        val density = LocalDensity.current.density
        var mapId by remember { mutableStateOf("") }
        val placement = remember { PlacementHolder() }

        DisposableEffect(styleJson) {
            var id = ""
            var disposed = false
            loadMapHelper(
                onReady = {
                    if (!disposed) {
                        id =
                            mapOpenBubbles(
                                styleJson = styleJson,
                                latitude = initialCamera.center.latitude,
                                longitude = initialCamera.center.longitude,
                                zoom = initialCamera.zoom,
                                onMove = { latitude, longitude, zoom -> latestOnMove(MapCamera(MapPoint(latitude, longitude), zoom)) },
                                onTap = { key -> latestOnTap(key) },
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

        // Live bubbles swap in place; the camera stays where the member left it.
        LaunchedEffect(mapId, bubbles) {
            if (mapId.isNotEmpty()) mapSetBubbles(mapId, bubblesJson(bubbles))
        }

        LaunchedEffect(mapId, recentre) {
            val request = recentre
            if (mapId.isNotEmpty() && request != null) mapRecentre(mapId, request.point.latitude, request.point.longitude)
        }

        Box(
            modifier =
                modifier.onGloballyPositioned { coordinates ->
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

/**
 * The markers as JSON for `/pynapli-map.js`. Hand-built (keys, labels and media URLs only), every
 * string escaped, so no serialization plugin is needed in this module.
 */
internal fun bubblesJson(bubbles: List<MapBubbleMarker>): String =
    bubbles.joinToString(prefix = "[", postfix = "]", separator = ",") { marker ->
        buildString {
            append("{\"key\":").append(jsonString(marker.key))
            append(",\"lat\":").append(marker.point.latitude)
            append(",\"lon\":").append(marker.point.longitude)
            append(",\"count\":").append(marker.count)
            append(",\"label\":").append(jsonString(marker.label))
            append(",\"selected\":").append(marker.selected)
            append(",\"viewer\":").append(marker.isViewer)
            append(",\"thumbs\":")
            append(marker.thumbnailUrls.joinToString(prefix = "[", postfix = "]", separator = ",") { jsonString(it) })
            append("}")
        }
    }

private fun jsonString(value: String): String =
    buildString {
        append('"')
        value.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' || c == '\u2028' || c == '\u2029' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> append(c)
            }
        }
        append('"')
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

private fun mapOpenBubbles(
    styleJson: String,
    latitude: Double,
    longitude: Double,
    zoom: Double,
    onMove: (Double, Double, Double) -> Unit,
    onTap: (String) -> Unit,
    onFailed: () -> Unit,
): String = js("window.__pynapliMap.openBubbles(styleJson, latitude, longitude, zoom, onMove, onTap, onFailed)")

private fun mapSetBubbles(
    id: String,
    json: String,
): Unit = js("window.__pynapliMap.setBubbles(id, json)")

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
