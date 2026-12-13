package com.pynapli.app.activity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliContentWidth
import com.pynapli.app.design.PynapliErrorState
import com.pynapli.app.design.PynapliGridSkeleton
import com.pynapli.app.design.PynapliListSkeleton
import com.pynapli.app.design.PynapliMaxWidthColumn
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.pynapliEntrance
import com.pynapli.app.grid.GridPullToRefresh
import com.pynapli.app.time.rememberNowMillis
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.launch

@Composable
fun ActivityScreen(
    modifier: Modifier = Modifier,
    stateHolder: ActivityStateHolder,
    distanceUnit: String = AppSettings.UNIT_METRIC,
    onOpenStore: () -> Unit = {},
    onOpenMatch: (ActivityEventDto) -> Unit = {},
    onOpenPartnerChatInvite: (String) -> Unit = {},
    onOpenPsync: (String) -> Unit = {},
    onOpenProfile: (ActivityEventDto) -> Unit = {},
    // AC-6 (plan AC-9): a partner's Tonight proposal row opens the Tonight surface (Approve / Decline there).
    onOpenTonight: () -> Unit = {},
    // AC-7 (A20): a Requests row's X. The shell passes its long-lived scope's launch so the delayed dismiss
    // outlives this screen; the default uses this screen's scope (the holder still commits when it is cancelled).
    onRemoveFromActivity: ((String) -> Unit)? = null,
    // AC-2 badges (A6, A11): Activity is the front surface of a visible app (web: the browser tab), with no
    // Tonight, Psync, Store, profile sheet or conversation drawn over it (the shell's activitySurfaceCovered).
    appVisible: Boolean = true,
) {
    val state by stateHolder.state.collectAsState()
    val scope = rememberCoroutineScope()
    // A13: one clock for every row and tile's "how long ago", ticking each minute only while Activity is in front.
    val nowMillis = rememberNowMillis(active = appVisible)

    // Activity in front of a visible app: no banner, and what arrives is marked seen. Opening it (or coming back to
    // it) loads the tab and marks it seen, which clears its part of the badge.
    DisposableEffect(stateHolder) {
        onDispose { stateHolder.setScreenVisible(false) }
    }
    LaunchedEffect(stateHolder, appVisible) {
        stateHolder.setScreenVisible(appVisible)
        if (appVisible) stateHolder.load()
    }

    ActivityScreenContent(
        state = state,
        onTabSelected = { tab -> scope.launch { stateHolder.selectTab(tab) } },
        onOpenProfile = onOpenProfile,
        onAlbumRequestDecision = { eventId, approve ->
            scope.launch { stateHolder.respondToAlbumRequest(eventId, approve) }
        },
        onRemoveEvent = { eventId ->
            if (onRemoveFromActivity != null) {
                onRemoveFromActivity(eventId)
            } else {
                scope.launch { stateHolder.removeFromActivity(eventId) }
            }
        },
        onUndoRemoval = stateHolder::undoRemoval,
        onOpenMatch = onOpenMatch,
        onOpenPartnerChatInvite = onOpenPartnerChatInvite,
        onOpenPsync = onOpenPsync,
        onOpenTonight = onOpenTonight,
        onLikeBack = { item -> scope.launch { stateHolder.likeBack(item) } },
        likedBackEventIds = state.likedBackEventIds,
        onLoadMore = { scope.launch { stateHolder.loadMore() } },
        onRefresh = { scope.launch { stateHolder.load() } },
        onPullRefresh = { scope.launch { stateHolder.pullToRefresh() } },
        onOpenStore = onOpenStore,
        distanceUnit = distanceUnit,
        nowMillis = nowMillis,
        modifier = modifier,
    )
}

@Composable
private fun ActivityScreenContent(
    state: ActivityUiState,
    onTabSelected: (ActivityTabUi) -> Unit,
    onOpenProfile: (ActivityEventDto) -> Unit,
    onAlbumRequestDecision: (String, Boolean) -> Unit,
    onRemoveEvent: (String) -> Unit,
    onUndoRemoval: () -> Unit,
    onOpenMatch: (ActivityEventDto) -> Unit,
    onOpenPartnerChatInvite: (String) -> Unit,
    onOpenPsync: (String) -> Unit,
    onOpenTonight: () -> Unit,
    onLikeBack: (ActivityEventDto) -> Unit,
    likedBackEventIds: Set<String>,
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
    onPullRefresh: () -> Unit,
    onOpenStore: () -> Unit,
    distanceUnit: String,
    nowMillis: Long,
    modifier: Modifier = Modifier,
) {
    // AC-7 (A12): a gated Likes You / Viewed Me tab always shows its wall, even with no revealed row (a Free member
    // who removed their one revealed tile still has people waiting).
    val showsGatedWall = state.hasGated && state.selectedTab.isFomoGridTab()

    PynapliMaxWidthColumn(
        maxWidth = PynapliContentWidth.WideFeed,
        modifier = modifier,
    ) {
        ActivityHeader(
            loading = state.isLoading,
            onRefresh = onRefresh,
        )
        ActivityTabRow(
            selectedTab = state.selectedTab,
            onTabSelected = onTabSelected,
            dots = state.tabDots,
        )
        ActivityInlineMessage(
            message = state.actionFeedback ?: state.errorMessage?.takeIf { state.items.isNotEmpty() || showsGatedWall },
            isError = state.actionFeedback == null && state.errorMessage != null,
        )
        // AC-7 (A20): the Undo bar overlays the content like a snackbar, so the grid or list never shifts under a
        // reaching thumb; while it shows, the lists reserve room below their last row so it never hides one.
        val contentBottomInset = if (state.showsUndoBar) ActivityUndoBarReservedHeight else 0.dp
        // A22: pull to refresh, as on the Grid (the header icon stays for web and desktop). An explicit reload: the deep
        // refetch, then mark the tab seen (AC-2).
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            GridPullToRefresh(
                refreshing = state.isPullRefreshing,
                onRefresh = onPullRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    state.isLoading && state.items.isEmpty() && !showsGatedWall -> {
                        // Match the loading shape to the selected tab: FOMO tabs render the Grid's 3-up
                        // cards, the Requests tab renders a list, so the skeleton dissolves into the content.
                        if (state.selectedTab.isFomoGridTab()) {
                            PynapliGridSkeleton(
                                columns = 3,
                                rows = 4,
                                modifier = Modifier.fillMaxSize(),
                                tileAspectRatio = 1f,
                                tileShape = PynapliShape.SmallShape,
                                gap = 4.dp,
                                contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 16.dp),
                            )
                        } else {
                            PynapliListSkeleton(modifier = Modifier.fillMaxSize())
                        }
                    }

                    state.errorMessage != null && state.items.isEmpty() && !showsGatedWall -> {
                        PullableFill { fill ->
                            PynapliErrorState(
                                title = "Couldn't load activity",
                                message = state.errorMessage,
                                onRetry = onRefresh,
                                modifier = fill,
                            )
                        }
                    }

                    state.items.isEmpty() && !showsGatedWall ->
                        PullableFill { fill ->
                            EmptyActivityState(
                                label = state.selectedTab.emptyLabel(),
                                modifier = fill,
                            )
                        }

                    state.selectedTab.isFomoGridTab() -> {
                        ActivityFomoGrid(
                            items = state.items,
                            hasGated = state.hasGated,
                            upsellCopy = state.upsellCopy,
                            nextCursor = state.nextCursor,
                            isLoadingMore = state.isLoadingMore,
                            distanceUnit = distanceUnit,
                            nowMillis = nowMillis,
                            onTileClick = onOpenProfile,
                            onOpenStore = onOpenStore,
                            onLoadMore = onLoadMore,
                            bottomInset = contentBottomInset,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    else -> {
                        // Requests: never gated (AC-2 A1), so no wall here.
                        var revealed by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { revealed = true }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = contentBottomInset),
                        ) {
                            itemsIndexed(
                                items = state.items,
                                key = { _, item -> item.eventId },
                            ) { index, item ->
                                ActivityRow(
                                    item = item,
                                    pendingAction = item.eventId in state.pendingAlbumActionEventIds,
                                    distanceUnit = distanceUnit,
                                    onAlbumRequestDecision = onAlbumRequestDecision,
                                    onOpenMatch = onOpenMatch,
                                    onOpenPartnerChatInvite = onOpenPartnerChatInvite,
                                    onOpenPsync = onOpenPsync,
                                    onOpenTonight = onOpenTonight,
                                    onLikeBack = onLikeBack,
                                    likedBackEventIds = likedBackEventIds,
                                    onRemoveEvent = onRemoveEvent,
                                    onOpenProfile = onOpenProfile,
                                    nowMillis = nowMillis,
                                    modifier = Modifier.pynapliEntrance(visible = revealed, index = index),
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                            }
                            if (state.nextCursor != null) {
                                item(key = "activity-load-more") {
                                    ActivityLoadMoreRow(
                                        loading = state.isLoadingMore,
                                        onLoadMore = onLoadMore,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (state.showsUndoBar) {
                ActivityUndoBar(
                    onUndo = onUndoRemoval,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                )
            }
        }
    }
}

/**
 * A22: a pull reaches the pull-to-refresh only through a scrollable child, so a message that fills the tab (empty,
 * error) sits in a scroll container exactly its own height: nothing scrolls, but a pull on an empty tab reloads it.
 * [content] gets the modifier that fills the tab.
 */
@Composable
private fun PullableFill(content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val tabHeight = maxHeight
        Box(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            content(Modifier.fillMaxWidth().height(tabHeight))
        }
    }
}
