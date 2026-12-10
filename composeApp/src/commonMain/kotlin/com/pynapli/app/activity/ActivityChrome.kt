package com.pynapli.app.activity

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliEmptyState
import com.pynapli.app.design.PynapliHeaderActionButton
import com.pynapli.app.design.PynapliLayout
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliScreenHeader
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Notifications
import com.pynapli.app.design.icons.filled.Refresh

@Composable
internal fun ActivityInlineMessage(
    message: String?,
    isError: Boolean,
) {
    if (message == null) return
    Text(
        text = message,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

internal const val ACTIVITY_UNDO_BAR_TAG = "activity-undo-bar"

/** AC-7 (A20): the room the lists keep below their last row while the overlaid Undo bar shows. */
internal val ActivityUndoBarReservedHeight = 72.dp

/**
 * AC-7 (A20): "Removed from Activity · Undo" while the removal can still be undone (the holder's window). The app
 * has no snackbar host, so Activity overlays it at the bottom of its content like one (it never reflows the list).
 */
@Composable
internal fun ActivityUndoBar(
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A polite live region: announced when it appears (TalkBack, VoiceOver), so the short Undo window is
    // reachable without sight.
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(PynapliShape.CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f), PynapliShape.CardShape)
                .padding(start = 14.dp, end = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(ACTIVITY_UNDO_BAR_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Removed from Activity",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onUndo, modifier = Modifier.handCursor()) {
            Text(text = "Undo", fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

internal object ActivityTabTags {
    fun dot(tab: ActivityTabUi): String = "activity-tab-dot-${tab.apiValue}"
}

/** A15: [dots] are the pills with something unseen (ActivityUiState.tabDots): a plain dot, never a number. */
@Composable
internal fun ActivityTabRow(
    selectedTab: ActivityTabUi,
    onTabSelected: (ActivityTabUi) -> Unit,
    dots: Set<ActivityTabUi> = emptySet(),
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = PynapliLayout.ScreenPadding, end = PynapliLayout.ScreenPadding, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ActivityTabUi.entries.forEach { tab ->
            item(key = tab.name) {
                PynapliPill(
                    text = tab.label,
                    selected = tab == selectedTab,
                    onClick = { onTabSelected(tab) },
                    trailing =
                        if (tab in dots) {
                            {
                                // Material3 draws its small dot when the badge has no content (as the nav badge).
                                Badge(
                                    modifier =
                                        Modifier
                                            .testTag(ActivityTabTags.dot(tab))
                                            .semantics { contentDescription = "new" },
                                )
                            }
                        } else {
                            null
                        },
                )
            }
        }
    }
}

@Composable
internal fun ActivityHeader(
    loading: Boolean,
    onRefresh: () -> Unit,
) {
    PynapliScreenHeader(
        title = "Activity",
        actions = {
            PynapliHeaderActionButton(
                icon = Icons.Filled.Refresh,
                contentDescription = "Refresh activity",
                onClick = onRefresh,
                enabled = !loading,
            )
        },
    )
}

@Composable
internal fun ActivityLoadMoreRow(
    loading: Boolean,
    onLoadMore: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        OutlinedButton(
            onClick = onLoadMore,
            enabled = !loading,
            modifier = Modifier.handCursor(enabled = !loading),
        ) {
            if (loading) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 2.dp,
                    modifier =
                        Modifier
                            .padding(end = 8.dp)
                            .size(16.dp),
                )
            }
            Text(text = if (loading) "Loading" else "Load more", maxLines = 1)
        }
    }
}

@Composable
internal fun EmptyActivityState(
    label: String,
    modifier: Modifier = Modifier,
) {
    PynapliEmptyState(
        icon = Icons.Filled.Notifications,
        title = label,
        modifier = modifier,
    )
}

internal fun ActivityTabUi.emptyLabel(): String =
    when (this) {
        ActivityTabUi.Flirts -> "No flirts yet."
        ActivityTabUi.Views -> "No views yet."
        ActivityTabUi.Requests -> "No requests yet."
    }
