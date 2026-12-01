package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

/**
 * Tonight venue directory (PLAYING_TONIGHT_SPEC "Venue check-in (T4)", T4a). Venues are public
 * business data (OpenStreetMap swinger clubs after admin review, plus admin-added venues). These DTOs
 * never carry a member's location, a check-in, a count or a roster. Every request is a POST body so
 * nothing lands in URLs or request logs.
 */
object TonightVenueKinds {
    const val SWINGER_CLUB = "swinger_club"
    const val LIFESTYLE_BAR = "lifestyle_bar"
    const val SAUNA_CLUB = "sauna_club"
    const val NIGHTCLUB = "nightclub"
    const val PARTY_VENUE = "party_venue"

    val ALL: List<String> = listOf(SWINGER_CLUB, LIFESTYLE_BAR, SAUNA_CLUB, NIGHTCLUB, PARTY_VENUE)

    /** Kinds a member may suggest: never a plain nightclub (founder 2026-11-30). */
    val MEMBER_SUGGESTIBLE: List<String> = listOf(SWINGER_CLUB, LIFESTYLE_BAR, SAUNA_CLUB, PARTY_VENUE)
}

/** Body of POST /v1/tonight/venues/nearby. The radius snaps up to a Grid radius step, at most 50 km. */
@Serializable
data class TonightVenueNearbyRequestDto(
    val radiusMeters: Int? = null,
)

@Serializable
data class TonightVenueDto(
    val venueId: String,
    val name: String,
    val kind: String,
    val cityName: String? = null,
    // Coarse public distance from the viewer's own cell ("3.0 km", metric), never an exact figure.
    val distanceLabel: String? = null,
    // The same public bucket in metres, so the client can format it in the viewer's unit.
    val distanceBucketMeters: Int? = null,
)

@Serializable
data class TonightVenueNearbyResponseDto(
    val items: List<TonightVenueDto> = emptyList(),
    // The radius the server searched (after snapping).
    val radiusMeters: Int,
    // Licence attribution the client must show with the list ("(c) OpenStreetMap contributors (ODbL)").
    val attribution: String,
)

/**
 * Body of POST /v1/tonight/venues/suggest. No coordinates: [cityPlaceId] is a place search id
 * (POST /v1/places/search) of the venue's city. The server decodes this body strictly and rejects
 * any field not listed here, so a field added later needs a server that knows it first (servers ship
 * before clients send it).
 */
@Serializable
data class SuggestTonightVenueRequestDto(
    val name: String,
    val cityPlaceId: String,
    val kind: String,
    val website: String? = null,
    val osmUrl: String? = null,
    val note: String? = null,
)

@Serializable
data class SuggestTonightVenueResponseDto(
    val suggestionId: String,
    // pending until an admin decides.
    val status: String,
)

/** Body of POST /v1/tonight/venues/report-closed. */
@Serializable
data class ReportTonightVenueClosedRequestDto(
    val venueId: String,
)

/** The same answer for a first report and a repeat one. */
@Serializable
data class ReportTonightVenueClosedResponseDto(
    val received: Boolean = true,
)
