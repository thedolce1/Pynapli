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
import java.time.Clock
import java.util.UUID

/**
 * Member side of the Tonight venue directory (T4a, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"):
 * nearby active venues, suggesting a venue, and reporting one closed. Exposes no member data at all:
 * no check-ins, counts or rosters. Distances are coarse buckets from the viewer's own cell, and the
 * viewer's location is never echoed.
 */
class TonightVenueService internal constructor(
    private val repository: TonightVenueRepository,
    private val placeSearchProvider: PlaceSearchProvider,
    private val reportTokens: TonightVenueReportTokens,
    private val rateLimitService: RateLimitService?,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun nearby(
        userId: UUID,
        request: TonightVenueNearbyRequestDto,
    ): TonightVenueNearbyResponseDto {
        spend(userId, RateLimitedAction.TONIGHT_VENUE_LIST)
        val radius = snapRadius(request.radiusMeters)
        val items =
            repository
                .nearby(userId, radius, TonightVenueRules.NEARBY_LIMIT)
                // Order by the public bucket, then name: never finer than what the label shows.
                .sortedWith(compareBy<NearbyTonightVenueRow>({ it.cellDistanceMeters.toPublicDistanceMeters() }, { it.name }, { it.id }))
                .map { row ->
                    TonightVenueDto(
                        venueId = row.id.toString(),
                        name = row.name,
                        kind = row.kind,
                        cityName = row.cityName,
                        distanceLabel = row.cellDistanceMeters.toPublicDistanceLabel().ifEmpty { null },
                    )
                }
        return TonightVenueNearbyResponseDto(items = items, radiusMeters = radius, attribution = LegalLinks.OSM_ATTRIBUTION)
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
            } ?: throw TonightSessionException(INVALID_SUGGESTION)
        return suggest(userId, request)
    }

    suspend fun suggest(
        userId: UUID,
        request: SuggestTonightVenueRequestDto,
    ): SuggestTonightVenueResponseDto {
        val name = request.name.trim()
        if (name.length !in TonightVenueRules.MIN_SUGGESTION_NAME_LENGTH..TonightVenueRules.MAX_SUGGESTION_NAME_LENGTH) invalid()
        val kind = request.kind.trim()
        if (kind !in TonightVenueKinds.MEMBER_SUGGESTIBLE) invalid()
        val placeId = request.cityPlaceId.trim()
        if (placeId.isEmpty() || placeId.length > TonightVenueRules.MAX_PLACE_ID_LENGTH) invalid()
        val website = request.website.cleanOptional()
        if (website != null && (website.length > TonightVenueRules.MAX_WEBSITE_LENGTH || !TonightVenueRules.WEBSITE_PATTERN.matches(website))) invalid()
        val osmUrl = request.osmUrl.cleanOptional()
        if (osmUrl != null && !TonightVenueRules.OSM_URL_PATTERN.matches(osmUrl)) invalid()
        val note = request.note.cleanOptional()
        if (note != null && note.length > TonightVenueRules.MAX_NOTE_LENGTH) invalid()
        spend(userId, RateLimitedAction.TONIGHT_VENUE_SUGGEST)
        // The city must be a real directory place; its label is resolved here, never taken from the client.
        val city = runCatching { placeSearchProvider.resolve(placeId, null) }.getOrNull() ?: invalid()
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
                    now = clock.instant(),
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
        spend(userId, RateLimitedAction.TONIGHT_VENUE_REPORT_CLOSED)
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

    /** Abuse limits fail open on a Redis outage, as the request limits do. */
    private suspend fun spend(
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
        if (!decision.allowed) throw TonightSessionException("RATE_LIMITED")
    }

    private fun invalid(): Nothing = throw TonightSessionException(INVALID_SUGGESTION)

    private fun String?.cleanOptional(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val INVALID_SUGGESTION = "INVALID_TONIGHT_VENUE_SUGGESTION"
        private const val NOT_FOUND = "TONIGHT_VENUE_NOT_FOUND"

        private val STRICT_JSON = Json { ignoreUnknownKeys = false }

        /** A Grid radius step (L-09), at most 50 km. */
        internal fun snapRadius(requested: Int?): Int {
            val wanted = (requested ?: TonightVenueRules.DEFAULT_NEARBY_RADIUS_METERS).coerceAtLeast(1)
            return CoarseLocation.snapRadiusMeters(wanted).coerceAtMost(TonightVenueRules.MAX_NEARBY_RADIUS_METERS)
        }
    }
}
