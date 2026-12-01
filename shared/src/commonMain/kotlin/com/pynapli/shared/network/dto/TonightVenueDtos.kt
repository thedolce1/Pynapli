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
    // Tonight T4b: an anonymous count of checked-in members this viewer could see there, bucketed
    // ("3+", "10+", "25+"); null below 3, and always null for a viewer who isn't photo-verified.
    val crowd: String? = null,
)

/** Tonight T4b crowd buckets on [TonightVenueDto.crowd]. Nothing is ever shown below 3. */
object TonightVenueCrowdBuckets {
    const val THREE_PLUS = "3+"
    const val TEN_PLUS = "10+"
    const val TWENTY_FIVE_PLUS = "25+"

    /** The bucket for [count] visible check-ins, or null below 3. */
    fun of(count: Int): String? =
        when {
            count >= 25 -> TWENTY_FIVE_PLUS
            count >= 10 -> TEN_PLUS
            count >= 3 -> THREE_PLUS
            else -> null
        }
}

/**
 * Body of `POST /v1/tonight/venues/here` (T4b "Here now"). The answer is a `TonightFeedResponseDto`
 * with no distance, zone or bubble on any row, and the same empty body whenever the caller isn't
 * checked in (and visible) at that venue right now.
 */
@Serializable
data class TonightVenueRosterRequestDto(
    val venueId: String,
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
