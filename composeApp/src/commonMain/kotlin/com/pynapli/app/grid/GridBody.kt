package com.pynapli.app.grid

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import com.pynapli.app.design.PynapliEmptyState
import com.pynapli.app.design.PynapliErrorState
import com.pynapli.app.design.PynapliMotion
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.SearchOff
import com.pynapli.app.location.LOCATION_REQUIRED_CODE
import com.pynapli.app.location.LocationRequiredPrompt
import com.pynapli.app.location.LocationUiState
import com.pynapli.app.perf.PynapliPerfMarks

internal enum class GridPhase { Loading, LocationRequired, Error, EmptyFiltered, Empty, Content }

internal const val GRID_EMPTY_TITLE: String = "No one nearby yet"

// G3-G: the home Grid is empty only when nobody is within 500 km, so the way on is Explore (the
// location at the top), not a wider radius.
internal const val GRID_EMPTY_HOME_SUBTITLE: String =
    "No one within 500 km yet. Tap the location at the top to explore another city, or pull down to look again."
internal const val GRID_EMPTY_ELSEWHERE_SUBTITLE: String = "New people join every day. Pull down or tap Refresh to look again."

internal fun gridPhase(state: GridUiState): GridPhase =
    when {
        // Still reading the cold-start cache: the same skeleton as a first network load, as one
        // phase so the crossfade never runs skeleton-to-skeleton.
        !state.cacheChecked && state.cards.isEmpty() -> GridPhase.Loading
        state.isRefreshing && state.cards.isEmpty() -> GridPhase.Loading
        state.errorCode == LOCATION_REQUIRED_CODE && state.cards.isEmpty() -> GridPhase.LocationRequired
        state.errorMessage != null && state.cards.isEmpty() -> GridPhase.Error
        state.cards.isEmpty() && state.filters.isAnyActive -> GridPhase.EmptyFiltered
        // Nobody at all, even after the server widened to the maximum radius: say so, never a blank grid.
        state.cards.isEmpty() -> GridPhase.Empty
        else -> GridPhase.Content
    }

@Composable
internal fun GridBody(
    state: GridUiState,
    locationState: LocationUiState,
    distanceUnit: String,
    gridState: LazyGridState,
    onProfileSelected: (GridProfileCardUi) -> Unit,
    onLoadMore: () -> Unit,
    onUseCurrentLocation: () -> Unit,
    onRetry: () -> Unit,
    onClearFilters: () -> Unit,
    modifier: Modifier = Modifier,
    // The locked-card boundary banner's button: the plans sheet on the server's unlockTier.
    onOpenUnlockStore: (unlockTier: String?) -> Unit = {},
    // The city being browsed or travelled to, so an empty Grid names it rather than "nearby".
    elsewhereCity: String? = null,
) {
    // Loading dissolves into the arriving content rather than snapping; the skeleton fades out while
    // the grid fades + staggers in (see ProfileGrid). Phase is stable across profile open/close (cards
    // stay present → Content), so the crossfade never disrupts grid scroll restoration.
    Crossfade(
        targetState = gridPhase(state),
        animationSpec = PynapliMotion.standardTween(),
        label = "gridPhase",
        modifier = modifier,
    ) { phase ->
        when (phase) {
            // Also covers the cold-start cache read: the shell is already up then (a returning
            // member skips the /me wait), so a skeleton rather than a blank pane; cached cards
            // crossfade in over it like the live feed does.
            GridPhase.Loading -> {
                GridLoadingSkeleton(modifier = Modifier.fillMaxSize())
            }

            GridPhase.LocationRequired -> {
                // LOC-1: the fallback only. With the permission granted the shell heals this silently
                // (silentLocationHealAllowed), so the card is for a refusal or a fix that failed.
                LocationRequiredPrompt(locationState = locationState, onUseCurrentLocation = onUseCurrentLocation)
            }

            GridPhase.Error -> {
                PynapliErrorState(
                    title = "Couldn't load nearby profiles",
                    message = state.errorMessage,
                    onRetry = onRetry,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            GridPhase.EmptyFiltered -> {
                PynapliEmptyState(
                    icon = Icons.Filled.SearchOff,
                    title = "No one matches these filters right now.",
                    subtitle = "Try widening distance or clearing one filter.",
                    actionLabel = "Clear filters",
                    onAction = onClearFilters,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            GridPhase.Empty -> {
                // A true empty Grid: no filters, no error, and the server already widened the search
                // as far as it goes (plan G10; G3-G: 500 km for the home Grid). The client only says so,
                // honestly, and points a home Grid at Explore for anywhere farther.
                PynapliEmptyState(
                    icon = Icons.Filled.SearchOff,
                    title = elsewhereCity?.let { "No one in $it yet" } ?: GRID_EMPTY_TITLE,
                    subtitle = if (elsewhereCity == null) GRID_EMPTY_HOME_SUBTITLE else GRID_EMPTY_ELSEWHERE_SUBTITLE,
                    actionLabel = "Refresh",
                    onAction = onRetry,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            GridPhase.Content -> {
                // Time-to-first-card marker for the QA scripts (once per process, no member data).
                if (state.cards.isNotEmpty()) {
                    SideEffect { PynapliPerfMarks.markOnce(PynapliPerfMarks.FIRST_GRID_CARD) }
                }
                ProfileGrid(
                    cards = state.cards,
                    distanceUnit = distanceUnit,
                    gridState = gridState,
                    onProfileSelected = onProfileSelected,
                    onLoadMore = onLoadMore,
                    canLoadMore = state.nextCursor != null,
                    isLoadingMore = state.isLoadingMore,
                    loadMoreFailed = state.errorMessage != null,
                    modifier = Modifier,
                    lockedBannerIndex = state.lockedBannerIndex,
                    unlockTier = state.unlockTier,
                    onOpenUnlockStore = onOpenUnlockStore,
                )
            }
        }
    }
}
