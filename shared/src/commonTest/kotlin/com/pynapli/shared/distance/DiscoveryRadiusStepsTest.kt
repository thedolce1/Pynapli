package com.pynapli.shared.distance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * P-4 "Widen distance" (PSYNC_SPEC "Deck rules (P-4)"): the deck-empty screen offers the next step after the
 * agreed radius, as the server snaps it, only while it is within the couple's plan reach.
 */
class DiscoveryRadiusStepsTest {
    @Test
    fun nextWiderWithinIsTheNextStepAfterTheSnappedRadius() {
        assertEquals(50_000, DiscoveryRadiusSteps.nextWiderWithin(25_000, 100_000))
        // 26 km snaps up to the 50 km step, so the next wider is 100 km, not 50 km.
        assertEquals(100_000, DiscoveryRadiusSteps.nextWiderWithin(26_000, 500_000))
    }

    @Test
    fun aCapBetweenStepsAllowsOnlyTheStepsAtOrBelowIt() {
        // 150 km sits between the 100 km and 250 km steps: 100 km is offered, 250 km never is.
        assertEquals(100_000, DiscoveryRadiusSteps.nextWiderWithin(50_000, 150_000))
        assertNull(DiscoveryRadiusSteps.nextWiderWithin(100_000, 150_000))
    }

    @Test
    fun aCapExactlyOnAStepAllowsThatStep() {
        assertEquals(100_000, DiscoveryRadiusSteps.nextWiderWithin(50_000, 100_000))
        assertNull(DiscoveryRadiusSteps.nextWiderWithin(100_000, 100_000))
    }

    @Test
    fun aCapBelowTheNextStepOffersNothing() {
        assertNull(DiscoveryRadiusSteps.nextWiderWithin(25_000, 40_000))
    }

    @Test
    fun noCapReachesTheLargestStepAndNothingPastIt() {
        assertEquals(500_000, DiscoveryRadiusSteps.nextWiderWithin(250_000, null))
        assertNull(DiscoveryRadiusSteps.nextWiderWithin(500_000, null))
        // A radius past the largest step snaps to it: nothing wider.
        assertNull(DiscoveryRadiusSteps.nextWiderWithin(900_000, null))
    }
}
