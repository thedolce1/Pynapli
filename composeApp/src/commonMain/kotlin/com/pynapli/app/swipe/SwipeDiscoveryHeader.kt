package com.pynapli.app.swipe

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliHeaderActionButton
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliScreenHeader
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Favorite
import com.pynapli.app.design.icons.filled.FavoriteBorder
import com.pynapli.app.design.icons.filled.Lock
import com.pynapli.app.design.icons.filled.Style

internal object SwipeHeaderTags {
    const val OPEN_PSYNC = "swipe_open_psync"
}

@Composable
internal fun SwipeHeader(
    activeFilterCount: Int,
    travelCityName: String?,
    onOpenFilters: () -> Unit,
    onOpenTravel: () -> Unit,
    onOpenPsync: (() -> Unit)? = null,
) {
    // Slim single-row header: the bottom nav already labels this tab "Swipe", so the tall
    // title/subtitle/icon block is dropped to give the card deck the maximum vertical space.
    // Psync / Travel / Filters stay as compact text actions; Travel surfaces the active city.
    // insets = false: the Swipe content column already applies the status-bar inset + padding,
    // so the shared header contributes only the slot layout (leading icon, title, text actions).
    PynapliScreenHeader(
        insets = false,
        leading = {
            Icon(
                imageVector = Icons.Filled.Style,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        },
        title = "Swipe",
        actions = {
            // TextButton defaults to colorScheme.primary, which made all three of these gold at
            // equal weight — competing with each other and with the gold brand glyph, so nothing
            // read as primary. They are quiet actions by default; the accent is spent only where it
            // carries information, i.e. when Travel or Filters are actually ACTIVE. Same rule the
            // Grid chips already follow.
            onOpenPsync?.let { openPsync ->
                TextButton(
                    onClick = openPsync,
                    colors = ButtonDefaults.textButtonColors(contentColor = PynapliColors.TextSecondary),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.testTag(SwipeHeaderTags.OPEN_PSYNC).handCursor(),
                ) {
                    Text(text = "Psync", maxLines = 1, style = MaterialTheme.typography.labelLarge)
                }
            }
            TextButton(
                onClick = onOpenTravel,
                colors =
                    ButtonDefaults.textButtonColors(
                        contentColor =
                            if (travelCityName != null) PynapliColors.Accent else PynapliColors.TextSecondary,
                    ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag(TravelModeTags.OPEN_SHEET).handCursor(),
            ) {
                Text(text = travelCityName ?: "Travel", maxLines = 1, style = MaterialTheme.typography.labelLarge)
            }
            TextButton(
                onClick = onOpenFilters,
                colors =
                    ButtonDefaults.textButtonColors(
                        contentColor =
                            if (activeFilterCount > 0) PynapliColors.Accent else PynapliColors.TextSecondary,
                    ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag(SwipeFilterTags.OPEN_SHEET).handCursor(),
            ) {
                Text(
                    text = if (activeFilterCount > 0) "Filters ($activeFilterCount)" else "Filters",
                    maxLines = 1,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
    )
}

/**
 * The quick chips, with the Swipe tab's two shortcuts at the row's end (S2-6b): Likes You (the
 * Activity tab's Flirts, where swipe likes land, with the unseen-like count) and the shared Boost
 * control. They live here rather than in the header because the header's three text actions
 * (Psync, Travel, Filters) already fill a 360 dp phone; the chips scroll under the shortcuts.
 */
@Composable
internal fun SwipeFilterRow(
    filters: List<SwipeFilterUi>,
    onFilterSelected: (SwipeFilterType) -> Unit,
    likesYouCount: Int = 0,
    onOpenLikesYou: (() -> Unit)? = null,
    boostControl: (@Composable () -> Unit)? = null,
    likesYouDotOnly: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            filters.forEach { filter ->
                item(
                    key = filter.type.name,
                    contentType = "swipe-filter-chip",
                ) {
                    PynapliPill(
                        text = filter.label,
                        selected = filter.active,
                        onClick = { onFilterSelected(filter.type) },
                    )
                }
            }
        }
        onOpenLikesYou?.let { open ->
            SwipeLikesYouButton(count = likesYouCount, onClick = open, dotOnly = likesYouDotOnly)
        }
        boostControl?.invoke()
    }
}

/** A heart with the unseen-like count; opens Likes You (Activity's Flirts). */
@Composable
internal fun SwipeLikesYouButton(
    count: Int,
    onClick: () -> Unit,
    // AC-2 badges: a capped plan shows a dot, never a number (no count of gated likers).
    dotOnly: Boolean = false,
) {
    val description = likesYouContentDescription(count, dotOnly)
    if (count > 0) {
        BadgedBox(
            badge = {
                // Material3 draws the small dot only when the badge has no content.
                if (dotOnly) {
                    Badge()
                } else {
                    Badge { Text(text = if (count > 9) "9+" else count.toString()) }
                }
            },
        ) {
            PynapliHeaderActionButton(
                icon = Icons.Filled.Favorite,
                contentDescription = description,
                onClick = onClick,
                modifier = Modifier.testTag(SwipeTestTags.OPEN_LIKES_YOU),
                tint = PynapliColors.Accent,
            )
        }
    } else {
        PynapliHeaderActionButton(
            icon = Icons.Filled.FavoriteBorder,
            contentDescription = description,
            onClick = onClick,
            modifier = Modifier.testTag(SwipeTestTags.OPEN_LIKES_YOU),
            tint = PynapliColors.TextSecondary,
        )
    }
}

internal fun likesYouContentDescription(
    count: Int,
    dotOnly: Boolean = false,
): String =
    when {
        count <= 0 -> "Likes You"
        dotOnly -> "Likes You, new likes"
        count == 1 -> "Likes You, 1 new like"
        else -> "Likes You, $count new likes"
    }

@Composable
internal fun SwipePaywallRow(
    message: String,
    onOpenStore: () -> Unit,
    // S2-2: the plan this upsell sells ("Get Select" for reach); "Social" as before otherwise.
    actionLabel: String = "Social",
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .clip(PynapliShape.CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onOpenStore, modifier = Modifier.handCursor()) {
            Text(text = actionLabel, maxLines = 1)
        }
    }
}
