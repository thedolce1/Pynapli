package com.pynapli.app.grid

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliMotion
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.ArrowUpward

internal object GridNewNearbyTags {
    const val PILL: String = "grid-new-nearby-pill"
}

/** The pill's copy for new people. Never a number: founder rule (2026-12-04), the Grid shows no count of people. */
internal const val NEW_NEARBY_LABEL: String = "New people nearby"

/** The pill's copy when the held order is for where the viewer moved to (G3-E). */
internal const val MOVED_ORDER_LABEL: String = "Updated for where you are"

/**
 * The pill's copy: a move outranks new people, since the held order is for another place, not only
 * new people at this one. Null when there is nothing to show.
 */
internal fun gridPillLabel(
    newNearbyReady: Boolean,
    movedOrderReady: Boolean,
): String? =
    when {
        movedOrderReady -> MOVED_ORDER_LABEL
        newNearbyReady -> NEW_NEARBY_LABEL
        else -> null
    }

/**
 * "New people nearby" (plan G7): floats over the top of the Grid when a quiet refresh found people who
 * are not on screen yet, or "Updated for where you are" (G3-E) when the viewer moved while scrolled
 * down. The cards underneath never move on their own; tapping this applies the new order and
 * scrolls to the top. A transient action, so it takes the gold accent.
 */
@Composable
internal fun GridNewNearbyPill(
    newNearbyReady: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    movedOrderReady: Boolean = false,
) {
    val label = gridPillLabel(newNearbyReady, movedOrderReady)
    // Keep the last copy while the pill animates out, so it never goes blank mid-exit.
    var shownLabel by remember { mutableStateOf(label.orEmpty()) }
    LaunchedEffect(label) { if (label != null) shownLabel = label }
    AnimatedVisibility(
        visible = label != null,
        enter = fadeIn(PynapliMotion.standardTween()) + slideInVertically(PynapliMotion.standardTween()) { -it },
        exit = fadeOut(PynapliMotion.standardTween()) + slideOutVertically(PynapliMotion.standardTween()) { -it },
        modifier = modifier,
    ) {
        Row(
            modifier =
                Modifier
                    .padding(top = 8.dp)
                    .minimumInteractiveComponentSize()
                    .clip(PynapliShape.PillShape)
                    .background(PynapliColors.Accent)
                    .handCursor()
                    .clickable(
                        onClickLabel = if (movedOrderReady) "Show people near where you are" else "Show new people nearby",
                        role = Role.Button,
                        onClick = onClick,
                    ).padding(horizontal = 14.dp, vertical = 7.dp)
                    .testTag(GridNewNearbyTags.PILL),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.ArrowUpward,
                contentDescription = null,
                tint = PynapliColors.TextInverse,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = shownLabel,
                color = PynapliColors.TextInverse,
                // labelMedium's size on the inherited line box, so the pill keeps its height (UI-2).
                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}
