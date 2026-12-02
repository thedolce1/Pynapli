package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** S2-3: the liker mix, the Boost cap from any deck position, and the relaxation ladder. */
class SwipeDeckPlacementTest {
    private data class Card(
        val name: String,
        val boosted: Boolean = false,
        val liker: Int = 0,
        val outside: Boolean = false,
    )

    private val viewer = UUID.fromString("00000000-0000-0000-0000-000000000abc")
    private val day = LocalDate.parse("2026-12-02")

    private fun arrange(
        cards: List<Card>,
        start: Int = 0,
        slots: SwipeLikerSlots? = SwipeLikerSlots(viewer, day),
    ) = SwipeDeckPlacement.arrange(
        items = cards,
        limit = cards.size,
        startPosition = start,
        likerSlots = slots,
        isBoosted = { it.boosted },
        likerLift = { it.liker },
        isOutside = { it.outside },
    )

    @Test
    fun likerSlotsAreAtLeastFiveApartAndUsedOften() {
        val slots = SwipeLikerSlots(viewer, day)
        val positions = (0 until 5_000).filter(slots::isSlot)
        positions.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= SwipeLikerSlots.BLOCK, "slots $a and $b") }
        // About one in eight on average; never more than one in five.
        assertTrue(positions.size in 450..1_000, "slot count ${positions.size}")
    }

    @Test
    fun likerSlotsRotateByViewerAndDay() {
        val today = (0 until 200).filter(SwipeLikerSlots(viewer, day)::isSlot)
        val tomorrow = (0 until 200).filter(SwipeLikerSlots(viewer, day.plusDays(1))::isSlot)
        val someoneElse = (0 until 200).filter(SwipeLikerSlots(UUID.randomUUID(), day)::isSlot)
        assertNotEquals(today, tomorrow)
        assertNotEquals(today, someoneElse)
    }

    @Test
    fun likersGoOnlyInLikerSlotsPineappleFirst() {
        val cards = (1..40).map { Card("r$it") } + Card("like1", liker = 1) + Card("pine", liker = 2) + Card("like2", liker = 1)
        val slots = SwipeLikerSlots(viewer, day)
        val page = arrange(cards, slots = slots).take(30)
        val likerPositions = page.indices.filter { page[it].liker > 0 }
        assertTrue(likerPositions.isNotEmpty())
        likerPositions.forEach { assertTrue(slots.isSlot(it), "liker at non-slot $it") }
        assertEquals("pine", page[likerPositions.first()].name)
    }

    @Test
    fun boostCapCountsFromTheDeckPosition() {
        val cards = (1..10).map { Card("r$it") } + (1..3).map { Card("b$it", boosted = true) }
        // A page starting at deck position 10: the boost slots are positions 12 and 16 (indexes 2 and 6).
        val page = arrange(cards, start = 10, slots = null)
        assertEquals(listOf(2, 6), page.indices.filter { page[it].boosted }.take(2))
    }

    @Test
    fun aRelaxedBoostedCardWaitsForTheInFilterCards() {
        val cards = listOf(Card("r1"), Card("r2"), Card("b-out", boosted = true, outside = true), Card("x1", outside = true), Card("x2", outside = true))
        val page = arrange(cards, slots = null)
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
