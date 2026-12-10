package com.pynapli.app.swipe

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliContentWidth
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.automirrored.filled.ArrowBack
import com.pynapli.app.design.icons.automirrored.filled.ArrowForward
import com.pynapli.app.design.icons.filled.ArrowUpward
import com.pynapli.app.location.LocationRequiredPrompt
import com.pynapli.app.location.LocationUiState
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.profile.ProfileTagSet

@Composable
internal fun SwipeScreenContent(
    state: SwipeUiState,
    travelCityName: String?,
    requestedAction: String?,
    distanceUnit: String,
    onOpenFilters: () -> Unit,
    onOpenTravel: () -> Unit,
    onOpenStore: () -> Unit,
    onOpenPsync: (() -> Unit)? = null,
    onFilterSelected: (SwipeFilterType) -> Unit,
    onRetryDeck: () -> Unit,
    onActionConsumed: () -> Unit,
    onOpenProfile: (SwipeCardDto) -> Unit,
    onLinkedPartnerTap: (SwipeCardDto) -> Unit,
    onSwiped: (SwipeCardDto, String) -> Unit,
    onRetryPendingActions: () -> Unit,
    onRewind: () -> Unit,
    onPass: () -> Unit,
    onPineappleLike: () -> Unit,
    onLike: () -> Unit,
    modifier: Modifier = Modifier,
    // S2-2: a swipe right on a card the server already refused for reach in this deck (the card snaps
    // back); a card merely marked beyond reach still leaves and its like is sent.
    onLockedLike: (SwipeCardDto) -> Unit = {},
    // Something covers the deck (the match moment, a sheet): keys stay with it, and the stage takes
    // focus back when it closes so the arrow keys keep working without a click.
    deckCovered: Boolean = false,
    // S2-4a: the empty "Matches you" deck's "Show everyone".
    onShowEveryone: () -> Unit = {},
    // S2-4b: the viewer's own tags (Profile Hub state), for the cards' "In common" row.
    viewerTags: ProfileTagSet? = null,
    // S2-6b: Likes You (Activity's Flirts) with its unseen-like count, and the shared Boost control,
    // at the end of the chip row; null hides each.
    likesYouCount: Int = 0,
    likesYouDotOnly: Boolean = false,
    onOpenLikesYou: (() -> Unit)? = null,
    boostControl: (@Composable () -> Unit)? = null,
    // S2-6b: the empty deck's "Browse the Grid" and, while a Boost is ready, "Use a Boost".
    onBrowseGrid: (() -> Unit)? = null,
    onUseBoost: (() -> Unit)? = null,
    // LOC-1: the server holds no location for the viewer: the Grid's location prompt, same button.
    locationState: LocationUiState = LocationUiState(),
    onUseCurrentLocation: (() -> Unit)? = null,
) {
    // Desktop stage (WEB_PWA_GAMEPLAN.md W4): wide panes center the deck at a card-
    // comfortable width instead of stretching one hero card across a monitor, and the
    // keyboard drives it — ← pass, ↑ pineapple, → like. Phone-width panes unchanged.
    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .testTag(SwipeTestTags.ROOT)
                .background(MaterialTheme.colorScheme.background),
    ) {
        val wideStage = maxWidth >= WideStageMinPaneWidth
        val keyActionsEnabled = state.hasMore && !state.actionQueueFull && !state.isSubmitting && !deckCovered
        val stageFocus = remember { FocusRequester() }
        // Which side each card left by, so Rewind brings it back in from there.
        val exitMemory = remember { SwipeExitMemory() }
        // Keys need focus; grab it whenever the wide stage (re)appears so arrows work
        // immediately. Compact never requests — the phone flow has no keyboard.
        LaunchedEffect(wideStage, deckCovered) {
            if (wideStage && !deckCovered) runCatching { stageFocus.requestFocus() }
        }

        Column(
            modifier =
                Modifier
                    .then(
                        if (wideStage) {
                            Modifier
                                .align(Alignment.TopCenter)
                                .widthIn(max = PynapliContentWidth.Stage)
                                .fillMaxHeight()
                        } else {
                            Modifier.fillMaxSize()
                        },
                    ).statusBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 12.dp)
                    .focusRequester(stageFocus)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (!wideStage || event.type != KeyEventType.KeyDown || !keyActionsEnabled) {
                            return@onPreviewKeyEvent false
                        }
                        when (event.key) {
                            Key.DirectionLeft -> {
                                onPass()
                                true
                            }

                            Key.DirectionRight -> {
                                onLike()
                                true
                            }

                            Key.DirectionUp -> {
                                onPineappleLike()
                                true
                            }

                            else -> false
                        }
                    }
                    // Space / Enter open the top card's profile. onKeyEvent, not preview, so a focused
                    // button (a filter chip, an action) still gets its own Space / Enter first.
                    .onKeyEvent { event ->
                        if (!wideStage || deckCovered || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        val top = state.topCard ?: return@onKeyEvent false
                        when (event.key) {
                            Key.Spacebar, Key.Enter, Key.NumPadEnter -> {
                                onOpenProfile(top)
                                true
                            }
                            else -> false
                        }
                    },
        ) {
            SwipeHeader(
                activeFilterCount = state.swipeFilters.activeCount,
                travelCityName = travelCityName,
                onOpenFilters = onOpenFilters,
                onOpenTravel = onOpenTravel,
                onOpenPsync = onOpenPsync,
            )
            Spacer(Modifier.height(10.dp))
            SwipeFilterRow(
                filters = state.filters,
                onFilterSelected = onFilterSelected,
                likesYouCount = likesYouCount,
                likesYouDotOnly = likesYouDotOnly,
                onOpenLikesYou = onOpenLikesYou,
                boostControl = boostControl,
            )
            state.paywallMessage?.let { message ->
                SwipePaywallRow(
                    message = message,
                    onOpenStore = onOpenStore,
                    actionLabel = if (state.errorCode == DESTINATION_SELECT_REQUIRED) "Get Select" else "Social",
                )
            }
            // S2-2: say up front that some people here need Select to like, as the Grid does for messaging.
            swipeContactReachNote(
                hasBeyondReachCards = state.hasBeyondReachCards,
                contactReachMeters = state.contactReachMeters,
                browsing = state.browsing,
                browsePlaceLabel = state.browsePlaceLabel,
                distanceUnit = distanceUnit,
            )?.let { note ->
                Text(
                    text = note,
                    color = PynapliColors.TextTertiary,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 6.dp).testTag(SwipeTestTags.CONTACT_REACH_NOTE),
                )
            }
            Spacer(Modifier.height(10.dp))

            SwipeDeckArea(
                state = state,
                requestedAction = requestedAction,
                distanceUnit = distanceUnit,
                onRetryDeck = onRetryDeck,
                onOpenFilters = onOpenFilters,
                onOpenTravel = onOpenTravel,
                onPineappleGesture = { onPineappleLike() },
                exitMemory = exitMemory,
                onActionConsumed = onActionConsumed,
                onOpenProfile = onOpenProfile,
                onLinkedPartnerTap = onLinkedPartnerTap,
                onSwiped = onSwiped,
                onLockedLike = onLockedLike,
                onShowEveryone = onShowEveryone,
                viewerTags = viewerTags,
                onBrowseGrid = onBrowseGrid,
                onUseBoost = onUseBoost,
                locationState = locationState,
                onUseCurrentLocation = onUseCurrentLocation,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
            )

            Spacer(Modifier.height(16.dp))
            if (state.errorMessage != null && state.cards.isNotEmpty()) {
                SwipeInlineError(message = state.errorMessage, code = state.errorCode)
                Spacer(Modifier.height(8.dp))
            }
            if (state.pendingActionCount > 0) {
                SwipePendingSync(
                    count = state.pendingActionCount,
                    onRetry = onRetryPendingActions,
                )
                Spacer(Modifier.height(8.dp))
            }

            SwipeActions(
                actionEnabled = state.hasMore && !state.actionQueueFull,
                rewindEnabled = !state.isSubmitting && !state.isRewinding,
                isSubmitting = false,
                onRewind = onRewind,
                onPass = onPass,
                onPineappleLike = onPineappleLike,
                onLike = onLike,
            )

            if (wideStage) {
                SwipeKeyboardHints(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                )
            }
        }
    }
}

private val WideStageMinPaneWidth = 600.dp

@Composable
private fun SwipeKeyboardHints(modifier: Modifier = Modifier) {
    // Icon glyphs, not arrow characters — the bundled font has no ←/↑/→.
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SwipeKeyHint(icon = Icons.AutoMirrored.Filled.ArrowBack, label = "Pass")
        SwipeKeyHint(icon = Icons.Filled.ArrowUpward, label = "Pineapple")
        SwipeKeyHint(icon = Icons.AutoMirrored.Filled.ArrowForward, label = "Like")
    }
}

@Composable
private fun SwipeKeyHint(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = PynapliColors.TextTertiary,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = label,
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun SwipeDeckArea(
    state: SwipeUiState,
    requestedAction: String?,
    distanceUnit: String,
    onRetryDeck: () -> Unit,
    onOpenFilters: () -> Unit,
    onOpenTravel: () -> Unit,
    onPineappleGesture: (SwipeCardDto) -> Unit,
    exitMemory: SwipeExitMemory,
    onActionConsumed: () -> Unit,
    onOpenProfile: (SwipeCardDto) -> Unit,
    onLinkedPartnerTap: (SwipeCardDto) -> Unit,
    onSwiped: (SwipeCardDto, String) -> Unit,
    modifier: Modifier = Modifier,
    onLockedLike: (SwipeCardDto) -> Unit = {},
    onShowEveryone: () -> Unit = {},
    viewerTags: ProfileTagSet? = null,
    onBrowseGrid: (() -> Unit)? = null,
    onUseBoost: (() -> Unit)? = null,
    locationState: LocationUiState = LocationUiState(),
    onUseCurrentLocation: (() -> Unit)? = null,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        when {
            state.isLoading && state.cards.isEmpty() -> {
                SwipeDeckLoading()
            }
            state.needsLocation && onUseCurrentLocation != null -> {
                LocationRequiredPrompt(
                    locationState = locationState,
                    onUseCurrentLocation = onUseCurrentLocation,
                    message = "Use current location to see people near you.",
                )
            }
            state.errorMessage != null && state.cards.isEmpty() && state.nextCursor == null -> {
                SwipeError(
                    message = state.errorMessage,
                    onRetry = onRetryDeck,
                    errorCode = state.errorCode,
                )
            }
            state.cards.isEmpty() && state.nextCursor != null -> {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            !state.hasMore -> {
                EmptyDeck(
                    filtersActive = state.swipeFilters.isAnyActive,
                    verifiedCouplesOnly = state.swipeFilters.verifiedCouples,
                    onRefresh = onRetryDeck,
                    onOpenFilters = onOpenFilters,
                    onOpenTravel = onOpenTravel,
                    onShowEveryone =
                        onShowEveryone.takeIf {
                            state.everyoneWouldShowMore && !state.swipeFilters.showEveryone
                        },
                    onBrowseGrid = onBrowseGrid,
                    onUseBoost = onUseBoost,
                )
            }
            else -> {
                SwipeCardStack(
                    cards = state.cards,
                    likeLockedUserIds = state.reachRefusedUserIds,
                    plainLikeLocked = state.plainLikeLocked,
                    enabled = !state.actionQueueFull,
                    requestedAction = requestedAction,
                    distanceUnit = distanceUnit,
                    onActionConsumed = onActionConsumed,
                    onOpenProfile = onOpenProfile,
                    onLinkedPartnerTap = onLinkedPartnerTap,
                    onSwiped = onSwiped,
                    onPineappleGesture = onPineappleGesture,
                    exitMemory = exitMemory,
                    onLockedLike = onLockedLike,
                    viewerTags = viewerTags,
                )
            }
        }
    }
}
