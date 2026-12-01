package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import kotlin.test.Test
import kotlin.test.assertNotEquals

/**
 * The Grid candidate-rank cache shares a ranked window across viewers in the same filter
 * class (`DiscoveryFilters.gridRankCacheKey()`). Every HARD predicate in the rank SQL must
 * be part of the key. Guards the Has-photos gate added alongside the existing dimensions.
 */
class GridRankCacheKeyTest {
    @Test
    fun withPhotosOnlyChangesTheRankCacheKey() {
        assertNotEquals(
            DiscoveryFilters().gridRankCacheKey(),
            DiscoveryFilters(withPhotosOnly = true).gridRankCacheKey(),
        )
    }

    @Test
    fun verifiedCouplesOnlyChangesTheRankCacheKeyAndIsNeverCached() {
        assertNotEquals(
            DiscoveryFilters().gridRankCacheKey(),
            DiscoveryFilters(verifiedCouplesOnly = true).gridRankCacheKey(),
        )
        kotlin.test.assertFalse(DiscoveryFilters(verifiedCouplesOnly = true).isGridRankCacheEligible())
    }

    @Test
    fun tonightAvailableOnlyIsNeverCachedAcrossViewers() {
        // Tonight T2: a verified-only session counts for "Playing tonight" only for a verified viewer.
        kotlin.test.assertFalse(DiscoveryFilters(tonightAvailableOnly = true).isGridRankCacheEligible())
        kotlin.test.assertTrue(DiscoveryFilters().isGridRankCacheEligible())
    }

    @Test
    fun experienceLevelAndBoundariesChangeTheRankCacheKey() {
        assertNotEquals(
            DiscoveryFilters().gridRankCacheKey(),
            DiscoveryFilters(lifestyleTags = setOf("some_experience")).gridRankCacheKey(),
        )
        assertNotEquals(
            DiscoveryFilters().gridRankCacheKey(),
            DiscoveryFilters(boundaryItems = setOf("photos")).gridRankCacheKey(),
        )
        // Lifestyle tokens and boundary items must not collide in the key.
        assertNotEquals(
            DiscoveryFilters(lifestyleTags = setOf("enm")).gridRankCacheKey(),
            DiscoveryFilters(boundaryItems = setOf("groups")).gridRankCacheKey(),
        )
    }
}
