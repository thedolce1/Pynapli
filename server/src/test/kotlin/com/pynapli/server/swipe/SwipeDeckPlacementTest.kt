package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** S2-3: the Boost cap from any deck position, the untouched unboosted order, and the relaxation ladder. */
class SwipeDeckPlacementTest {
    private data class Card(
        val name: String,
        val boosted: Boolean = false,
        val outside: Boolean = false,
    )

    private fun arrange(
        cards: List<Card>,
        start: Int = 0,
        limit: Int = cards.size,
    ) = SwipeDeckPlacement.arrange(
        items = cards,
        limit = limit,
        startPosition = start,
        isBoosted = { it.boosted },
        isOutside = { it.outside },
    )

    @Test
    fun unboostedCardsKeepTheirOrderFromAnyStartAndPageSize() {
        // S2-3 review: the layout never reorders unboosted cards, so two of them are in the same relative
        // order on any page, from any deck position (only boosted cards take absolute slots).
        val regular = (1..20).map { Card("r$it") }
        val boosted = (1..4).map { Card("b$it", boosted = true) }
        val mixed = regular.take(7) + boosted.take(2) + regular.drop(7) + boosted.drop(2)
        listOf(0, 1, 3, 7).forEach { start ->
            listOf(5, 7, 10, 30).forEach { limit ->
                val page = arrange(mixed, start = start, limit = limit)
                val unboosted = page.filterNot { it.boosted }
                assertEquals(regular.take(unboosted.size), unboosted, "start $start, limit $limit")
            }
        }
    }

    @Test
    fun boostCapCountsFromTheDeckPosition() {
        val cards = (1..10).map { Card("r$it") } + (1..3).map { Card("b$it", boosted = true) }
        // A page starting at deck position 10: the boost slots are positions 12 and 16 (indexes 2 and 6).
        val page = arrange(cards, start = 10)
        assertEquals(listOf(2, 6), page.indices.filter { page[it].boosted }.take(2))
    }

    @Test
    fun aRelaxedBoostedCardWaitsForTheInFilterCards() {
        val cards = listOf(Card("r1"), Card("r2"), Card("b-out", boosted = true, outside = true), Card("x1", outside = true), Card("x2", outside = true))
        val page = arrange(cards)
        // Slot 0 is a boost slot, but the boosted card is relaxed and in-filter cards remain.
        assertEquals(listOf("r1", "r2", "x1", "x2", "b-out"), page.map { it.name })
    }

    @Test
    fun ladderRelaxesOneRungAtATimeAndNeverALock() {
        val filters = DiscoveryFilters(minimumAge = 30, maximumAge = 35, intents = setOf("dating"), verifiedOnly = true, verifiedCouplesOnly = true)
        val steps = SwipeDeckRelaxation.steps(filters, radiusMeters = 25_000, maxRadiusMeters = 500_000, dealbreakers = emptySet())
        assertEquals(
            listOf(SwipeDeckRelaxation.AGE_3, SwipeDeckRelaxation.AGE_6, SwipeDeckRelaxation.LOOKING_FOR, SwipeDeckRelaxation.VERIFIED_AND_WHO, SwipeDeckRelaxation.RADIUS),
            steps.map { it.key },
        )
        assertEquals(27 to 38, steps[0].filters.minimumAge to steps[0].filters.maximumAge)
        assertEquals(24 to 41, steps[1].filters.minimumAge to steps[1].filters.maximumAge)
        assertTrue(steps.all { it.filters.verifiedCouplesOnly })
        assertEquals(50_000, steps.last().radiusMeters)
        assertTrue(steps.dropLast(1).all { it.radiusMeters == 25_000 })

        val locked =
            SwipeDeckRelaxation.steps(
                filters,
                radiusMeters = 25_000,
                maxRadiusMeters = 500_000,
                dealbreakers = setOf(SwipeDealbreakerKey.AGE, SwipeDealbreakerKey.INTENTS, SwipeDealbreakerKey.VERIFIED, SwipeDealbreakerKey.DISTANCE),
            )
        assertTrue(locked.isEmpty(), "locked filters relaxed: ${locked.map { it.key }}")
    }

    @Test
    fun ageNeverWidensPastTheBounds() {
        val steps = SwipeDeckRelaxation.steps(DiscoveryFilters(minimumAge = 20, maximumAge = 97), 25_000, 25_000, emptySet())
        assertEquals(18 to 99, steps.last().filters.minimumAge to steps.last().filters.maximumAge)
    }
}
