package com.pynapli.app.swipe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliErrorState
import com.pynapli.app.design.SwipeCardTokens
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Bolt
import com.pynapli.app.design.icons.filled.CloudOff
import com.pynapli.app.design.icons.filled.GridView
import com.pynapli.app.design.icons.filled.Place
import com.pynapli.app.design.icons.filled.Refresh
import com.pynapli.app.design.icons.filled.Style
import com.pynapli.app.design.icons.filled.Tune

/**
 * The end of the deck is a destination, not a dead end: it says why it is empty and offers the next
 * move. The server has already run its relaxation pass (FILTERS_SPEC L487-489), so the useful
 * moves are widening filters, swiping somewhere else with Travel mode, or the Grid (S2-6b). At most
 * three buttons ([emptyDeckActions]); "Check again" and, when a Boost is ready, "Use a Boost" are
 * text links under them.
 */
@Composable
internal fun EmptyDeck(
    filtersActive: Boolean,
    onRefresh: () -> Unit,
    onOpenFilters: () -> Unit,
    onOpenTravel: () -> Unit = {},
    verifiedCouplesOnly: Boolean = false,
    // S2-4a: set when this "Matches you" deck is empty but "Everyone" would not be.
    onShowEveryone: (() -> Unit)? = null,
    // S2-6b: switch to the Grid tab; null where there is no Grid to switch to.
    onBrowseGrid: (() -> Unit)? = null,
    // S2-6b: set only while the member has a Boost to spend and none is running (opens the Boost sheet).
    onUseBoost: (() -> Unit)? = null,
) {
    val copy =
        emptyDeckCopy(
            filtersActive = filtersActive,
            verifiedCouplesOnly = verifiedCouplesOnly,
            everyoneWouldShowMore = onShowEveryone != null,
        )
    val actions =
        emptyDeckActions(
            showEveryoneOffered = onShowEveryone != null,
            gridAvailable = onBrowseGrid != null,
        )
    SwipeDeckStatus(
        icon = Icons.Filled.Style,
        iconTint = MaterialTheme.colorScheme.primary,
        title = copy.title,
        message = copy.message,
        modifier = Modifier.testTag(SwipeTestTags.EMPTY_DECK),
    ) {
        actions.forEachIndexed { index, action ->
            // One primary action, the first; the rest step down.
            EmptyDeckButton(
                primary = index == 0,
                onClick =
                    when (action) {
                        EmptyDeckAction.ShowEveryone -> onShowEveryone ?: {}
                        EmptyDeckAction.Widen -> onOpenFilters
                        EmptyDeckAction.Travel -> onOpenTravel
                        EmptyDeckAction.BrowseGrid -> onBrowseGrid ?: {}
                    },
                testTag = action.testTag,
            ) {
                action.icon?.let { icon ->
                    Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                }
                Text(action.label(filtersActive))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onRefresh, modifier = Modifier.handCursor().testTag(SwipeTestTags.EMPTY_CHECK_AGAIN)) {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text("Check again")
            }
            onUseBoost?.let { useBoost ->
                TextButton(onClick = useBoost, modifier = Modifier.handCursor().testTag(SwipeTestTags.EMPTY_USE_BOOST)) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = PynapliColors.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.size(6.dp))
                    Text(USE_BOOST_LABEL)
                }
            }
        }
    }
}

@Composable
private fun EmptyDeckButton(
    primary: Boolean,
    onClick: () -> Unit,
    testTag: String,
    content: @Composable RowScope.() -> Unit,
) {
    if (primary) {
        Button(onClick = onClick, modifier = Modifier.fillMaxWidth().handCursor().testTag(testTag), content = content)
    } else {
        OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().handCursor().testTag(testTag), content = content)
    }
}

/** The empty deck's buttons, in order (S2-6b). */
internal enum class EmptyDeckAction(
    val testTag: String,
    val icon: ImageVector?,
) {
    ShowEveryone(SwipeTestTags.EMPTY_SHOW_EVERYONE, null),
    Widen(SwipeTestTags.EMPTY_WIDEN_FILTERS, Icons.Filled.Tune),
    Travel(SwipeTestTags.EMPTY_TRAVEL, Icons.Filled.Place),
    BrowseGrid(SwipeTestTags.EMPTY_BROWSE_GRID, Icons.Filled.GridView),
    ;

    fun label(filtersActive: Boolean): String =
        when (this) {
            ShowEveryone -> SHOW_EVERYONE_LABEL
            Widen -> if (filtersActive) "Widen filters" else "Widen your search"
            Travel -> "Try Travel mode"
            BrowseGrid -> BROWSE_GRID_LABEL
        }
}

/**
 * At most three buttons (S2-6b): "Show everyone" when offered, else "Widen"; then Travel; then
 * "Browse the Grid". "Widen" stays reachable from the header's Filters, so it only comes back as the
 * third button when "Show everyone" leads and there is no Grid to offer.
 */
internal fun emptyDeckActions(
    showEveryoneOffered: Boolean,
    gridAvailable: Boolean,
): List<EmptyDeckAction> =
    buildList {
        add(if (showEveryoneOffered) EmptyDeckAction.ShowEveryone else EmptyDeckAction.Widen)
        add(EmptyDeckAction.Travel)
        when {
            gridAvailable -> add(EmptyDeckAction.BrowseGrid)
            showEveryoneOffered -> add(EmptyDeckAction.Widen)
        }
    }

internal const val BROWSE_GRID_LABEL = "Browse the Grid"
internal const val USE_BOOST_LABEL = "Use a Boost"

internal const val SHOW_EVERYONE_LABEL = "Show everyone"

internal data class EmptyDeckCopy(
    val title: String,
    val message: String,
)

/**
 * Empty-deck words. "Verified couples only" is never relaxed by the server, so with it on the deck
 * says plainly that no verified couples are nearby, rather than hinting at dealbreakers.
 */
internal fun emptyDeckCopy(
    filtersActive: Boolean,
    verifiedCouplesOnly: Boolean,
    everyoneWouldShowMore: Boolean = false,
): EmptyDeckCopy =
    when {
        // S2-4a: people are here (home, Travel or a browsed city: so the words never say "nearby"), just not
        // looking for someone like you (or not who you're looking for).
        everyoneWouldShowMore ->
            EmptyDeckCopy(
                title = "Nobody here is looking for someone like you yet",
                message = "There are other people here. See everyone instead, or swipe another city with Travel mode.",
            )
        verifiedCouplesOnly ->
            EmptyDeckCopy(
                title = "No verified couples nearby yet",
                message =
                    "Only couples where both partners are selfie-verified show here. Widen distance or " +
                        "change filters, or swipe another city with Travel mode.",
            )
        filtersActive ->
            EmptyDeckCopy(
                title = "No one else matches your filters",
                message = "Widen distance or drop a dealbreaker to see more people, or swipe another city with Travel mode.",
            )
        else ->
            EmptyDeckCopy(
                title = "You've seen everyone nearby",
                message = "New people join every day. Widen your search, or swipe another city with Travel mode.",
            )
    }

/**
 * A full-deck load failure. Offline gets its own words: saved swipes are not lost (the crash-safe
 * queue sends them on reconnect), so the person is told so rather than shown a server string.
 */
@Composable
internal fun SwipeError(
    message: String,
    onRetry: () -> Unit,
    errorCode: String? = null,
) {
    if (errorCode in OFFLINE_ERROR_CODES) {
        SwipeDeckStatus(
            icon = Icons.Filled.CloudOff,
            iconTint = PynapliColors.TextSecondary,
            title = "You're offline",
            message = "Reconnect to load more people. Swipes you make are saved and send when you're back.",
            modifier = Modifier.testTag(SwipeTestTags.OFFLINE_DECK),
        ) {
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().handCursor()) {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Try again")
            }
        }
        return
    }
    PynapliErrorState(
        title = "Couldn't load your deck",
        message = message.ifBlank { "Check your connection and try again." },
        onRetry = onRetry,
    )
}

/** The first deck load: a quiet card-shaped placeholder where the card will be, not a bare spinner. */
@Composable
internal fun SwipeDeckLoading() {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .clip(SwipeCardTokens.Shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), SwipeCardTokens.Shape)
                .testTag(SwipeTestTags.LOADING_DECK),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun SwipeDeckStatus(
    icon: ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit,
) {
    Column(
        modifier =
            modifier
                .widthIn(max = 360.dp)
                .padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(30.dp))
        }
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(6.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actions()
        }
    }
}

private val OFFLINE_ERROR_CODES = setOf("NETWORK_ERROR", "NETWORK_TIMEOUT")
