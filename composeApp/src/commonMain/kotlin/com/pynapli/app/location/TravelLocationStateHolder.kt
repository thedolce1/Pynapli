package com.pynapli.app.location

import androidx.compose.runtime.Immutable
import com.pynapli.app.conversation.newMessageIdempotencyKey
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.location.snapToLocationCell
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.BrowseLocationDto
import com.pynapli.shared.network.dto.PlaceSuggestionDto
import com.pynapli.shared.network.dto.PlaceSuggestionsDto
import com.pynapli.shared.network.dto.PlanTravelTripRequestDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import com.pynapli.shared.network.dto.TravelLocationDto
import com.pynapli.shared.network.dto.TravelPlaceDto
import com.pynapli.shared.network.dto.TravelPlaceSearchResponseDto
import com.pynapli.shared.network.dto.TravelTripDto
import com.pynapli.shared.network.dto.TravelTripsDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Client-side store for passport/travel mode (SWIPE_IMPLEMENTATION_SPEC L339-354).
 * `load()` reads the server's view of the current active travel row (null = local
 * mode). The destination picker is free-text (founder UX decision 2026-06-09):
 * `updateSearchQuery` + `runSearch` resolve a typed city name or ZIP/postal code
 * against the server's place directory, and `setActive(place)` activates a picked
 * result. Free/Social-tier users see `ENTITLEMENT_REQUIRED` for Travel mode and the sheet shows a
 * paywall hint above the picker.
 *
 * G3-C "Browse a city" (every plan): [startBrowse] gets a sealed browse token for a picked place.
 * The Grid and Swipe send it on every request ([browseToken]) and are ranked from that city for this
 * viewer only; nothing about the viewer moves and nobody there sees them. [stopBrowsing] goes back to
 * nearby; Travel mode replaces a browse. The holder keeps the token in memory; a queued swipe keeps
 * the token of the deck it came from, so the persisted swipe queue may hold one until it expires (12 h).
 */
class TravelLocationStateHolder(
    private val repository: TravelLocationRepository,
    /**
     * Travel mode moves both the Grid and the Swipe deck, whichever screen switched it. Called after
     * every change that moves the viewer's effective place (on, off, a trip starting today, a running
     * trip cancelled); the graph wires it to mark both stale.
     */
    private val onTravelChanged: () -> Unit = {},
    /** A fresh random UUID per place-search session; never derived from the account. */
    private val sessionTokenFactory: () -> String = { newMessageIdempotencyKey() },
) {
    private val _state = MutableStateFlow(TravelLocationUiState())
    val state: StateFlow<TravelLocationUiState> = _state.asStateFlow()

    /** Bumped by [reset]; a [load] that started before it belongs to the account that signed out. */
    private var epoch = 0

    /** G3-F: false once the place search failed; the directory Travel search answers instead. */
    private var mapSearchAvailable = true

    /** The current place-search session token; a pick ends it. */
    private var searchSession: String? = null

    /**
     * Signed out: forget this account's Travel state (current city, search, trips), so the next
     * account on the device never sees it, nor has its Grid's travel key compared against it.
     */
    fun reset() {
        epoch += 1
        mapSearchAvailable = true
        searchSession = null
        _state.value = TravelLocationUiState()
    }

    suspend fun load() {
        _state.update { it.copy(isLoading = true, errorCode = null, errorMessage = null) }
        val startedEpoch = epoch
        val result = repository.getCurrent()
        if (startedEpoch != epoch) return
        when (result) {
            is AppResult.Success ->
                _state.update {
                    it.copy(isLoading = false, current = result.value)
                }
            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorCode = result.error.code,
                        errorMessage = result.error.message,
                    )
                }
        }
    }

    /** Updates the picker query immediately; the caller debounces before [runSearch]. */
    fun updateSearchQuery(query: String) {
        _state.update {
            it.copy(
                searchQuery = query,
                searchResults = if (query.isBlank()) emptyList() else it.searchResults,
                suggestions = if (query.isBlank()) emptyList() else it.suggestions,
            )
        }
    }

    suspend fun runSearch() {
        val query = _state.value.searchQuery.trim()
        if (query.length < MIN_SEARCH_QUERY_LENGTH) {
            _state.update { it.copy(searchResults = emptyList(), suggestions = emptyList(), isSearching = false) }
            return
        }
        _state.update { it.copy(isSearching = true) }
        // G3-F: the provider-neutral place search first; any failure (an older server, a limit) falls
        // back to the directory Travel search for the rest of this sign-in.
        if (mapSearchAvailable) {
            val session = searchSession ?: sessionTokenFactory().also { searchSession = it }
            when (val mapResult = repository.searchMapPlaces(query, session)) {
                is AppResult.Success -> {
                    _state.update { current ->
                        if (current.searchQuery.trim() == query) {
                            current.copy(
                                isSearching = false,
                                suggestions = mapResult.value.items,
                                suggestionAttribution = mapResult.value.attribution,
                                searchResults = emptyList(),
                            )
                        } else {
                            current.copy(isSearching = false)
                        }
                    }
                    return
                }
                is AppResult.Failure -> mapSearchAvailable = false
            }
        }
        when (val result = repository.searchPlaces(query)) {
            is AppResult.Success ->
                _state.update { current ->
                    // Drop stale responses: only apply if the query hasn't moved on.
                    if (current.searchQuery.trim() == query) {
                        current.copy(isSearching = false, searchResults = result.value.items)
                    } else {
                        current.copy(isSearching = false)
                    }
                }
            is AppResult.Failure ->
                // A failed lookup keeps the sheet quiet (no banner) — the user just
                // sees no suggestions; retyping retries naturally.
                _state.update { it.copy(isSearching = false, searchResults = emptyList()) }
        }
    }

    /** The live browse token, sent on Grid and Swipe requests; null when showing nearby. */
    val browseToken: String? get() = _state.value.browse?.browseToken

    /** G3-C: browse [place] on every plan; true when the Grid and deck now show it. */
    suspend fun startBrowse(place: TravelPlaceDto): Boolean {
        _state.update { it.copy(isSaving = true, errorCode = null, errorMessage = null) }
        val startedEpoch = epoch
        val request =
            SetTravelLocationRequestDto(
                latitude = place.latitude,
                longitude = place.longitude,
                city = place.city,
                region = place.region,
                country = place.country,
            )
        val result = repository.startBrowse(request)
        if (startedEpoch != epoch) return false
        return when (result) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(
                        isSaving = false,
                        browse = result.value,
                        selectedPlace = null,
                        searchQuery = "",
                        searchResults = emptyList(),
                        suggestions = emptyList(),
                    )
                }
                onTravelChanged()
                true
            }
            is AppResult.Failure -> {
                _state.update {
                    val bannerHandled = result.error.code in BANNER_CODES
                    it.copy(isSaving = false, errorCode = result.error.code, errorMessage = if (bannerHandled) null else result.error.message)
                }
                false
            }
        }
    }

    /** "Back to nearby": ends the browse; the Grid and deck reload where the viewer is. */
    fun stopBrowsing() {
        if (_state.value.browse == null) return
        _state.update { it.copy(browse = null) }
        onTravelChanged()
    }

    /**
     * The server refused the browse token (`INVALID_BROWSE_TOKEN`: it expired, or belongs to another
     * account): fall back to nearby, quietly, the same way as [stopBrowsing].
     */
    fun onBrowseTokenRejected() = stopBrowsing()

    /** Returns true when the trip is on; on failure the sheet stays open and says why. */
    suspend fun setActive(place: TravelPlaceDto): Boolean {
        _state.update { it.copy(isSaving = true, errorCode = null, errorMessage = null) }
        val request =
            SetTravelLocationRequestDto(
                latitude = place.latitude,
                longitude = place.longitude,
                city = place.city,
                region = place.region,
                country = place.country,
            )
        return when (val result = repository.setActive(request)) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(
                        isSaving = false,
                        current = result.value,
                        // Travel mode puts the viewer there for real: it replaces a browse.
                        browse = null,
                        searchQuery = "",
                        searchResults = emptyList(),
                        suggestions = emptyList(),
                    )
                }
                onTravelChanged()
                true
            }
            is AppResult.Failure -> {
                _state.update {
                    val bannerHandled = result.error.code in BANNER_CODES
                    it.copy(
                        isSaving = false,
                        errorCode = result.error.code,
                        // Verify and paywall cases get their own banner, not a raw error line.
                        errorMessage = if (bannerHandled) null else result.error.message,
                    )
                }
                false
            }
        }
    }

    /** Upcoming and running planned trips (Select); a refusal just leaves the list empty. */
    suspend fun loadTrips() {
        val result = repository.listTrips()
        if (result is AppResult.Success) _state.update { it.copy(trips = result.value.trips) }
    }

    /** Picked a place: the sheet asks "Go now" or "Plan dates" before anything switches. */
    fun selectPlace(place: TravelPlaceDto?) {
        // A pick ends the search session (a provider that bills by session counts it as one).
        if (place != null) searchSession = null
        _state.update { it.copy(selectedPlace = place, pinMoved = false, errorCode = null, errorMessage = null) }
    }

    /**
     * G3-F: picked a suggestion from the place search. One that already carries its point is selected
     * at once; one that doesn't (a provider returning ids only) is resolved first. Either way the pin
     * starts on the result, so the screen-reader path needs no map.
     */
    suspend fun selectSuggestion(suggestion: PlaceSuggestionDto) {
        suggestion.place?.let { place ->
            selectPlace(place)
            return
        }
        val session = searchSession ?: sessionTokenFactory()
        _state.update { it.copy(isSaving = true, errorCode = null, errorMessage = null) }
        val startedEpoch = epoch
        val result = repository.resolveMapPlace(suggestion.placeId, session)
        if (startedEpoch != epoch) return
        when (result) {
            is AppResult.Success -> {
                _state.update { it.copy(isSaving = false) }
                selectPlace(result.value)
            }
            is AppResult.Failure ->
                _state.update { it.copy(isSaving = false, errorCode = result.error.code, errorMessage = result.error.message) }
        }
    }

    /**
     * G3-F: the map pin came to rest at [latitude], [longitude] (already its cell centre). Moves the
     * selected place's point only; the labels stay the search result's until the server names the
     * destination from its own directory when it is browsed or switched on.
     */
    fun movePin(
        latitude: Double,
        longitude: Double,
    ) {
        val snapped = snapToLocationCell(latitude, longitude)
        _state.update { current ->
            val selected = current.selectedPlace ?: return@update current
            if (selected.latitude == snapped.latitude && selected.longitude == snapped.longitude) return@update current
            current.copy(
                selectedPlace = selected.copy(latitude = snapped.latitude, longitude = snapped.longitude),
                pinMoved = true,
            )
        }
    }

    /** Plans a trip to the selected place; true when it's saved (and on now, if it starts today). */
    suspend fun planTrip(
        place: TravelPlaceDto,
        startsOn: String,
        endsOn: String,
        timezone: String,
        announce: Boolean = false,
    ): Boolean {
        _state.update { it.copy(isSaving = true, errorCode = null, errorMessage = null) }
        val request =
            PlanTravelTripRequestDto(
                latitude = place.latitude,
                longitude = place.longitude,
                city = place.city,
                region = place.region,
                country = place.country,
                startsOn = startsOn,
                endsOn = endsOn,
                timezone = timezone,
                announce = announce,
            )
        return when (val result = repository.planTrip(request)) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(isSaving = false, selectedPlace = null, searchQuery = "", searchResults = emptyList(), suggestions = emptyList())
                }
                loadTrips()
                // A trip that starts today is already on: show it as the current destination.
                if (result.value.status == "active") {
                    load()
                    onTravelChanged()
                }
                true
            }
            is AppResult.Failure -> {
                _state.update {
                    val bannerHandled = result.error.code in BANNER_CODES
                    it.copy(isSaving = false, errorCode = result.error.code, errorMessage = if (bannerHandled) null else result.error.message)
                }
                false
            }
        }
    }

    suspend fun cancelTrip(tripId: String) {
        when (val result = repository.cancelTrip(tripId)) {
            is AppResult.Success -> {
                val wasRunning = _state.value.trips.any { it.tripId == tripId && it.status == "active" }
                _state.update { current -> current.copy(trips = current.trips.filterNot { it.tripId == tripId }) }
                if (wasRunning) {
                    load()
                    onTravelChanged()
                }
            }
            is AppResult.Failure -> _state.update { it.copy(errorMessage = result.error.message) }
        }
    }

    suspend fun clear() {
        _state.update { it.copy(isSaving = true, errorCode = null, errorMessage = null) }
        when (val result = repository.clear()) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(isSaving = false, current = null)
                }
                onTravelChanged()
            }
            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        isSaving = false,
                        errorCode = result.error.code,
                        errorMessage = result.error.message,
                    )
                }
        }
    }

    fun consumeError() {
        _state.update { it.copy(errorCode = null, errorMessage = null) }
    }

    companion object {
        /** Mirrors TravelPlaceSearchService.MIN_QUERY_LENGTH — saves a round-trip below it. */
        const val MIN_SEARCH_QUERY_LENGTH = 2
    }
}

@Immutable
data class TravelLocationUiState(
    val current: TravelLocationDto? = null,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<TravelPlaceDto> = emptyList(),
    val isSearching: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    // Planned trips (upcoming and running) and the place picked but not yet confirmed.
    val trips: List<TravelTripDto> = emptyList(),
    val selectedPlace: TravelPlaceDto? = null,
    // G3-C "Browse a city": the destination being browsed (viewer-only), or null for nearby.
    val browse: BrowseLocationDto? = null,
    // G3-F: results of the provider-neutral place search (empty when the directory search answered),
    // the licence line to show with them, and whether the pin was moved off the picked result.
    val suggestions: List<PlaceSuggestionDto> = emptyList(),
    val suggestionAttribution: String? = null,
    val pinMoved: Boolean = false,
) {
    // Free has no Travel; Social's monthly preview is used up. Both lead to the Select paywall.
    val entitlementRequired: Boolean get() = errorCode == "ENTITLEMENT_REQUIRED" || previewUsed
    val previewUsed: Boolean get() = errorCode == "TRAVEL_PREVIEW_RATE_LIMITED"
    val ageVerificationRequired: Boolean get() = errorCode == "AGE_VERIFICATION_REQUIRED"
    val isActive: Boolean get() = current != null
    val isBrowsing: Boolean get() = browse != null

    /** The header pill's place: the browsed city, else the Travel city, else null (nearby). */
    val discoveryPlaceLabel: String? get() = browse?.city ?: current?.city
}

interface TravelLocationRepository {
    suspend fun getCurrent(): AppResult<TravelLocationDto?>

    suspend fun setActive(request: SetTravelLocationRequestDto): AppResult<TravelLocationDto>

    suspend fun clear(): AppResult<Unit>

    suspend fun searchPlaces(query: String): AppResult<TravelPlaceSearchResponseDto>

    suspend fun listTrips(): AppResult<TravelTripsDto> = AppResult.Success(TravelTripsDto(emptyList()))

    suspend fun planTrip(request: PlanTravelTripRequestDto): AppResult<TravelTripDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError("NOT_SUPPORTED", "Not available."),
        )

    suspend fun cancelTrip(tripId: String): AppResult<Unit> = AppResult.Success(Unit)

    suspend fun startBrowse(request: SetTravelLocationRequestDto): AppResult<BrowseLocationDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError("NOT_SUPPORTED", "Not available."),
        )

    /** G3-F place search (POST /v1/places/search); NOT_SUPPORTED keeps the directory Travel search. */
    suspend fun searchMapPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<PlaceSuggestionsDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError("NOT_SUPPORTED", "Not available."),
        )

    /** G3-F: a suggestion that came without a point (POST /v1/places/resolve). */
    suspend fun resolveMapPlace(
        placeId: String,
        sessionToken: String,
    ): AppResult<TravelPlaceDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError("NOT_SUPPORTED", "Not available."),
        )
}

class ApiTravelLocationRepository(
    private val apiClient: PynapliApiClient,
) : TravelLocationRepository {
    override suspend fun getCurrent(): AppResult<TravelLocationDto?> = apiClient.getTravelLocation()

    override suspend fun setActive(request: SetTravelLocationRequestDto): AppResult<TravelLocationDto> = apiClient.setTravelLocation(request)

    override suspend fun clear(): AppResult<Unit> = apiClient.clearTravelLocation()

    override suspend fun searchPlaces(query: String): AppResult<TravelPlaceSearchResponseDto> = apiClient.searchTravelPlaces(query)

    override suspend fun listTrips(): AppResult<TravelTripsDto> = apiClient.listTravelTrips()

    override suspend fun planTrip(request: PlanTravelTripRequestDto): AppResult<TravelTripDto> = apiClient.planTravelTrip(request)

    override suspend fun cancelTrip(tripId: String): AppResult<Unit> = apiClient.cancelTravelTrip(tripId)

    override suspend fun startBrowse(request: SetTravelLocationRequestDto): AppResult<BrowseLocationDto> = apiClient.startBrowse(request)

    override suspend fun searchMapPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<PlaceSuggestionsDto> = apiClient.searchMapPlaces(query, sessionToken)

    override suspend fun resolveMapPlace(
        placeId: String,
        sessionToken: String,
    ): AppResult<TravelPlaceDto> = apiClient.resolveMapPlace(placeId, sessionToken)
}

private val BANNER_CODES = setOf("AGE_VERIFICATION_REQUIRED", "ENTITLEMENT_REQUIRED", "TRAVEL_PREVIEW_RATE_LIMITED")
