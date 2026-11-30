package com.pynapli.app.location

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import com.pynapli.shared.location.snapToLocationCell
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/** A point on the destination map (WGS84 degrees). */
@Immutable
data class MapPoint(
    val latitude: Double,
    val longitude: Double,
) {
    /** The centre of the ~1 km location cell holding this point: where a pin always comes to rest. */
    fun snapped(): MapPoint = snapToLocationCell(latitude, longitude).let { MapPoint(it.latitude, it.longitude) }
}

/** Where the map's camera rests: its centre (the pin) and MapLibre zoom level. */
@Immutable
data class MapCamera(
    val center: MapPoint,
    val zoom: Double,
) {
    /** Metres per logical pixel at the centre (MapLibre's 512-unit tile at zoom 0). */
    fun metersPerPixel(): Double = EARTH_CIRCUMFERENCE_METERS * cos(center.latitude * PI / 180.0) / (TILE_SIZE * 2.0.pow(zoom))

    private companion object {
        const val EARTH_CIRCUMFERENCE_METERS = 40_075_016.686
        const val TILE_SIZE = 512.0
    }
}

/**
 * G3-F "Pick a destination on a live map": the live map a shell can supply. Implemented per platform
 * (MapLibre Native on Android in `:androidApp`, MapLibre Native on iOS through the Swift shell,
 * MapLibre GL JS on the web in `:webApp`), so no map SDK reaches `:shared` or this module's common code.
 *
 * Interaction is the "pin stays in the middle" pattern: the member drags the map (or taps a spot,
 * which recentres there) and the pin is wherever the centre comes to rest. The common
 * [DestinationMapPicker] snaps that rest point to its cell and recentres on it, so the pin visibly
 * settles on the ~1 km cell the server will use anyway.
 *
 * Privacy: implementations never show or request the device's own location (no my-location layer),
 * load only the basemap from the configured tile host, and never log camera positions.
 */
interface DestinationMapRenderer {
    /**
     * True when the implementation draws the centre pin and the ~1 km circle itself (the web map
     * floats above the Compose canvas, so Compose can't draw over it). Otherwise
     * [DestinationMapPicker] draws them over the map.
     */
    val drawsCenterPin: Boolean get() = false

    /**
     * Draws the map with [styleJson] (MapLibre style, sources already resolved), centred on [center].
     * A new [center] (a new search pick, or the snap after a drag) moves the camera there. Calls
     * [onCameraIdle] each time the camera comes to rest after the member moved it.
     */
    @Composable
    fun Map(
        styleJson: String,
        center: MapPoint,
        onCameraIdle: (MapCamera) -> Unit,
        modifier: Modifier,
    )
}

/**
 * Tonight T1: one marker on a browse map. A Playing Tonight bubble (a ~2 km zone centre or a city
 * point, never finer) with its session [count] and up to three [thumbnailUrls], or, with [isViewer],
 * the viewer's own reference dot (not tappable).
 */
@Immutable
data class MapBubbleMarker(
    val key: String,
    val point: MapPoint,
    val count: Int,
    val label: String,
    val thumbnailUrls: List<String> = emptyList(),
    val selected: Boolean = false,
    val isViewer: Boolean = false,
)

/** Asks a browse map to move its camera to [point]. A new [nonce] repeats the request for the same point. */
@Immutable
data class MapRecentreRequest(
    val point: MapPoint,
    val nonce: Int,
)

/**
 * Tonight T1: a browse map with bubble markers, implemented by the same platform renderers as the
 * destination picker. Unlike [DestinationMapRenderer.Map] it never moves the camera by itself: the
 * camera starts at the initial camera, then only the member moves it (or an explicit [MapRecentreRequest]),
 * so markers can update live without the map jumping under a finger. A tap on the empty map does nothing.
 *
 * Privacy: the same rules as the picker (no device-location layer, no logging of camera positions).
 */
interface BubbleMapRenderer {
    /** False where the shell has no browse map (an older iOS shell): the caller keeps its fallback. */
    val supportsBubbleMap: Boolean get() = true

    /**
     * True when the renderer draws [MapBubbleMarker]s itself (the web map is a DOM layer that Compose
     * can't paint over). Otherwise the caller draws them over the map from the reported camera.
     */
    val drawsBubbles: Boolean get() = false

    /**
     * True when the map floats above the Compose canvas (web): the caller must size it to the part of
     * the screen nothing covers, and hide it (zero size) while a sheet is open over it.
     */
    val floatsOverCompose: Boolean get() = false

    /**
     * Draws the map with [styleJson] at [initialCamera] (read once). [onCameraMove] reports the camera
     * while it moves and when it rests; [onBubbleTap] the key of a tapped marker (only when
     * [drawsBubbles]); [recentre] moves the camera when it changes.
     */
    @Composable
    fun BubbleMap(
        styleJson: String,
        initialCamera: MapCamera,
        bubbles: List<MapBubbleMarker>,
        recentre: MapRecentreRequest?,
        onCameraMove: (MapCamera) -> Unit,
        onBubbleTap: (String) -> Unit,
        modifier: Modifier,
    )
}

/**
 * What a shell provides: the renderer and the basemap archive it reads. [tilesUrl] is the fully
 * specified Protomaps archive, `pmtiles://https://<host>/<name>.pmtiles` (PYNAPLI_MAP_TILES_URL).
 * Fonts for labels are read from `fonts/` beside the archive on the same host.
 */
@Immutable
data class DestinationMapAccess(
    val renderer: DestinationMapRenderer,
    val tilesUrl: String,
) {
    /** Where the style's label glyphs are read from: `https://<host>/<dir>/fonts/{fontstack}/{range}.pbf`. */
    val glyphsUrl: String
        get() {
            val http = tilesUrl.removePrefix(PMTILES_SCHEME)
            return http.substringBeforeLast('/') + "/fonts/{fontstack}/{range}.pbf"
        }

    /** Tonight T1: the browse-map side of [renderer], or null where the shell has none. */
    val bubbleRenderer: BubbleMapRenderer?
        get() = (renderer as? BubbleMapRenderer)?.takeIf { it.supportsBubbleMap }

    /** The style template with this deployment's archive and glyphs in place. */
    fun resolveStyle(template: String): String =
        template
            .replace(TILES_PLACEHOLDER, tilesUrl)
            .replace(GLYPHS_PLACEHOLDER, glyphsUrl)

    companion object {
        const val PMTILES_SCHEME = "pmtiles://"
        const val TILES_PLACEHOLDER = "{{PYNAPLI_MAP_TILES_URL}}"
        const val GLYPHS_PLACEHOLDER = "{{PYNAPLI_MAP_GLYPHS_URL}}"

        /**
         * A shell's map access from its PYNAPLI_MAP_TILES_URL, or null (no map: the picker is
         * search-only) when unset or not a `pmtiles://https://` archive.
         */
        fun fromTilesUrl(
            renderer: DestinationMapRenderer?,
            tilesUrl: String?,
        ): DestinationMapAccess? {
            val url = tilesUrl?.trim()?.takeIf { it.startsWith("${PMTILES_SCHEME}https://") && it.length > 20 } ?: return null
            return renderer?.let { DestinationMapAccess(it, url) }
        }
    }
}

/** Provided once by each shell that has a map around `PynapliApp`; null (the default) is search-only. */
val LocalDestinationMapAccess = staticCompositionLocalOf<DestinationMapAccess?> { null }

/** Wraps a shell's `PynapliApp` so the destination picker can show a live map. */
@Composable
fun ProvideDestinationMapAccess(
    access: DestinationMapAccess?,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalDestinationMapAccess provides access, content = content)
}

/** The copy under the map: what the circle means. */
const val DESTINATION_PIN_PRECISION_COPY = "People see you within about a kilometre"

/** Basemap credits the map must keep visible (ODbL for OpenStreetMap data; Protomaps basemap). */
const val DESTINATION_MAP_ATTRIBUTION = "© OpenStreetMap contributors · Protomaps"

/** The ~1 km circle drawn around the pin, in metres (about one location cell). */
const val DESTINATION_PIN_RADIUS_METERS = 1_000.0
