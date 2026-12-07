package com.pynapli.server.psync

import com.pynapli.server.location.DestinationReachPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.distance.DiscoveryRadiusSteps
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import java.time.Duration
import java.util.UUID

/** P-4: a create or suggestion asked for a radius beyond the couple's plan reach. */
internal const val PSYNC_DISTANCE_NOT_ALLOWED = "PSYNC_DISTANCE_NOT_ALLOWED"

/**
 * P-4 M12: a card both partners answered in an earlier Psync session stays out of the couple's decks for
 * this long, mirroring solo Swipe's pass expiry (SwipePassRecycling.RECYCLE_AFTER).
 */
internal val PSYNC_ANSWERED_EXCLUSION_WINDOW: Duration = Duration.ofDays(30)

/**
 * P-4 M2 (PSYNC_SPEC "Deck rules (P-4)"): how far the couple's deck may reach. The initiator's plan is the
 * couple's (plans are 2-for-1 for linked couples), and the reach is solo Swipe's for that plan:
 *
 * - Select: the largest radius step (500 km), as Swipe; Travel-mode Psync stays Select-only.
 * - Free and Social: the contact reach (`DestinationReachPolicy.contactReachMetersFor`: max(100 km, the
 *   initiator's home sparse radius)), the distance solo Swipe lets them like without a tie. Without the
 *   policy wired, the flat 100 km floor.
 * - No subscription service (tests, local wiring): null, no cap beyond the Swipe maximum.
 *
 * Every value is a radius step, so comparing it to a snapped radius is exact.
 */
internal class PsyncReach(
    private val subscriptionService: SubscriptionService?,
    private val destinationReachPolicy: DestinationReachPolicy?,
) {
    suspend fun maxRadiusMetersFor(initiatorUserId: UUID): Int? {
        val policy = subscriptionService?.getPolicy(initiatorUserId) ?: return null
        if (policy.tier == SubscriptionTier.SELECT) return DiscoveryRadiusSteps.MAX_METERS
        return destinationReachPolicy?.contactReachMetersFor(initiatorUserId) ?: DestinationReachPolicy.REACH_METERS
    }

    /**
     * Refuses (PSYNC_DISTANCE_NOT_ALLOWED, the deck-size pattern) a create or suggestion whose radius, as the
     * deal would snap it, is beyond the couple's reach. Never clamped silently: both partners agree to the
     * setup they see.
     */
    suspend fun requireRadiusAllowed(
        initiatorUserId: UUID,
        filters: SwipeDeckRequestDto,
    ) {
        val max = maxRadiusMetersFor(initiatorUserId) ?: return
        if (DiscoveryRadiusSteps.snapUp(filters.radiusMeters) > max) throw PsyncException(PSYNC_DISTANCE_NOT_ALLOWED)
    }

    /**
     * The filters the deal ranks with: the agreed ones, the radius capped at the couple's reach as it is at
     * the deal. Only lowers a radius that create or suggest already accepted, for a plan that has since
     * lapsed; the deal gains no new refusal.
     */
    suspend fun dealFilters(
        initiatorUserId: UUID,
        filters: SwipeDeckRequestDto,
    ): SwipeDeckRequestDto {
        val max = maxRadiusMetersFor(initiatorUserId) ?: return filters
        return if (DiscoveryRadiusSteps.snapUp(filters.radiusMeters) > max) filters.copy(radiusMeters = max) else filters
    }
}
