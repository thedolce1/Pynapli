package com.pynapli.server.tonight.venues

import java.time.Instant
import java.util.UUID

/** Venue rules (PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). */
internal object TonightVenueRules {
    const val STATUS_PENDING_REVIEW = "pending_review"
    const val STATUS_ACTIVE = "active"
    const val STATUS_CLOSED = "closed"
    const val STATUS_REJECTED = "rejected"
    val STATUSES = setOf(STATUS_PENDING_REVIEW, STATUS_ACTIVE, STATUS_CLOSED, STATUS_REJECTED)

    const val SOURCE_OSM = "osm"
    const val SOURCE_PYNAPLI = "pynapli"

    const val SUGGESTION_PENDING = "pending"
    const val SUGGESTION_APPROVED = "approved"
    const val SUGGESTION_REJECTED = "rejected"
    val SUGGESTION_STATUSES = setOf(SUGGESTION_PENDING, SUGGESTION_APPROVED, SUGGESTION_REJECTED)

    /** Distinct closure reports that flag a venue for an admin (never hide it). */
    const val CLOSURE_FLAG_THRESHOLD = 3

    /** Nearby radius: snapped up to a Grid step, then capped here. */
    const val MAX_NEARBY_RADIUS_METERS = 50_000
    const val DEFAULT_NEARBY_RADIUS_METERS = 25_000
    const val NEARBY_LIMIT = 100

    const val MAX_VENUE_NAME_LENGTH = 120
    const val MIN_SUGGESTION_NAME_LENGTH = 2
    const val MAX_SUGGESTION_NAME_LENGTH = 80
    const val MAX_NOTE_LENGTH = 200
    const val MAX_WEBSITE_LENGTH = 300
    const val MAX_PLACE_ID_LENGTH = 64
    const val MAX_REASON_LENGTH = 500

    /** An OSM element link: https://www.openstreetmap.org/node/123 (also way/relation). */
    val OSM_URL_PATTERN = Regex("https://(www\\.)?openstreetmap\\.org/(node|way|relation)/\\d{1,15}")
    val WEBSITE_PATTERN = Regex("https?://[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(:\\d{1,5})?(/\\S*)?")

    /** Two OSM coordinates differing by less than this (about 1 cm) are the same point. */
    const val COORDINATE_EPSILON = 1e-7
}

data class TonightVenueRecord(
    val id: UUID,
    val source: String,
    val osmType: String?,
    val osmId: Long?,
    val name: String,
    val kind: String,
    val cityName: String?,
    val countryCode: String?,
    val latitude: Double,
    val longitude: Double,
    val status: String,
    val closedReportCount: Int,
    val closureFlaggedAt: Instant?,
    val osmChangedAt: Instant?,
    val osmMissingAt: Instant?,
    val reviewedByActor: String?,
    val reviewedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** One active venue in the viewer's radius; [cellDistanceMeters] is cell to cell, never shown raw. */
data class NearbyTonightVenueRow(
    val id: UUID,
    val name: String,
    val kind: String,
    val cityName: String?,
    val cellDistanceMeters: Double,
)

/** One element of the OSM dataset resource. */
data class TonightVenueDatasetRow(
    val osmType: String,
    val osmId: Long,
    val name: String,
    val latitude: Double,
    val longitude: Double,
)

data class TonightVenueUpsertSummary(
    val inserted: Int,
    val changed: Int,
    val missing: Int,
    val reappeared: Int,
)

data class NewTonightVenueSuggestion(
    val id: UUID,
    val userId: UUID,
    val name: String,
    val cityPlaceId: String,
    val cityName: String?,
    val countryCode: String?,
    val kind: String,
    val website: String?,
    val osmUrl: String?,
    val note: String?,
    val now: Instant,
)

data class TonightVenueSuggestionRecord(
    val id: UUID,
    val suggestedByUserId: UUID?,
    val name: String,
    val cityPlaceId: String,
    val cityName: String?,
    val countryCode: String?,
    val kind: String,
    val website: String?,
    val osmUrl: String?,
    val note: String?,
    val status: String,
    val createdAt: Instant,
    val decidedAt: Instant?,
    val resultingVenueId: UUID?,
)

/** An admin edit; null fields stay as they are. A new point recomputes the city unless one is given. */
data class TonightVenueEdit(
    val name: String? = null,
    val kind: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val cityName: String? = null,
    val countryCode: String? = null,
)

/** A venue an admin creates from a suggestion (active at once). */
data class NewAdminTonightVenue(
    val id: UUID,
    val name: String,
    val kind: String,
    val latitude: Double,
    val longitude: Double,
    val cityName: String?,
    val countryCode: String?,
)

/** Who decided and why; written to admin_audit_log in the same transaction as the change. */
data class TonightVenueDecision(
    val actorId: String,
    val reason: String,
    val now: Instant,
)

sealed interface TonightVenueTransition {
    data class Done(
        val venue: TonightVenueRecord,
    ) : TonightVenueTransition

    data object NotFound : TonightVenueTransition

    data class Conflict(
        val currentStatus: String,
    ) : TonightVenueTransition
}

sealed interface TonightVenueSuggestionTransition {
    data class Done(
        val suggestion: TonightVenueSuggestionRecord,
        val venue: TonightVenueRecord?,
    ) : TonightVenueSuggestionTransition

    data object NotFound : TonightVenueSuggestionTransition

    data object NotPending : TonightVenueSuggestionTransition
}

enum class TonightVenueClosureOutcome { RECORDED, DUPLICATE, NOT_FOUND }
