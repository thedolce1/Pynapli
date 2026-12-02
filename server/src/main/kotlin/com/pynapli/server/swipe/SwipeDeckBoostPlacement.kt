package com.pynapli.server.swipe

import java.time.Instant

/**
 * Where boosted people go in a Swipe deck page (MONETIZATION_SPEC "Boost", SWIPE_IMPLEMENTATION_SPEC
 * "Boost / Super Boost"). The rank query brings every eligible boosted candidate inside the radius
 * step into the candidate set, however far down the ordinary order they sit; this lays out the page:
 *
 *  - While any unboosted card is left, boosted cards go only in the boost slots: the first card of
 *    every [SLOT_EVERY] (positions 0, 4, 8, ...), in their natural order. So a page holds at most
 *    one boosted card in every four, whether the Boost lifted them or they were near anyway.
 *  - The one exception: once no unboosted card is left, the remaining boosted ones follow in order
 *    rather than leaving the deck short.
 *
 * Input rows must be in natural order (tier, soft score, coarse distance bucket, tiebreak) and already
 * stripped of the viewer's exclusions (swiped, dealt earlier in this session, blocked, self). The
 * layout from any deck position, with the relaxed rungs, is [SwipeDeckPlacement].
 */
internal object SwipeDeckBoostPlacement {
    const val SLOT_EVERY: Int = SwipeDeckPlacement.BOOST_SLOT_EVERY

    fun arrange(
        rows: List<DeckRankRow>,
        limit: Int,
    ): List<DeckRankRow> =
        SwipeDeckPlacement.arrange(
            items = rows,
            limit = limit,
            startPosition = 0,
            isBoosted = { it.isBoosted },
        )
}

/**
 * The page layout of a Swipe deck (S2-3): boost slots, then everyone else in natural order. Positions
 * are DECK positions (the page's start position plus the index), so the one-in-four Boost cap holds
 * across pages and across the relaxed append.
 *
 *  - boosted: only at boost slots (deck position % [BOOST_SLOT_EVERY] == 0), in natural order;
 *  - everyone else in natural order, untouched: the unboosted cards keep exactly the relative order the
 *    rank gave them (S2-3 review: every sort key is a function of the viewer, the day and that card
 *    alone, so two cards are in the same order in every session that day). Nothing else moves a card
 *    but the disclosed Pineapple front below: ordinary likes never do.
 *
 * A boosted card from outside the viewer's filters ([isOutside], the relaxed rungs) waits until the
 * in-filter regular cards are gone, so a Boost never lifts a relaxed card above them. Once no regular
 * card is left, the remaining boosted follow in order rather than leaving the deck short.
 *
 * S2-3b, the disclosed exception ([SwipeDeckPineapple]): cards with a live Pineapple Like on the viewer
 * ([pineappleLikedAt] non-null; only ever set on the viewer's own filters) open the page, newest
 * Pineapple Like first (ties in natural order), at most [SwipeDeckPineapple.FRONT_MAX]. A card that is
 * both boosted and a Pineapple card counts as a Pineapple card. The layout above then continues from
 * the next deck position, so the boost slots keep their one-in-four rule for the rest of the page. Any
 * other Pineapple card keeps its natural place.
 */
internal object SwipeDeckPlacement {
    const val BOOST_SLOT_EVERY: Int = 4

    fun <T> arrange(
        items: List<T>,
        limit: Int,
        startPosition: Int,
        isBoosted: (T) -> Boolean,
        isOutside: (T) -> Boolean = { false },
        pineappleLikedAt: (T) -> Instant? = { null },
    ): List<T> {
        if (limit <= 0 || items.isEmpty()) return emptyList()
        // S2-3b: the newest Pineapple cards open the page (ties in natural order).
        val front =
            items.indices
                .filter { pineappleLikedAt(items[it]) != null }
                .sortedWith(compareByDescending<Int> { pineappleLikedAt(items[it]) }.thenBy { it })
                .take(minOf(SwipeDeckPineapple.FRONT_MAX, limit))
        val frontIndexes = front.toSet()
        val rest = items.filterIndexed { index, _ -> index !in frontIndexes }
        val page = ArrayList<T>(minOf(limit, items.size))
        front.forEach { page += items[it] }
        val boosted = ArrayDeque(rest.filter(isBoosted))
        val regular = ArrayDeque(rest.filterNot(isBoosted))

        // A boosted card from the relaxed rungs may not jump in-filter regular cards.
        fun liftableBoosted(): Boolean = boosted.isNotEmpty() && (!isOutside(boosted.first()) || regular.isEmpty() || isOutside(regular.first()))

        while (page.size < limit) {
            val position = startPosition + page.size
            if (regular.isEmpty()) {
                if (boosted.isEmpty()) break
                page += boosted.removeFirst()
                continue
            }
            if (position % BOOST_SLOT_EVERY == 0 && liftableBoosted()) {
                page += boosted.removeFirst()
                continue
            }
            page += regular.removeFirst()
        }
        return page
    }
}
