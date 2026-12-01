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

    /** An OSM move beyond this (geography distance) sends an active venue back to review. */
    const val OSM_REVIEW_MOVE_METERS = 75.0

    /** Closure report tokens are kept this long (stored by the day). */
    const val CLOSURE_REPORT_RETENTION_DAYS = 90L

    /** Database backstop behind the suggest rate limit: suggestions still naming the member, per 24 h. */
    const val SUGGESTIONS_PER_DAY = 5

    /** The actor recorded on audit rows for changes the OSM loader makes. */
    const val LOADER_ACTOR = "system:tonight-venue-loader"

    /**
     * Two decimal coordinates (3+ decimal places) separated by a comma or space: a map point typed into
     * free text. Refused in a suggestion's name, website and note (no private-address paths).
     */
    val LAT_LON_PATTERN = Regex("-?\\d{1,3}\\.\\d{3,}\\s*[,\\s]\\s*-?\\d{1,3}\\.\\d{3,}")

    // Map services: a link there is a pin, not a business website.
    private val MAP_HOSTS = setOf("maps.app.goo.gl", "openstreetmap.org", "osm.org", "maps.apple.com", "waze.com")
    private val MAP_PATH_HOSTS = setOf("goo.gl", "bing.com")
    private val GOOGLE_HOST = Regex("google(\\.[a-z]{2,3}){1,2}")

    /** Whether a website is on a map service. [host] lower-case, [path] as sent. */
    fun isMapLink(
        host: String,
        path: String,
    ): Boolean {
        val bare = host.removePrefix("www.")
        if (bare.startsWith("maps.")) return true
        if (MAP_HOSTS.any { bare == it || bare.endsWith(".$it") }) return true
        val mapPath = path.startsWith("/maps")
        return mapPath && (bare in MAP_PATH_HOSTS || GOOGLE_HOST.matches(bare))
    }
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
    // The latest OSM values (may differ from the live name/point until an admin applies them by edit).
    val osmName: String?,
    val osmLatitude: Double?,
    val osmLongitude: Double?,
    val reviewedByActor: String?,
    val reviewedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    /** When it was last flagged for an admin (the latest marker), or null when it is not flagged. */
    val flaggedAt: Instant?
        get() = listOfNotNull(closureFlaggedAt, osmChangedAt, osmMissingAt).maxOrNull()
}

/** Keyset position in the admin list: (flag time, or created_at when not listing flags; id). */
data class TonightVenueListCursor(
    val at: Instant,
    val id: UUID,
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
    // OSM renamed it or moved it more than 75 m: flagged (an active venue goes back to review).
    val changed: Int,
    // OSM moved it a little: only the stored OSM point is updated.
    val nudged: Int,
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
