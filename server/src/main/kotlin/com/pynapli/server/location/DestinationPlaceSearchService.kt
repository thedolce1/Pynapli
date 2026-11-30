package com.pynapli.server.location

import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.shared.network.dto.PlaceSuggestionDto
import com.pynapli.shared.network.dto.PlaceSuggestionsDto
import com.pynapli.shared.network.dto.TravelPlaceDto
import java.util.UUID

/**
 * G3-F "Pick a destination on a live map" (Grindr Explore parity): the picker's search, behind
 * [PlaceSearchProvider] so the source can change without touching clients (today the packaged
 * directory, [DirectoryPlaceSearchProvider]).
 *
 * - [search] lists suggestions. When the provider already knows a suggestion's point it rides along
 *   as [PlaceSuggestionDto.place], snapped to its 0.01-degree cell; otherwise the client calls
 *   [resolve] with the id.
 * - Rate-limited per account, per hour and per day (bounds scraping now, and the bill if a paid
 *   provider is ever plugged in).
 * - The optional session token must be a UUID the client made for this search, so a provider that
 *   bills by session never sees anything derived from the account. The typed text is never logged.
 * - Places in a country the region policy blocks are left out of search and refused on resolve,
 *   as Travel mode would refuse them.
 *
 * Whatever the client then does with the point (browse, Travel mode, a planned trip) goes through
 * [TravelLocationService.validatedPlace] again, which snaps, labels and checks it independently, so
 * nothing returned here is trusted when it comes back.
 */
class DestinationPlaceSearchService(
    private val provider: PlaceSearchProvider,
    private val rateLimitService: RateLimitService? = null,
    private val regionPolicy: TravelRegionPolicy = EmptyTravelRegionPolicy,
    private val placeRepository: TravelPlaceRepository? = null,
) {
    suspend fun search(
        viewerUserId: UUID,
        queryText: String,
        sessionToken: String?,
    ): PlaceSuggestionsDto {
        val session = validSession(sessionToken)
        val query = queryText.trim()
        if (query.length > MAX_QUERY_LENGTH) throw TravelLocationException("INVALID_TRAVEL_SEARCH_QUERY")
        if (query.length < MIN_QUERY_LENGTH) return PlaceSuggestionsDto(items = emptyList(), attribution = provider.attribution)
        spend(viewerUserId, RateLimitedAction.PLACES_SEARCH, RateLimitedAction.PLACES_SEARCH_DAILY)
        val items =
            provider
                .search(query, session, RESULT_LIMIT)
                .filterNot { requirementFor(it) == TravelRegionRequirement.Blocked }
                .map { candidate ->
                    PlaceSuggestionDto(
                        placeId = candidate.placeId,
                        primaryText = candidate.name.take(MAX_TEXT_LENGTH),
                        secondaryText = candidate.secondaryText?.take(MAX_TEXT_LENGTH),
                        place = candidate.toPlaceOrNull(),
                    )
                }
        return PlaceSuggestionsDto(items = items, attribution = provider.attribution)
    }

    suspend fun resolve(
        viewerUserId: UUID,
        placeId: String?,
        sessionToken: String?,
    ): TravelPlaceDto {
        val session = validSession(sessionToken)
        val id = placeId?.trim()?.takeIf { PLACE_ID_PATTERN.matches(it) } ?: throw TravelLocationException("INVALID_PLACE_ID")
        spend(viewerUserId, RateLimitedAction.PLACES_RESOLVE, null)
        val candidate = provider.resolve(id, session) ?: throw TravelLocationException("PLACE_NOT_FOUND")
        if (requirementFor(candidate) == TravelRegionRequirement.Blocked) throw TravelLocationException("TRAVEL_REGION_UNAVAILABLE")
        return candidate.toPlaceOrNull() ?: throw TravelLocationException("PLACE_NOT_FOUND")
    }

    /** Blocked unless the place's real country is known to be allowed (fails closed under a rule). */
    private suspend fun requirementFor(candidate: PlaceCandidate): TravelRegionRequirement {
        val latitude = candidate.latitude
        val longitude = candidate.longitude
        // The policy reads where the point really is, from the directory first, as Travel mode does.
        // Only worth a directory lookup per suggestion when some rule could refuse the place.
        val countryCode =
            if (regionPolicy.restrictsAnyRegion && latitude != null && longitude != null && latitude in -90.0..90.0 && longitude in -180.0..180.0) {
                placeRepository?.nearestCountryCode(latitude, longitude) ?: candidate.countryCode
            } else {
                candidate.countryCode
            }
        if (countryCode == null && regionPolicy.restrictsAnyRegion) return TravelRegionRequirement.Blocked
        val city = candidate.locality ?: candidate.name
        return regionPolicy.requirementFor(TravelRegionRef(city, candidate.region, candidate.countryCode, countryCode))
    }

    private fun PlaceCandidate.toPlaceOrNull(): TravelPlaceDto? {
        val latitude = latitude ?: return null
        val longitude = longitude ?: return null
        if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        val cell = BrowseCenter.cellOf(latitude, longitude)
        // City-level labels only: a venue a provider found is never used as the place's label.
        val city = (locality ?: region ?: name).take(TravelLocationService.MAX_CITY_LENGTH)
        return TravelPlaceDto(
            displayName = listOfNotNull(name, secondaryText).joinToString(", ").take(MAX_TEXT_LENGTH),
            city = city,
            region = region?.take(TravelLocationService.MAX_REGION_LENGTH),
            country = countryCode,
            latitude = cell.latitude,
            longitude = cell.longitude,
        )
    }

    private suspend fun spend(
        viewerUserId: UUID,
        hourly: String,
        daily: String?,
    ) {
        val limiter = rateLimitService ?: return
        if (!limiter.check(viewerUserId, hourly).allowed) throw TravelLocationException("RATE_LIMITED")
        if (daily != null && !limiter.check(viewerUserId, daily).allowed) throw TravelLocationException("RATE_LIMITED")
    }

    /** Null when the client sent none; otherwise it must be a canonical UUID (36 characters). */
    private fun validSession(token: String?): String? {
        val trimmed = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = runCatching { UUID.fromString(trimmed) }.getOrNull()
        if (trimmed.length != SESSION_TOKEN_LENGTH || parsed == null) throw TravelLocationException("INVALID_PLACES_SESSION")
        return parsed.toString()
    }

    companion object {
        const val MIN_QUERY_LENGTH = 2
        const val MAX_QUERY_LENGTH = 80
        const val RESULT_LIMIT = 8
        private const val MAX_TEXT_LENGTH = 160
        private const val SESSION_TOKEN_LENGTH = 36

        // Provider place ids: the directory's "dir:<lat>,<lon>", or URL-safe ids from other providers.
        private val PLACE_ID_PATTERN = Regex("[A-Za-z0-9_.,:-]{1,512}")
    }
}
