package com.pynapli.server.swipe

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** S2-3b: the newest Pineapple cards open the page (at most three); boost slots continue after them. */
class SwipeDeckPineapplePlacementTest {
    private data class Card(
        val name: String,
        val boosted: Boolean = false,
        val pineappleAt: Instant? = null,
    )

    private fun at(minute: Long): Instant = Instant.parse("2026-12-02T12:00:00Z").plusSeconds(minute * 60)

    private fun arrange(
        cards: List<Card>,
        start: Int = 0,
        limit: Int = cards.size,
    ): List<String> {
        val page =
            SwipeDeckPlacement.arrange(
                items = cards,
                limit = limit,
                startPosition = start,
                isBoosted = { it.boosted },
                pineappleLikedAt = { it.pineappleAt },
            )
        return page.map { it.name }
    }

    @Test
    fun theNewestThreePineappleCardsOpenThePageAndTheRestKeepTheirPlace() {
        val cards =
            listOf(
                Card("r1"),
                Card("p-old", pineappleAt = at(1)),
                Card("r2"),
                Card("r3"),
                Card("p-new", pineappleAt = at(9)),
                Card("r4"),
                Card("p-mid", pineappleAt = at(5)),
                Card("r5"),
                Card("p-oldest", pineappleAt = at(0)),
                Card("r6"),
            )

        assertEquals(
            listOf("p-new", "p-mid", "p-old", "r1", "r2", "r3", "r4", "r5", "p-oldest", "r6"),
            arrange(cards),
        )
    }

    @Test
    fun boostSlotsContinueFromTheDeckPositionAfterThePineappleFront() {
        val cards =
            listOf(Card("p1", pineappleAt = at(1))) +
                (1..8).map { Card("r$it") } +
                listOf(Card("b1", boosted = true), Card("b2", boosted = true))

        // Positions 0 (Pineapple), then the one-in-four slots at 4 and 8.
        assertEquals(listOf("p1", "r1", "r2", "r3", "b1", "r4", "r5", "r6", "b2", "r7"), arrange(cards, limit = 10))
    }

    @Test
    fun aBoostedPineappleCardCountsAsAPineappleCard() {
        val cards = listOf(Card("r1"), Card("r2"), Card("bp", boosted = true, pineappleAt = at(1)), Card("r3"), Card("r4"), Card("b1", boosted = true))

        assertEquals(listOf("bp", "r1", "r2", "r3", "b1", "r4"), arrange(cards))
    }

    @Test
    fun aShortPageTakesNoMorePineappleCardsThanItHolds() {
        val cards = (1..5).map { Card("p$it", pineappleAt = at(it.toLong())) } + Card("r1")

        assertEquals(listOf("p5", "p4"), arrange(cards, limit = 2))
        assertEquals(listOf("p5", "p4", "p3", "p1", "p2", "r1"), arrange(cards))
    }

    @Test
    fun withoutPineappleCardsTheLayoutIsUnchanged() {
        val cards = (1..6).map { Card("r$it") } + Card("b1", boosted = true)

        assertEquals(listOf("b1", "r1", "r2", "r3", "r4", "r5"), arrange(cards, limit = 6))
    }
}
