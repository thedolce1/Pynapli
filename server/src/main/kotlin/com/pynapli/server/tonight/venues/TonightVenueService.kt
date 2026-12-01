package com.pynapli.server.tonight.venues

import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.distance.toPublicDistanceLabel
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.location.PlaceSearchProvider
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.SafetyException
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.shared.core.config.LegalLinks
import com.pynapli.shared.network.dto.ReportTonightVenueClosedRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedResponseDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueResponseDto
import com.pynapli.shared.network.dto.TonightVenueDto
import com.pynapli.shared.network.dto.TonightVenueKinds
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyResponseDto
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

/**
 * Member side of the Tonight venue directory (T4a, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"):
 * nearby active venues, suggesting a venue, and reporting one closed. No check-ins or rosters; since
 * T4b a photo-verified viewer also gets an anonymous bucketed crowd per venue ([TonightVenueCrowd],
 * never below 3). Distances are coarse buckets from the viewer's own cell, and the viewer's location is
 * never echoed.
 */
class TonightVenueService internal constructor(
    private val repository: TonightVenueRepository,
    private val placeSearchProvider: PlaceSearchProvider,
    private val reportTokens: TonightVenueReportTokens,
    private val rateLimitService: RateLimitService?,
    private val clock: Clock = Clock.systemUTC(),
    // T4b: the anonymous per-venue crowd (photo-verified viewers only), from venue check-in.
    private val crowd: TonightVenueCrowd? = null,
) {
    suspend fun nearby(
        userId: UUID,
        request: TonightVenueNearbyRequestDto,
    ): TonightVenueNearbyResponseDto {
        spendFailOpen(userId, RateLimitedAction.TONIGHT_VENUE_LIST)
        val radius = snapRadius(request.radiusMeters)
        val rows =
            repository
                .nearby(userId, radius, TonightVenueRules.NEARBY_LIMIT)
                // Order by the public bucket, then name: never finer than what the label shows.
                .sortedWith(compareBy<NearbyTonightVenueRow>({ it.cellDistanceMeters.toPublicDistanceMeters() }, { it.name }, { it.id }))
        val crowds = crowdsFor(userId, rows.map { it.id })
        val items =
            rows
                .map { row ->
                    TonightVenueDto(
                        venueId = row.id.toString(),
                        name = row.name,
                        kind = row.kind,
                        cityName = row.cityName,
                        distanceLabel = row.cellDistanceMeters.toPublicDistanceLabel().ifEmpty { null },
                        distanceBucketMeters = row.cellDistanceMeters.toPublicDistanceMeters(),
                        crowd = crowds[row.id],
                    )
                }
        return TonightVenueNearbyResponseDto(items = items, radiusMeters = radius, attribution = LegalLinks.OSM_ATTRIBUTION)
    }

    /** T4b crowd buckets; a failure there never takes the venue list down (it just shows none). */
    private suspend fun crowdsFor(
        userId: UUID,
        venueIds: List<UUID>,
    ): Map<UUID, String> {
        val source = crowd ?: return emptyMap()
        if (venueIds.isEmpty()) return emptyMap()
        return try {
            source.crowdFor(userId, venueIds)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * The suggest body as sent. Decoded strictly: any field the contract does not list (latitude,
     * longitude, a location object...) refuses the suggestion, so no coordinates are ever accepted.
     */
    suspend fun suggest(
        userId: UUID,
        body: JsonElement?,
    ): SuggestTonightVenueResponseDto {
        val request =
            try {
                body?.let { STRICT_JSON.decodeFromJsonElement(SuggestTonightVenueRequestDto.serializer(), it) }
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: invalid()
        return suggest(userId, request)
    }

    suspend fun suggest(
        userId: UUID,
        request: SuggestTonightVenueRequestDto,
    ): SuggestTonightVenueResponseDto {
        // The whole body is validated before anything is spent.
        val name = request.name.trim()
        if (name.length !in TonightVenueRules.MIN_SUGGESTION_NAME_LENGTH..TonightVenueRules.MAX_SUGGESTION_NAME_LENGTH) invalid()
        if (name.hasMapPoint()) invalid()
        val kind = request.kind.trim()
        if (kind !in TonightVenueKinds.MEMBER_SUGGESTIBLE) invalid()
        val placeId = request.cityPlaceId.trim()
        if (placeId.isEmpty() || placeId.length > TonightVenueRules.MAX_PLACE_ID_LENGTH) invalid()
        val website = request.website.cleanOptional()?.also { if (!isAcceptableWebsite(it)) invalid() }
        val osmUrl = request.osmUrl.cleanOptional()?.also { if (!TonightVenueRules.OSM_URL_PATTERN.matches(it)) invalid() }
        val note = request.note.cleanOptional()?.also { if (it.length > TonightVenueRules.MAX_NOTE_LENGTH || it.hasMapPoint()) invalid() }
        // The city must be a real directory place; its id and label come from the directory, never the
        // client. Only an unknown id is the member's error: a failing lookup propagates (5xx).
        val city = placeSearchProvider.resolve(placeId, null) ?: invalid()

        // Fail closed, then the database backstop (suggestions still naming the member in 24 h).
        spendFailClosed(userId, RateLimitedAction.TONIGHT_VENUE_SUGGEST)
        val now = clock.instant()
        if (repository.countSuggestionsSince(userId, now.minus(Duration.ofHours(24))) >= TonightVenueRules.SUGGESTIONS_PER_DAY) {
            throw TonightSessionException(RATE_LIMITED)
        }
        val suggestion =
            repository.insertSuggestion(
                NewTonightVenueSuggestion(
                    id = UUID.randomUUID(),
                    userId = userId,
                    name = name,
                    // The directory's own id for the city (its stored point), never the string as sent.
                    cityPlaceId = city.placeId.take(TonightVenueRules.MAX_PLACE_ID_LENGTH),
                    cityName = (city.locality ?: city.name).take(TonightVenueRules.MAX_SUGGESTION_NAME_LENGTH),
                    countryCode = city.countryCode,
                    kind = kind,
                    website = website,
                    osmUrl = osmUrl,
                    note = note,
                    now = now,
                ),
            )
        return SuggestTonightVenueResponseDto(suggestionId = suggestion.id.toString(), status = suggestion.status)
    }

    /**
     * "This venue has closed". One report per member per venue (keyed token, never the member id); the
     * third distinct report flags the venue for an admin. The answer is the same for a repeat.
     */
    suspend fun reportClosed(
        userId: UUID,
        request: ReportTonightVenueClosedRequestDto,
    ): ReportTonightVenueClosedResponseDto {
        val venueId = runCatching { UUID.fromString(request.venueId.trim()) }.getOrNull() ?: throw TonightSessionException(NOT_FOUND)
        spendFailClosed(userId, RateLimitedAction.TONIGHT_VENUE_REPORT_CLOSED)
        val outcome =
            repository.recordClosureReport(
                venueId = venueId,
                reporterToken = reportTokens.reporterToken(userId, venueId),
                threshold = TonightVenueRules.CLOSURE_FLAG_THRESHOLD,
                now = clock.instant(),
            )
        if (outcome == TonightVenueClosureOutcome.NOT_FOUND) throw TonightSessionException(NOT_FOUND)
        return ReportTonightVenueClosedResponseDto(received = true)
    }

    /** Maintenance tick: closure report tokens older than 90 days go (counts decremented). */
    suspend fun purgeStaleClosureReports(): Int = repository.purgeClosureReports(clock.instant().minus(TonightVenueRules.CLOSURE_REPORT_RETENTION_DAYS, ChronoUnit.DAYS))

    /** Listing is a read: a Redis outage must not take it down (as the request limits do). */
    private suspend fun spendFailOpen(
        userId: UUID,
        action: String,
    ) {
        val service = rateLimitService ?: return
        val decision =
            try {
                service.check(userId, action)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SafetyException) {
                throw error
            } catch (_: Exception) {
                return
            }
        if (!decision.allowed) throw TonightSessionException(RATE_LIMITED)
    }

    /** Mutations: a limiter failure propagates, as the other mutation callers do. */
    private suspend fun spendFailClosed(
        userId: UUID,
        action: String,
    ) {
        val service = rateLimitService ?: return
        if (!service.check(userId, action).allowed) throw TonightSessionException(RATE_LIMITED)
    }

    private fun invalid(): Nothing = throw TonightSessionException(INVALID_SUGGESTION)

    private fun String?.cleanOptional(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun String.hasMapPoint(): Boolean = TonightVenueRules.LAT_LON_PATTERN.containsMatchIn(this)

    /** A business website: http(s), no map service, no typed map point. */
    private fun isAcceptableWebsite(website: String): Boolean {
        if (website.length > TonightVenueRules.MAX_WEBSITE_LENGTH) return false
        if (!TonightVenueRules.WEBSITE_PATTERN.matches(website)) return false
        if (website.hasMapPoint()) return false
        val uri = runCatching { URI(website) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return !TonightVenueRules.isMapLink(host, uri.rawPath.orEmpty())
    }

    companion object {
        private const val INVALID_SUGGESTION = "INVALID_TONIGHT_VENUE_SUGGESTION"
        private const val NOT_FOUND = "TONIGHT_VENUE_NOT_FOUND"
        private const val RATE_LIMITED = "RATE_LIMITED"

        private val STRICT_JSON = Json { ignoreUnknownKeys = false }

        /** A Grid radius step (L-09), at most 50 km. */
        internal fun snapRadius(requested: Int?): Int {
            val wanted = (requested ?: TonightVenueRules.DEFAULT_NEARBY_RADIUS_METERS).coerceAtLeast(1)
            return CoarseLocation.snapRadiusMeters(wanted).coerceAtMost(TonightVenueRules.MAX_NEARBY_RADIUS_METERS)
        }
    }
}
