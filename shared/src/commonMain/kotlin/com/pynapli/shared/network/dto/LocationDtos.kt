package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

// A location write. Current clients send the fix already snapped to its 0.01-degree cell
// (LocationCell) and no accuracy; the server snaps again and never stores a precise point or an
// accuracy figure whatever an older client sends. `accuracyMeters` stays on the wire for those
// clients and is validated, then discarded.
@Serializable
data class UpdateCurrentLocationRequestDto(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Int? = null,
    val source: String,
    val city: String? = null,
    val region: String? = null,
    val country: String? = null,
)

// Acknowledgement of a location write. Carries no coordinates or location bucket of any kind:
// current location is write-only from the client's side (never echoed back, L-40).
// `accuracyMeters` is always null now (no accuracy figure is stored); kept for wire compatibility.
@Serializable
data class CurrentLocationDto(
    val updatedAt: String,
    val accuracyMeters: Int? = null,
    val source: String,
    val city: String? = null,
    val region: String? = null,
    val country: String? = null,
)

// Passport/travel mode (DATA_MODEL_SPEC L286-301, SWIPE_IMPLEMENTATION_SPEC L339-354).
// One active travel location per user; setting a new one supersedes the prior
// active row. Latitude/longitude are mandatory because all discovery queries are
// PostGIS-spatial — the city/region/country labels are display metadata only.
@Serializable
data class SetTravelLocationRequestDto(
    val latitude: Double,
    val longitude: Double,
    val city: String,
    val region: String? = null,
    val country: String? = null,
)

@Serializable
data class TravelLocationDto(
    val city: String,
    val region: String? = null,
    val country: String? = null,
    val latitude: Double,
    val longitude: Double,
    val activeFrom: String,
    val activeUntil: String? = null,
    val status: String,
)

/**
 * G3-C "Browse a city" (every plan, Grindr Explore parity): a viewer-only search centre. Start it with
 * POST /v1/location/browse (same body as Travel mode: a place from the travel search) and send
 * [browseToken] on Grid and Swipe requests. Browsing never writes Travel mode, never moves the viewer
 * and never shows them at the destination. [expiresAt] is when the token stops working; the client
 * falls back to nearby then. The labels are the picked place's, for the "Browsing <place>" banner.
 */
@Serializable
data class BrowseLocationDto(
    val browseToken: String,
    val city: String,
    val region: String? = null,
    val country: String? = null,
    val expiresAt: String,
)

/** Plan Travel mode ahead: it switches on at local midnight on [startsOn] and off after [endsOn]. */
@Serializable
data class PlanTravelTripRequestDto(
    val latitude: Double,
    val longitude: Double,
    val city: String,
    val region: String? = null,
    val country: String? = null,
    val startsOn: String, // yyyy-MM-dd
    val endsOn: String, // yyyy-MM-dd, inclusive
    val timezone: String, // the planner's IANA zone, e.g. "America/Toronto"
    // Opt-in: people near the destination may see "Visiting 14-17 Nov" before the trip starts.
    val announce: Boolean = false,
)

@Serializable
data class TravelTripDto(
    val tripId: String,
    val city: String,
    val region: String? = null,
    val country: String? = null,
    val startsOn: String,
    val endsOn: String,
    val status: String, // planned | active
    val announce: Boolean = false,
)

@Serializable
data class TravelTripsDto(
    val trips: List<TravelTripDto>,
)

object TravelLocationStatus {
    const val ACTIVE = "active"
    const val CLEARED = "cleared"
    const val EXPIRED = "expired"
}

// Travel-mode type-ahead search: free-text city or ZIP/postal query resolved
// server-side against the packaged place directory. The picked item's fields
// feed SetTravelLocationRequestDto verbatim.
@Serializable
data class TravelPlaceDto(
    val displayName: String,
    val city: String,
    val region: String? = null,
    val country: String? = null,
    val latitude: Double,
    val longitude: Double,
)

@Serializable
data class TravelPlaceSearchResponseDto(
    val items: List<TravelPlaceDto>,
)

/**
 * G3-F "Pick a destination on a live map": one suggestion from POST /v1/places/search (the server's
 * place search, whatever provider backs it; today the GeoNames travel directory). [primaryText] is
 * what to list first (a city, or a postal code); [secondaryText] the region and country. When the
 * server already knows the point, [place] carries it, snapped to its ~1 km cell; otherwise resolve
 * [placeId] with POST /v1/places/resolve. Shown to this viewer only, never stored.
 */
@Serializable
data class PlaceSuggestionDto(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String? = null,
    val place: TravelPlaceDto? = null,
)

/**
 * Body of POST /v1/places/search. In the body, not the URL, so a typed venue or address never lands
 * in proxy, load-balancer or CDN request logs. [sessionToken]: a fresh random UUID per search, or null.
 */
@Serializable
data class PlaceSearchRequestDto(
    val query: String,
    val sessionToken: String? = null,
)

/** Body of POST /v1/places/resolve (a directory id carries coordinates, so it stays out of URLs too). */
@Serializable
data class PlaceResolveRequestDto(
    val placeId: String,
    val sessionToken: String? = null,
)

/** Suggestions for one query; [attribution] is the data licence text the client must show with them. */
@Serializable
data class PlaceSuggestionsDto(
    val items: List<PlaceSuggestionDto>,
    val attribution: String? = null,
)
