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
 * - Free and Social: the larger of the two partners' contact reaches (`DestinationReachPolicy.contactReachMetersFor`:
 *   max(100 km, the member's home sparse radius)). Taking the larger keeps one partner's own blocks and
 *   hides (which shape their sparse radius) from deciding a value the other partner sees. Without the
 *   policy wired, the flat 100 km floor.
 * - No subscription service (tests, local wiring): null, no cap beyond the Swipe maximum.
 *
 * Every value is a radius step, so comparing it to a snapped radius is exact.
 */
internal class PsyncReach(
    private val subscriptionService: SubscriptionService?,
    private val destinationReachPolicy: DestinationReachPolicy?,
) {
    suspend fun maxRadiusMetersFor(
        initiatorUserId: UUID,
        coupleUserIds: Collection<UUID>,
    ): Int? {
        // R12 (RT-2): the couple's best plan, the same whichever partner started.
        val policy = subscriptionService?.getCouplePolicy(initiatorUserId, coupleUserIds) ?: return null
        if (policy.tier == SubscriptionTier.SELECT) return DiscoveryRadiusSteps.MAX_METERS
        val policyReach = destinationReachPolicy ?: return DestinationReachPolicy.REACH_METERS
        var widest = 0
        for (member in (coupleUserIds + initiatorUserId).distinct()) {
            widest = maxOf(widest, policyReach.contactReachMetersFor(member) ?: DestinationReachPolicy.REACH_METERS)
        }
        return widest
    }

    /**
     * Refuses (PSYNC_DISTANCE_NOT_ALLOWED, the deck-size pattern) a radius, as the deal would snap it,
     * beyond the couple's reach. Used at create, at suggest, and again at the deal: the reach can shrink
     * after both agreed (a plan lapsed, the home area filled up), and the deal then refuses visibly (the
     * Start taps are undone and the setup offers a smaller distance or See plans), never clamped behind
     * their backs.
     */
    suspend fun requireRadiusAllowed(
        initiatorUserId: UUID,
        coupleUserIds: Collection<UUID>,
        filters: SwipeDeckRequestDto,
    ) {
        val max = maxRadiusMetersFor(initiatorUserId, coupleUserIds) ?: return
        if (DiscoveryRadiusSteps.snapUp(filters.radiusMeters) > max) throw PsyncException(PSYNC_DISTANCE_NOT_ALLOWED)
    }
}
