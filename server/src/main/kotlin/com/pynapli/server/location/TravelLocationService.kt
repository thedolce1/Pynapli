package com.pynapli.server.location

import com.pynapli.server.grid.GridViewerTrustRepository
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.TravelLocationDto
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Passport / travel mode (SWIPE_IMPLEMENTATION_SPEC L339-354).
 *
 * Gating: Free has no travel mode; Social gets a one-activation-per-30-days preview; Select is
 * unlimited (see [requireTravelTier]). Every tier is capped at [DAILY_ACTIVATION_LIMIT] switches a
 * day, and accounts at the friction risk tier or above can't turn it on (TRUST_AND_SAFETY_SPEC
 * "Location Spoofing": temporarily disable Travel mode).
 *
 * One active location per user is enforced by the partial unique index on
 * `travel_locations`. Setting a new location atomically clears the prior active
 * row (status='cleared', active_until = now), preserving the audit trail.
 */
class TravelLocationService(
    private val repository: TravelLocationRepository,
    private val subscriptionService: SubscriptionService? = null,
    private val regionPolicy: TravelRegionPolicy = EmptyTravelRegionPolicy,
    private val viewerTrustRepository: GridViewerTrustRepository? = null,
    private val clock: Clock = Clock.systemUTC(),
    // Resolves the destination's real country for the region policy.
    private val placeRepository: TravelPlaceRepository? = null,
    private val riskPolicyService: com.pynapli.server.safety.RiskPolicyService? = null,
    private val riskSignals: com.pynapli.server.safety.LocationRiskSignalPublisher? = null,
) {
    /**
     * Returns the viewer's current travel location, or null if none active.
     * Free-tier callers get null rather than an exception so the client can
     * render the entry point and a paywall hint without a network round-trip.
     */
    suspend fun getCurrent(viewerUserId: UUID): TravelLocationDto? {
        // Read is open to all tiers — paid-tier gating only matters for SET.
        // RT-2 (R2): the owner sees what everyone else sees: a row whose plan lapsed (beyond V167's
        // one-hour renewal buffer) reads as off, even while the sweep keeps it for three days in case
        // the renewal lands, in which case it reads as on again.
        return repository.findActiveHeld(viewerUserId)?.toDto()
    }

    suspend fun set(
        viewerUserId: UUID,
        request: SetTravelLocationRequestDto,
    ): TravelLocationDto {
        if (riskPolicyService?.isTravelRestricted(viewerUserId) == true) {
            throw TravelLocationException("RISK_RESTRICTED")
        }
        requireTravelTier(viewerUserId, applyRateLimit = true)
        val switchesToday = requireDailySwitchAllowance(viewerUserId)
        val place = validatedPlace(viewerUserId, request)
        val record =
            repository.setActive(
                userId = viewerUserId,
                request = place,
                now = clock.instant(),
            )
        if (switchesToday + 1 == DAILY_ACTIVATION_LIMIT) {
            // Reached the day's cap: a risk signal, recorded once (refused retries add no rows).
            runCatching { riskSignals?.recordRepeatedTravelSwitching(viewerUserId, DAILY_ACTIVATION_LIMIT) }
        }
        return record.toDto()
    }

    /**
     * Checks a destination the way every Travel switch must (name lengths, coordinates, and the
     * region policy applied to where the coordinates really are) and returns it ready to store.
     * Used by [set] and by planned trips, both when one is planned and when it starts.
     */
    internal suspend fun validatedPlace(
        viewerUserId: UUID,
        request: SetTravelLocationRequestDto,
    ): TravelLocationUpsert {
        val city = request.city.trim()
        if (city.isEmpty() || city.length > MAX_CITY_LENGTH) {
            throw TravelLocationException("INVALID_TRAVEL_CITY")
        }
        val region =
            request.region?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_REGION_LENGTH }
                ?: run { if (request.region.isNullOrEmpty()) null else throw TravelLocationException("INVALID_TRAVEL_REGION") }
        val country =
            request.country?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_COUNTRY_LENGTH }
                ?: run { if (request.country.isNullOrEmpty()) null else throw TravelLocationException("INVALID_TRAVEL_COUNTRY") }
        if (request.latitude !in MIN_LATITUDE..MAX_LATITUDE) {
            throw TravelLocationException("INVALID_TRAVEL_COORDINATES")
        }
        if (request.longitude !in MIN_LONGITUDE..MAX_LONGITUDE) {
            throw TravelLocationException("INVALID_TRAVEL_COORDINATES")
        }
        // SWIPE_IMPLEMENTATION_SPEC L349: some regions require additional
        // verification before travel-mode can engage. Reuses the same
        // age_verified_at signal the lifestyle filter gate uses
        // (SavedGridFilterService) so the client routes through the existing
        // verification flow on AGE_VERIFICATION_REQUIRED.
        // G3-F: a pin may be dropped anywhere, so the exact point is never kept. Everything below
        // (labels, region policy, storage, the echo back) uses the centre of its 0.01-degree cell.
        val cell = BrowseCenter.cellOf(request.latitude, request.longitude)
        // Labels come from the travel directory, never from what the client typed or searched for: a
        // venue name ("Xclub") as a Travel label would tell people at the destination exactly where
        // the traveller sleeps. The nearest place within ~5 km names the pin; failing that, the nearest
        // within ~50 km as "Near <place>"; only where the directory has nothing do the client's labels
        // stand (they then name only what the traveller chose to call it).
        // City rows only: postal rows carry postal place names, not city names.
        val named = placeRepository?.nearestCity(cell.latitude, cell.longitude, LABEL_MATCH_DEGREES)
        val around = if (named == null) placeRepository?.nearestCity(cell.latitude, cell.longitude, LABEL_NEAR_DEGREES) else null
        val labelCity = (named?.name ?: around?.let { "Near ${it.name}" } ?: city).take(MAX_CITY_LENGTH)
        val directoryPlace = named ?: around
        val labelRegion = if (directoryPlace != null) directoryPlace.region else region
        val labelCountry = if (directoryPlace != null) directoryPlace.countryCode else country
        // The policy is applied to where the coordinates really are, not to the client's label. With the
        // directory loaded it alone decides the country; the client's label is a fallback only without it.
        val countryCode =
            if (placeRepository != null) {
                placeRepository.nearestCountryCode(cell.latitude, cell.longitude)
            } else {
                country?.takeIf { it.length == 2 && it.all(Char::isLetter) }?.uppercase()
            }
        val requirement =
            if (countryCode == null && regionPolicy.restrictsAnyRegion) {
                // Fail closed: an unknown place could be a restricted one.
                TravelRegionRequirement.Blocked
            } else {
                regionPolicy.requirementFor(TravelRegionRef(labelCity, labelRegion, labelCountry, countryCode))
            }
        when (requirement) {
            TravelRegionRequirement.None -> Unit
            TravelRegionRequirement.Blocked -> throw TravelLocationException("TRAVEL_REGION_UNAVAILABLE")
            TravelRegionRequirement.AgeVerified -> {
                val verified = viewerTrustRepository?.isAgeVerified(viewerUserId) ?: true
                if (!verified) throw TravelLocationException("AGE_VERIFICATION_REQUIRED")
            }
        }
        // What OTHER people match and measure the traveller against (privacy review 2026-11-29): a trip
        // pin is likely the hotel, so others get the labelled city's point, or a coarse 0.05-degree
        // cell (~5 km) when no city is within ~50 km. The traveller's own centre stays the pin's cell.
        // Without a directory (dev and unit tests only) both are the pin's cell, as before G3-F.
        val publicPoint =
            when {
                directoryPlace != null -> BrowseCenter.cellOf(directoryPlace.latitude, directoryPlace.longitude)
                placeRepository != null -> coarsePublicCell(cell)
                else -> cell
            }
        return TravelLocationUpsert(
            latitude = cell.latitude,
            longitude = cell.longitude,
            city = labelCity,
            region = labelRegion,
            country = labelCountry,
            publicLatitude = publicPoint.latitude,
            publicLongitude = publicPoint.longitude,
        )
    }

    private fun coarsePublicCell(cell: BrowseCenter): BrowseCenter {
        fun snap(value: Double): Double = kotlin.math.round(value / PUBLIC_FALLBACK_CELL_DEGREES) * PUBLIC_FALLBACK_CELL_DEGREES + 0.0
        return BrowseCenter(snap(cell.latitude).coerceIn(-90.0, 90.0), snap(cell.longitude).coerceIn(-180.0, 180.0))
    }

    /**
     * Starts a planned trip: the same risk, plan and region rules as a manual switch, but no daily
     * switch allowance (the trip was planned ahead, not a city hop). Null when the user may no longer
     * use Travel mode (no longer on Select, or restricted); the caller cancels the trip then.
     */
    internal suspend fun activateForTrip(
        userId: UUID,
        place: SetTravelLocationRequestDto,
    ): TravelLocationRecord? {
        if (riskPolicyService?.isTravelRestricted(userId) == true) return null
        if (!canPlanTrips(userId)) return null
        val upsert = runCatching { validatedPlace(userId, place) }.getOrNull() ?: return null
        return repository.setActive(userId, upsert, clock.instant())
    }

    /** Ends a trip's Travel mode, but only if that trip's row is still the active one. */
    internal suspend fun clearIfStillActive(
        userId: UUID,
        travelLocationId: UUID,
    ): Boolean {
        val active = repository.findActive(userId) ?: return false
        if (active.id != travelLocationId) return false
        return repository.clearActive(userId, clock.instant())
    }

    /** Planned trips are a Select feature (Social keeps its one-switch preview). */
    internal suspend fun canPlanTrips(userId: UUID): Boolean {
        val policy = subscriptionService?.getPolicy(userId) ?: EntitlementPolicy.unrestricted()
        return policy.tier == SubscriptionTier.SELECT
    }

    /**
     * Returns true if an active row was cleared. False means there was nothing
     * active — not an error; the client just transitions back to local-only
     * state.
     *
     * Open to every plan (RT-2, R2): switching Travel off is never paywalled, so someone whose plan
     * lapsed, was refunded or came from a partner they unlinked can always leave.
     */
    suspend fun clear(viewerUserId: UUID): Boolean = repository.clearActive(viewerUserId, clock.instant())

    /**
     * Per-call entitlement gate for set (MONETIZATION_SPEC L152, L186, L222):
     * - **Free**: no travel mode → `ENTITLEMENT_REQUIRED`
     * - **Social**: "basic travel preview" — full feature but rate-limited to
     *   [SOCIAL_PREVIEW_ACTIVATIONS_PER_WINDOW] activations per
     *   [SOCIAL_PREVIEW_WINDOW]. Second activation inside the window returns
     *   `TRAVEL_PREVIEW_RATE_LIMITED` so the client routes to the Select paywall
     *   with a try-again-in-Nd hint.
     * - **Select**: unlimited (no rate-limit check).
     *
     * `clear()` applies no gate at all: anyone can always exit travel mode.
     */
    private suspend fun requireTravelTier(
        viewerUserId: UUID,
        applyRateLimit: Boolean,
    ) {
        val policy = subscriptionService?.getPolicy(viewerUserId) ?: EntitlementPolicy.unrestricted()
        when (policy.tier) {
            SubscriptionTier.SELECT -> Unit
            SubscriptionTier.SOCIAL -> {
                if (!applyRateLimit) return
                val recent =
                    repository.countActivationsSince(
                        userId = viewerUserId,
                        since = clock.instant().minus(SOCIAL_PREVIEW_WINDOW),
                    )
                if (recent >= SOCIAL_PREVIEW_ACTIVATIONS_PER_WINDOW) {
                    throw TravelLocationException("TRAVEL_PREVIEW_RATE_LIMITED")
                }
            }
            else -> throw TravelLocationException("ENTITLEMENT_REQUIRED")
        }
    }

    /**
     * TRUST_AND_SAFETY_SPEC "Repeated travel-mode abuse": hopping cities all day is how location
     * spoofers and spammers use passport modes. Every tier, Select included, gets
     * [DAILY_ACTIVATION_LIMIT] switches per rolling day; reaching the limit is also a risk signal.
     */
    private suspend fun requireDailySwitchAllowance(viewerUserId: UUID): Int {
        val today = repository.countActivationsSince(viewerUserId, clock.instant().minus(Duration.ofHours(24)))
        if (today >= DAILY_ACTIVATION_LIMIT) throw TravelLocationException("TRAVEL_SWITCH_LIMITED")
        return today
    }

    private fun TravelLocationRecord.toDto(): TravelLocationDto =
        TravelLocationDto(
            city = city,
            region = region,
            country = country,
            latitude = latitude,
            longitude = longitude,
            activeFrom = activeFrom.toString(),
            activeUntil = activeUntil?.toString(),
            status = status,
        )

    companion object {
        /**
         * Social-tier rate limit window (MONETIZATION_SPEC L186 "basic travel
         * preview"). Picked to mirror typical free-trial cadences: long enough
         * that the preview feels like a real try, short enough that frequent
         * travellers feel the Select upgrade tug.
         */
        val SOCIAL_PREVIEW_WINDOW: Duration = Duration.ofDays(30)
        const val SOCIAL_PREVIEW_ACTIVATIONS_PER_WINDOW: Int = 1

        /** Travel destinations any account can switch to in a rolling 24 hours. */
        const val DAILY_ACTIVATION_LIMIT: Int = 6
        const val MAX_CITY_LENGTH = 120
        const val MAX_REGION_LENGTH = 120
        const val MAX_COUNTRY_LENGTH = 120
        const val MIN_LATITUDE = -90.0
        const val MAX_LATITUDE = 90.0
        const val MIN_LONGITUDE = -180.0
        const val MAX_LONGITUDE = 180.0

        /** A pin within this many degrees (~5 km) of a directory place takes that place's name. */
        const val LABEL_MATCH_DEGREES: Double = 0.05

        /** Failing that, a place within this many degrees (~50 km) labels it "Near <place>". */
        const val LABEL_NEAR_DEGREES: Double = 0.5

        /** The cell others see a traveller at when no directory city is within [LABEL_NEAR_DEGREES]. */
        const val PUBLIC_FALLBACK_CELL_DEGREES: Double = 0.05
    }
}

class TravelLocationException(
    val code: String,
) : RuntimeException(code)
