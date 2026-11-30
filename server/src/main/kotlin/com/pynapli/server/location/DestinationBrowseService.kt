package com.pynapli.server.location

import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.BrowseLocationDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * G3-C "Browse a city" (founder decision 2026-11-27, Grindr Explore parity): every plan can look at a
 * destination's Grid and Swipe deck. This is separate from Select's Travel mode on purpose:
 *
 * - Browsing writes nothing. No `travel_locations` row, no change to the viewer's location, presence
 *   or visibility, so nobody at the destination ever sees the browser there (nobody else's query can
 *   read a browse centre; it lives only in a token the browser sends back).
 * - The destination goes through the same checks as a Travel switch ([TravelLocationService.validatedPlace]:
 *   name lengths, coordinate range, snapping to its 0.01-degree location cell, labels from the travel
 *   directory, region policy and age gate on that cell, failing closed where its country is unknown
 *   and a region rule is set).
 * - G3-F (founder decision 2026-11-29): the point may be dropped anywhere on the map, not only on a
 *   known place. The ~1 km cell is the floor of what browsing reveals, not a guarantee: a browse
 *   centre is never finer than the cell every location is read at, so no answer is finer than cell to
 *   cell; the daily cap ([RateLimitedAction.TRAVEL_BROWSE], 12 a day on every plan) only limits how
 *   many centres one account samples. The exact pin is never stored.
 * - Accounts restricted from Travel mode by risk can't browse either.
 *
 * What stays Select (DestinationReachPolicy): starting a conversation, a Spark, an album request or a
 * like toward someone beyond the viewer's real reach.
 */
class DestinationBrowseService(
    private val travelLocationService: TravelLocationService,
    private val tokenCodec: BrowseTokenCodec,
    private val rateLimitService: RateLimitService? = null,
    private val riskPolicyService: RiskPolicyService? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun start(
        viewerUserId: UUID,
        request: SetTravelLocationRequestDto,
    ): BrowseLocationDto {
        if (riskPolicyService?.isTravelRestricted(viewerUserId) == true) {
            throw TravelLocationException("RISK_RESTRICTED")
        }
        // Validate before spending the allowance, so a mistyped place costs nothing. The result is
        // already the cell centre, labelled from the directory, so the client's coordinates and names
        // never decide anything.
        val place = travelLocationService.validatedPlace(viewerUserId, request)
        if (rateLimitService?.check(viewerUserId, RateLimitedAction.TRAVEL_BROWSE)?.allowed == false) {
            throw TravelLocationException("TRAVEL_BROWSE_LIMITED")
        }
        val center = BrowseCenter.cellOf(latitude = place.latitude, longitude = place.longitude)
        val expiresAt = clock.instant().plus(TOKEN_TTL)
        return BrowseLocationDto(
            browseToken = tokenCodec.encode(viewerUserId, center, expiresAt),
            city = place.city,
            region = place.region,
            country = place.country,
            expiresAt = expiresAt.toString(),
        )
    }

    /** The centre in [token] for [viewerUserId], or null when it is not a live token of theirs. */
    fun resolve(
        viewerUserId: UUID,
        token: String,
    ): BrowseCenter? = tokenCodec.decode(token, viewerUserId, clock.instant())

    companion object {
        /** A browse session lasts this long; the client then falls back to nearby. */
        val TOKEN_TTL: Duration = Duration.ofHours(12)
    }
}

/**
 * Resolves a browse token on a discovery request. Grid and Swipe take this, not the service, so their
 * tests can pass a codec alone. Null means the token is not a live token of this viewer (see [centerFor]).
 */
fun interface BrowseCenterResolver {
    fun resolve(
        viewerUserId: UUID,
        token: String,
    ): BrowseCenter?
}

fun DestinationBrowseService.asResolver(): BrowseCenterResolver = BrowseCenterResolver { viewer, token -> resolve(viewer, token) }

/** The browse centre of [token] (null when not browsing); an unusable token throws [invalid]'s exception. */
inline fun BrowseCenterResolver?.centerFor(
    viewerUserId: UUID,
    token: String?,
    invalid: () -> Nothing,
): BrowseCenter? {
    val trimmed = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val resolver = this ?: invalid()
    return resolver.resolve(viewerUserId, trimmed) ?: invalid()
}
