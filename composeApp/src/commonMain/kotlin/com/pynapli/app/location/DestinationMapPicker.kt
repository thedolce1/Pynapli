package com.pynapli.app.location

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Place
import com.pynapli.app.resources.Res
import com.pynapli.shared.core.result.runCatchingCancellable
import org.jetbrains.compose.resources.ExperimentalResourceApi
import kotlin.math.abs

/**
 * G3-F: the live map inside the destination sheet. Centred on the picked search result; the member
 * drags the map or taps a spot to move the pin, and each time the camera rests the pin settles on the
 * centre of its ~1 km cell (the precision the server keeps), shown with a soft circle and the line
 * "People see you within about a kilometre". [onPinMoved] reports every settled pin.
 *
 * Draws nothing when the shell supplied no map ([LocalDestinationMapAccess] null) or the style can't
 * be read: the sheet then works from the search results alone, which is also the screen-reader path
 * (picking a result already places the pin there).
 */
@Composable
internal fun DestinationMapPicker(
    pin: MapPoint,
    onPinMoved: (MapPoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    val access = LocalDestinationMapAccess.current ?: return
    val style = rememberDestinationMapStyle(access) ?: return
    // Where the camera should be: the pin, re-requested after each snap so the map settles on it.
    var requested by remember(pin.latitude, pin.longitude) { mutableStateOf(pin) }
    var camera by remember { mutableStateOf<MapCamera?>(null) }
    Column(modifier = modifier.testTag(DestinationMapTags.MAP)) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(240.dp)
                    .clip(PynapliShape.CardShape)
                    .semantics { contentDescription = "Map. Drag the map or tap a spot to move the pin." },
        ) {
            access.renderer.Map(
                styleJson = style,
                center = requested,
                onCameraIdle = { rest ->
                    camera = rest
                    val settled = rest.center.snapped()
                    if (!settled.sameAs(requested)) requested = settled
                    if (!settled.sameAs(pin)) onPinMoved(settled)
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (!access.renderer.drawsCenterPin) {
                PinOverlay(camera = camera, modifier = Modifier.matchParentSize())
            }
        }
        Text(
            text = DESTINATION_PIN_PRECISION_COPY,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
        // ODbL: the basemap credit stays visible wherever the map is shown.
        Text(
            text = DESTINATION_MAP_ATTRIBUTION,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(DestinationMapTags.ATTRIBUTION),
        )
    }
}

/** The centre pin and its ~1 km circle, drawn over a native map that leaves them to Compose. */
@Composable
private fun PinOverlay(
    camera: MapCamera?,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val radiusDp = camera?.let { (DESTINATION_PIN_RADIUS_METERS / it.metersPerPixel()).toFloat() }
        if (radiusDp != null && radiusDp in 6f..400f) {
            val fill = PynapliColors.Accent.copy(alpha = 0.14f)
            val ring = PynapliColors.Accent.copy(alpha = 0.55f)
            // A canvas the size of the map with an explicit radius: the circle may be larger than
            // the map box at close zoom, and a sized canvas would be clamped to the box.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val radius = radiusDp.dp.toPx()
                drawCircle(color = fill, radius = radius)
                drawCircle(color = ring, radius = radius, style = Stroke(width = 1.5.dp.toPx()))
            }
        }
        // The pin's tip sits on the centre.
        Icon(
            imageVector = Icons.Filled.Place,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(32.dp).offset(y = (-16).dp),
        )
    }
}

/** The style template from resources with this deployment's tiles, or null while loading or unreadable. */
@OptIn(ExperimentalResourceApi::class)
@Composable
internal fun rememberDestinationMapStyle(access: DestinationMapAccess): String? {
    val style by produceState<String?>(initialValue = null, access) {
        value = runCatchingCancellable { access.resolveStyle(Res.readBytes(STYLE_PATH).decodeToString()) }.getOrNull()
    }
    return style
}

/** Same point to well under a cell (avoids a recentre loop from float noise). */
private fun MapPoint.sameAs(other: MapPoint): Boolean = abs(latitude - other.latitude) < 1e-7 && abs(longitude - other.longitude) < 1e-7

private const val STYLE_PATH = "files/map/pynapli-dark-style.json"

internal object DestinationMapTags {
    const val MAP = "destination-map"
    const val ATTRIBUTION = "destination-map-attribution"
}
