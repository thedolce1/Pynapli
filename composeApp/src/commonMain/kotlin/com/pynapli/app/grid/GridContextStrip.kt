package com.pynapli.app.grid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pynapli.app.design.PynapliColors
import com.pynapli.shared.distance.formatDistanceForUnit

/**
 * Density / context strip under the quick-filter row (handoff `Grid.jsx`): a bold nearby count on the
 * left and the distance range of the loaded cards on the right. Quiet, restrained meta (tertiary
 * text) that gives the dense grid a scannable header without competing with the photos.
 */
@Composable
internal fun GridContextStrip(
    cards: List<GridProfileCardUi>,
    distanceUnit: String,
    modifier: Modifier = Modifier,
    // The server widened a sparse first page: say so, neutrally, instead of a silent farther grid.
    widened: Boolean = false,
    // G3-G: the ladder step it searched, so the note can say how far ("up to 250 km away").
    widenedRadiusMeters: Int? = null,
    // G3-G: the viewer's contact reach, when this Grid shows people beyond it (Free and Social).
    contactReachMeters: Int? = null,
) {
    val rangeLabel = remember(cards, distanceUnit) { gridDistanceRangeLabel(cards, distanceUnit) }
    Column(modifier = modifier.fillMaxWidth()) {
        GridContextCounts(cards = cards, rangeLabel = rangeLabel)
        if (widened) {
            Text(
                text = gridWidenedNote(widenedRadiusMeters, distanceUnit),
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 6.dp).testTag(GRID_WIDENED_TAG),
            )
        }
        gridContactReachNote(contactReachMeters, distanceUnit)?.let { note ->
            Text(
                text = note,
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 6.dp).testTag(GRID_CONTACT_REACH_TAG),
            )
        }
    }
}

internal const val GRID_WIDENED_NOTE: String = "Showing people farther away"

/**
 * G3-G: "Showing people up to 250 km away" (in the member's unit), naming the step the server's sparse
 * ladder searched. An older server sends no radius: the plain note.
 */
internal fun gridWidenedNote(
    widenedRadiusMeters: Int?,
    distanceUnit: String,
): String {
    val radius =
        widenedRadiusMeters?.let { formatDistanceForUnit(distanceMeters = it, fallbackLabel = null, distanceUnit = distanceUnit) }
            ?: return GRID_WIDENED_NOTE
    return "Showing people up to $radius away"
}

internal const val GRID_WIDENED_TAG: String = "grid-widened-note"
internal const val GRID_CONTACT_REACH_TAG: String = "grid-contact-reach-note"

/**
 * G3-G: "Messaging people farther than 100 km away needs Select", in the member's unit, when the server
 * says this Grid shows people beyond the viewer's contact reach. Null otherwise (Select, within reach).
 */
internal fun gridContactReachNote(
    contactReachMeters: Int?,
    distanceUnit: String,
): String? {
    val reach = contactReachMeters?.let { formatDistanceForUnit(distanceMeters = it, fallbackLabel = null, distanceUnit = distanceUnit) } ?: return null
    return "Messaging people farther than $reach away needs Select"
}

@Composable
private fun GridContextCounts(
    cards: List<GridProfileCardUi>,
    rangeLabel: String?,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = cards.size.toString(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            // Upcoming visitors aren't nearby yet, so the strip says what the list is.
            text = if (cards.isNotEmpty() && cards.all { it.visitingDates != null }) "VISITING SOON" else "NEARBY",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
            letterSpacing = 0.4.sp,
        )
        Spacer(modifier = Modifier.weight(1f))
        rangeLabel?.let {
            Text(
                text = it,
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** Min–max distance of the loaded cards, e.g. "100 m – 7.8 km" (or a single value if all equal). */
private fun gridDistanceRangeLabel(
    cards: List<GridProfileCardUi>,
    distanceUnit: String,
): String? {
    val meters = cards.mapNotNull { it.distanceMeters }
    if (meters.isEmpty()) return null
    val min = meters.min()
    val max = meters.max()
    val minLabel =
        formatDistanceForUnit(distanceMeters = min, fallbackLabel = null, distanceUnit = distanceUnit)
            ?: return null
    if (min == max) return minLabel
    val maxLabel =
        formatDistanceForUnit(distanceMeters = max, fallbackLabel = null, distanceUnit = distanceUnit)
            ?: return minLabel
    return "$minLabel – $maxLabel"
}
