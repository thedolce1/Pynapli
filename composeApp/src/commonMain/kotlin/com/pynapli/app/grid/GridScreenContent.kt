package com.pynapli.app.grid

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.pynapli.app.design.PynapliWindowSizeClass
import com.pynapli.app.design.currentPynapliWindowSizeClass
import com.pynapli.app.location.LocationUiState
import com.pynapli.shared.network.dto.GridCountResponseDto

@Composable
internal fun GridScreenContent(
    state: GridUiState,
    savedFiltersState: SavedGridFiltersUiState,
    tonightSessionActive: Boolean,
    lifestyleFiltersAllowed: Boolean,
    locationState: LocationUiState,
    profileImageUrl: String?,
    distanceUnit: String,
    gridState: LazyGridState,
    onQuickFilterToggled: (QuickFilterId) -> Unit,
    onApplyFilters: (GridFilters) -> Unit,
    onClearAllFilters: () -> Unit,
    onSavePreset: (String, GridFilters) -> Unit,
    onDeleteSavedPreset: (String) -> Unit,
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
    onProfileSelected: (GridProfileCardUi) -> Unit,
    onUseCurrentLocation: () -> Unit,
    onProfileIconClick: () -> Unit,
    onOpenStore: () -> Unit,
    onOpenAgeVerification: () -> Unit = {},
    onOpenTonight: () -> Unit = {},
    modifier: Modifier = Modifier,
    // Travel mode destination when it is on. The Grid is showing that city, not where the viewer is.
    travelCityName: String? = null,
    onTurnOffTravel: () -> Unit = {},
    // G3-C: [travelCityName] is a browsed city (viewer-only), not Travel mode.
    browsingCity: Boolean = false,
    // Favorites view; null hides the Favorites chip.
    favoritesState: FavoritesUiState? = null,
    favoritesGridState: LazyGridState? = null,
    onShowNearby: () -> Unit = {},
    onShowFavorites: () -> Unit = {},
    onRefreshFavorites: () -> Unit = {},
    onLoadMoreFavorites: () -> Unit = {},
    // The "N new nearby" pill: apply the held-back order and return to the top.
    onShowNewNearby: () -> Unit = {},
    // The location pill opens Travel mode; null leaves it a plain label.
    onOpenTravel: (() -> Unit)? = null,
    // Section 3: the boundary banner opens the plans sheet on the server's unlockTier.
    onOpenUnlockStore: (unlockTier: String?) -> Unit = { onOpenStore() },
    // Plan G2-4: the filter sheet's "Show N people" for a draft; a null answer leaves the button "Apply".
    countFor: suspend (GridFilters) -> GridCountResponseDto? = { null },
    // G3-B: the header's Boost control; null hides it.
    boostControl: (@Composable () -> Unit)? = null,
) {
    var sheetVisible by remember { mutableStateOf(false) }
    val showingFavorites = favoritesState?.showing == true && favoritesGridState != null

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        val sizeClass = currentPynapliWindowSizeClass()
        GridHeader(
            locationLabel = state.locationLabel,
            profileImageUrl = profileImageUrl,
            onProfileIconClick = onProfileIconClick,
            onOpenTonight = onOpenTonight,
            onRefresh =
                when {
                    sizeClass == PynapliWindowSizeClass.Compact -> null
                    showingFavorites -> onRefreshFavorites
                    else -> onRefresh
                },
            travelCityName = travelCityName,
            onOpenTravel = onOpenTravel,
            boostControl = boostControl,
        )
        // One chip row for both views. Favorites is a view switch; a filter chip tapped while
        // Favorites shows goes back to Nearby, since the filters describe Nearby only.
        QuickFilterRow(
            filters = state.filters,
            onToggled = { id ->
                if (showingFavorites) onShowNearby()
                onQuickFilterToggled(id)
            },
            onOpenSheet = { sheetVisible = true },
            showingFavorites = if (favoritesState != null) showingFavorites else null,
            onToggleFavorites = { if (showingFavorites) onShowNearby() else onShowFavorites() },
        )
        if (showingFavorites && favoritesState != null && favoritesGridState != null) {
            // The Grid's filters, paywall and context strip describe Nearby; Favorites is its own list.
            FavoritesBody(
                state = favoritesState,
                distanceUnit = distanceUnit,
                gridState = favoritesGridState,
                onProfileSelected = onProfileSelected,
                onRefresh = onRefreshFavorites,
                onLoadMore = onLoadMoreFavorites,
                modifier = Modifier.weight(1f),
            )
        } else {
            NearbyGridSections(
                state = state,
                locationState = locationState,
                distanceUnit = distanceUnit,
                gridState = gridState,
                travelCityName = travelCityName,
                onTurnOffTravel = onTurnOffTravel,
                browsingCity = browsingCity,
                onOpenStore = onOpenStore,
                onOpenAgeVerification = onOpenAgeVerification,
                onRefresh = onRefresh,
                onProfileSelected = onProfileSelected,
                onLoadMore = onLoadMore,
                onUseCurrentLocation = onUseCurrentLocation,
                onClearAllFilters = onClearAllFilters,
                onShowNewNearby = onShowNewNearby,
                onOpenUnlockStore = onOpenUnlockStore,
            )
        }
    }

    if (sheetVisible) {
        GridFiltersSheet(
            initial = state.filters,
            savedState = savedFiltersState,
            tonightSessionActive = tonightSessionActive,
            lifestyleFiltersAllowed = lifestyleFiltersAllowed,
            countFor = countFor,
            onDismiss = { sheetVisible = false },
            onApply = { applied ->
                sheetVisible = false
                changeNearbyFilters(showingFavorites, onShowNearby) { onApplyFilters(applied) }
            },
            onClearAll = {
                sheetVisible = false
                changeNearbyFilters(showingFavorites, onShowNearby) { onClearAllFilters() }
            },
            onSavePreset = onSavePreset,
            onApplySavedPreset = { dto ->
                sheetVisible = false
                val filters = GridFilters.fromGridQueryRequest(dto.payload)
                changeNearbyFilters(showingFavorites, onShowNearby) {
                    onApplyFilters(if (lifestyleFiltersAllowed) filters else filters.copy(lifestyleTags = emptySet()))
                }
            },
            onDeleteSavedPreset = onDeleteSavedPreset,
            onOpenTonight = {
                sheetVisible = false
                onOpenTonight()
            },
        )
    }
}

/**
 * Every filter change from the sheet (Apply, Clear all, a saved preset), like a quick chip, goes back
 * to Nearby first: the filters describe Nearby only, so staying on Favorites would hide the change.
 */
internal inline fun changeNearbyFilters(
    showingFavorites: Boolean,
    onShowNearby: () -> Unit,
    change: () -> Unit,
) {
    if (showingFavorites) onShowNearby()
    change()
}

/** The Nearby view: travel and plan rows, and the ranked Grid (the chip row sits above both views). */
@Composable
private fun ColumnScope.NearbyGridSections(
    state: GridUiState,
    locationState: LocationUiState,
    distanceUnit: String,
    gridState: LazyGridState,
    travelCityName: String?,
    onTurnOffTravel: () -> Unit,
    browsingCity: Boolean,
    onOpenStore: () -> Unit,
    onOpenAgeVerification: () -> Unit,
    onRefresh: () -> Unit,
    onProfileSelected: (GridProfileCardUi) -> Unit,
    onLoadMore: () -> Unit,
    onUseCurrentLocation: () -> Unit,
    onClearAllFilters: () -> Unit,
    onShowNewNearby: () -> Unit,
    onOpenUnlockStore: (unlockTier: String?) -> Unit,
) {
    // Without this, someone who forgot Travel mode was on sees another city's people and
    // distances with nothing on the Grid saying why (the Swipe header already shows it).
    travelCityName?.let { city ->
        GridTravelRow(city = city, onTurnOff = onTurnOffTravel, browsing = browsingCity)
    }
    if (state.cards.isNotEmpty()) {
        GridContextStrip(
            cards = state.cards,
            distanceUnit = distanceUnit,
            widened = state.widened,
            widenedRadiusMeters = state.widenedRadiusMeters,
            contactReachMeters = state.contactReachMeters,
        )
    }
    state.paywallMessage?.let { message ->
        GridPaywallRow(
            message = message,
            onOpenStore = onOpenStore,
            upgradeTier = state.paywallUpgradeTier,
        )
    }
    state.verificationMessage?.let { message ->
        GridVerificationRow(
            message = message,
            onOpenAgeVerification = onOpenAgeVerification,
        )
    }
    GridPullToRefresh(
        // Show the indicator for an explicit refresh, but not for the very first cold load
        // (which renders the body's own centered spinner) or background quiet refreshes.
        refreshing = state.isRefreshing && state.cards.isNotEmpty(),
        onRefresh = onRefresh,
        modifier = Modifier.weight(1f),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            GridBody(
                state = state,
                locationState = locationState,
                distanceUnit = distanceUnit,
                gridState = gridState,
                onProfileSelected = onProfileSelected,
                onLoadMore = onLoadMore,
                onUseCurrentLocation = onUseCurrentLocation,
                onRetry = onRefresh,
                onClearFilters = onClearAllFilters,
                modifier = Modifier.fillMaxSize(),
                onOpenUnlockStore = onOpenUnlockStore,
                elsewhereCity = travelCityName,
            )
            // Floats over the cards; they never move until it is tapped (or the Grid is refreshed).
            GridNewNearbyPill(
                count = state.newNearbyCount,
                movedOrderReady = state.movedOrderReady,
                onClick = onShowNewNearby,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}
