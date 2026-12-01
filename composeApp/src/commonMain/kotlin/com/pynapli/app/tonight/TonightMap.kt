package com.pynapli.app.tonight

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.DarkMode
import com.pynapli.app.design.icons.filled.Place
import com.pynapli.app.design.pynapliIconButtonSize
import com.pynapli.app.location.DESTINATION_MAP_ATTRIBUTION
import com.pynapli.app.location.LocalDestinationMapAccess
import com.pynapli.app.location.MapBubbleMarker
import com.pynapli.app.location.MapCamera
import com.pynapli.app.location.MapPoint
import com.pynapli.app.location.MapProjection
import com.pynapli.app.location.MapRecentreRequest
import com.pynapli.app.location.rememberDestinationMapStyle
import kotlin.math.roundToInt

/**
 * Tonight T1: Playing Tonight on the real map (PLAYING_TONIGHT_SPEC "Map"). One gold bubble per
 * ~2 km zone (or per city for "Just my city" sessions) with its count and up to three thumbnails;
 * tapping one narrows the feed to its sessions. Never individual pins.
 *
 * - The camera starts on [viewerCentre] (the travel point when travelling, else the cell the app last
 *   sent; the server never echoes it) or, failing that, the nearest bubble, and from then on only the
 *   member moves it: refetched bubbles swap in place without the map jumping under a finger.
 * - Falls back to [canvasFallback] (the abstract zone canvas) when the shell has no map, no tiles URL
 *   is configured, the style can't be read, or there is nothing to centre on yet.
 * - On the web the map is a DOM layer over the Compose canvas: it is sized to the strip between
 *   [topInset] and [bottomInset] and hidden while [hidden] (a sheet is open over it).
 */
@Composable
internal fun TonightMapArea(
    bubbles: List<TonightBubbleUi>,
    selectedKeys: Set<String>,
    viewerCentre: MapPoint?,
    topInset: Dp,
    bottomInset: Dp,
    hidden: Boolean,
    onBubblesTapped: (Set<String>) -> Unit,
    canvasFallback: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val access = LocalDestinationMapAccess.current
    val renderer = access?.bubbleRenderer
    val style = access?.let { rememberDestinationMapStyle(it) }
    val focus = viewerCentre ?: bubbles.firstOrNull()?.let { MapPoint(it.latitude, it.longitude) }
    // Read once, when there is first something to centre on: later refetches never move the camera.
    val initialCamera =
        remember(focus != null) {
            focus?.let { point ->
                val offsetDown = if (renderer?.floatsOverCompose == true) 0.0 else (topInset.value - bottomInset.value) / 2.0
                MapCamera(MapProjection.centreShowingAbove(point, TONIGHT_MAP_ZOOM, offsetDown), TONIGHT_MAP_ZOOM)
            }
        }
    if (renderer == null || style == null || initialCamera == null) {
        Box(modifier = modifier) { canvasFallback() }
        return
    }

    var camera by remember { mutableStateOf(initialCamera) }
    var recentre by remember { mutableStateOf<MapRecentreRequest?>(null) }
    val zoomStep = TonightMapClustering.quantisedZoom(camera.zoom)
    val clusters = remember(bubbles, zoomStep) { TonightMapClustering.clusters(bubbles, zoomStep) }
    val markers = remember(clusters, selectedKeys, viewerCentre) { TonightMapClustering.markers(clusters, selectedKeys, viewerCentre) }
    val onMarkerTap: (String) -> Unit = { tapped ->
        clusters.firstOrNull { it.key == tapped }?.let { onBubblesTapped(it.memberKeys) }
    }

    Box(modifier = modifier.testTag(PlayingTonightTags.MAP)) {
        val mapModifier =
            when {
                !renderer.floatsOverCompose -> Modifier.fillMaxSize()
                hidden -> Modifier.size(0.dp)
                else -> Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset)
            }
        renderer.BubbleMap(
            styleJson = style,
            initialCamera = initialCamera,
            bubbles = markers,
            recentre = recentre,
            onCameraMove = { camera = it },
            onBubbleTap = onMarkerTap,
            modifier = mapModifier,
        )
        if (!renderer.drawsBubbles) {
            BubbleOverlay(camera = camera, markers = markers, onTap = onMarkerTap, modifier = Modifier.fillMaxSize())
        }
        if (!renderer.floatsOverCompose) {
            // Compose can draw over native maps only: on the web MapLibre's own controls carry this.
            Box(modifier = Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset)) {
                Text(
                    text = "Approximate areas, never exact spots · $DESTINATION_MAP_ATTRIBUTION",
                    color = PynapliColors.TextTertiary,
                    style = MaterialTheme.typography.labelSmall,
                    modifier =
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp)
                            .clip(PynapliShape.CardShape)
                            .background(PynapliColors.Black.copy(alpha = 0.65f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                )
                viewerCentre?.let { viewer ->
                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(12.dp)
                                .size(pynapliIconButtonSize(40.dp))
                                .clip(CircleShape)
                                .background(PynapliColors.SurfaceRaised.copy(alpha = 0.9f))
                                .border(1.dp, PynapliColors.Border, CircleShape)
                                .handCursor()
                                .clickable {
                                    val offsetDown = (topInset.value - bottomInset.value) / 2.0
                                    recentre =
                                        MapRecentreRequest(
                                            point = MapProjection.centreShowingAbove(viewer, camera.zoom, offsetDown),
                                            nonce = (recentre?.nonce ?: 0) + 1,
                                        )
                                }.testTag(PlayingTonightTags.MAP_RECENTRE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Filled.Place, contentDescription = "Back to my area", tint = PynapliColors.TextPrimary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

/**
 * Bubble markers drawn in Compose over a native map (Android, iOS), each centred on its point from the
 * camera the renderer reports. Off-screen markers are skipped.
 */
@Composable
private fun BubbleOverlay(
    camera: MapCamera,
    markers: List<MapBubbleMarker>,
    onTap: (String) -> Unit,
    modifier: Modifier,
) {
    Layout(
        content = {
            markers.forEach { marker ->
                key(marker.key) { BubbleMarkerView(marker = marker, onTap = onTap) }
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val scale = density
        val placeables = measurables.map { it.measure(loose) }
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val (xDp, yDp) =
                    MapProjection.toScreen(camera, markers[index].point, width / scale.toDouble(), height / scale.toDouble())
                val x = (xDp * scale).roundToInt() - placeable.width / 2
                val y = (yDp * scale).roundToInt() - placeable.height / 2
                val visible = x + placeable.width > 0 && x < width && y + placeable.height > 0 && y < height
                if (visible) placeable.place(x, y)
            }
        }
    }
}

@Composable
private fun BubbleMarkerView(
    marker: MapBubbleMarker,
    onTap: (String) -> Unit,
) {
    if (marker.isViewer) {
        Box(
            modifier =
                Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(PynapliColors.TextPrimary)
                    .border(2.dp, PynapliColors.Black, CircleShape)
                    .semantics { contentDescription = "You" },
        )
        return
    }
    val fill = if (marker.selected) PynapliColors.Accent else PynapliColors.SurfaceRaised
    val text = if (marker.selected) PynapliColors.TextInverse else PynapliColors.TextPrimary
    Row(
        modifier =
            Modifier
                .clip(PynapliShape.PillShape)
                .background(fill)
                .border(1.5.dp, PynapliColors.Accent, PynapliShape.PillShape)
                .handCursor()
                .clickable { onTap(marker.key) }
                .semantics { contentDescription = "${marker.label}. Show these sessions." }
                .testTag(PlayingTonightTags.bubble(marker.key))
                .padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (marker.thumbnailUrls.isEmpty()) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.DarkMode, contentDescription = null, tint = if (marker.selected) text else PynapliColors.Accent, modifier = Modifier.size(16.dp))
            }
        } else {
            // Up to three overlapping avatars, the way a group chip shows its members.
            Box(modifier = Modifier.width((24 + (marker.thumbnailUrls.size - 1) * 14).dp)) {
                marker.thumbnailUrls.forEachIndexed { index, url ->
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier =
                            Modifier
                                .offset(x = (index * 14).dp)
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(PynapliColors.Surface)
                                .border(1.5.dp, fill, CircleShape),
                    )
                }
            }
        }
        Text(text = marker.label, color = text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

/** A neighbourhood-to-district view: a ~2 km zone bubble is a few dozen dp across from its neighbours. */
internal const val TONIGHT_MAP_ZOOM = 11.5
