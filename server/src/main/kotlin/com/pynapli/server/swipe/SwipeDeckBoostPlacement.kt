package com.pynapli.server.swipe

import java.time.LocalDate
import java.util.UUID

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
 * full layout, with the S2-3 liker mix, is [SwipeDeckPlacement].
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
            likerSlots = null,
            isBoosted = { it.isBoosted },
            likerLift = { 0 },
        )
}

/**
 * The page layout of a Swipe deck (S2-3): boost slots, then the bounded "they liked you" mix, then
 * everyone else in natural order. Positions are DECK positions (the page's start position plus the
 * index), so both caps hold across pages and across the relaxed append.
 *
 * Three queues, each in the order given:
 *  - boosted: only at boost slots (deck position % [BOOST_SLOT_EVERY] == 0): at most one in four;
 *  - lift candidates ([likerLift] > 0: someone who liked (1) or Pineapple-liked (2) the viewer and sits
 *    past the page window in natural order): only at [SwipeLikerSlots] (at most one in any five
 *    consecutive deck positions, seeded per viewer and day), Pineapple Likes first. A boost slot wins a
 *    collision; a row both boosted and a liker counts as boosted only;
 *  - everyone else (including likers inside the page window: they keep their natural place).
 *
 * S2-3 review B1: with [visibleKey] (relaxation rung, tier, soft score, public distance band or
 * "hidden": everything the card shows that the order depends on), a liker is lifted only into its own
 * visible group: its key must equal the key of the next regular card or of the last regular card already
 * placed. Natural order is sorted by that key, so the lifted card never sits out of order against what
 * the cards around it show (a "20 km" card among "1 km" ones, a photo-less card ahead of photo cards, an
 * age outside one rung among another's). This is also the page's last regular card's group, since a lift
 * candidate sits past the window. A candidate that fits nowhere is not dealt on this page (it comes in
 * natural order later). Without [visibleKey], no group rule (the Boost-only layout, unit tests).
 *
 * A lifted card from outside the viewer's filters ([isOutside], the relaxed rungs) waits until the
 * in-filter regular cards are gone, so a Boost or a like never lifts a relaxed card above them. Once no
 * regular card is left, the remaining boosted (and lift candidates that still fit their group) follow in
 * order rather than leaving the deck short.
 */
internal object SwipeDeckPlacement {
    const val BOOST_SLOT_EVERY: Int = 4

    fun <T> arrange(
        items: List<T>,
        limit: Int,
        startPosition: Int,
        likerSlots: SwipeLikerSlots?,
        isBoosted: (T) -> Boolean,
        likerLift: (T) -> Int,
        isOutside: (T) -> Boolean = { false },
        visibleKey: ((T) -> Any)? = null,
    ): List<T> {
        if (limit <= 0 || items.isEmpty()) return emptyList()
        val boosted = ArrayDeque(items.filter(isBoosted))
        val likers =
            items
                .filter { !isBoosted(it) && likerLift(it) > 0 }
                // Stable: in-filter before relaxed, then Pineapple Likes before likes, then as given.
                .sortedWith(compareBy<T>({ isOutside(it) }, { -likerLift(it) }))
                .toMutableList()
        val regular = ArrayDeque(items.filter { !isBoosted(it) && likerLift(it) <= 0 })
        val page = ArrayList<T>(minOf(limit, items.size))
        // The visible key of the last regular card placed (only read once one is placed).
        var lastRegularKey: Any? = null
        var placedRegular = false

        // A lifted card from the relaxed rungs may not jump in-filter regular cards.
        fun outsideOk(card: T): Boolean = !isOutside(card) || regular.isEmpty() || isOutside(regular.first())

        fun liftableBoosted(): Boolean = boosted.isNotEmpty() && outsideOk(boosted.first())

        // The first lift candidate (in queue order) that may go here, or -1.
        fun liftableLiker(): Int =
            likers.indexOfFirst { card ->
                outsideOk(card) &&
                    if (visibleKey == null) {
                        true
                    } else {
                        val key = visibleKey(card)
                        (regular.isNotEmpty() && key == visibleKey(regular.first())) ||
                            (placedRegular && key == lastRegularKey)
                    }
            }

        while (page.size < limit) {
            val position = startPosition + page.size
            if (regular.isEmpty()) {
                if (boosted.isNotEmpty()) {
                    page += boosted.removeFirst()
                    continue
                }
                val liker = liftableLiker()
                if (liker < 0) break
                page += likers.removeAt(liker)
                continue
            }
            if (position % BOOST_SLOT_EVERY == 0 && liftableBoosted()) {
                page += boosted.removeFirst()
                continue
            }
            if (likerSlots?.isSlot(position) == true) {
                val liker = liftableLiker()
                if (liker >= 0) {
                    page += likers.removeAt(liker)
                    continue
                }
            }
            val next = regular.removeFirst()
            if (visibleKey != null) lastRegularKey = visibleKey(next)
            placedRegular = true
            page += next
        }
        return page
    }
}

/**
 * The deck positions where a lifted liker may go (S2-3, "they liked you" mix). Positions are split into
 * blocks of [BLOCK]; each block has one candidate slot at an offset drawn from a hash of the viewer, the
 * rotation day and the block. A slot is usable only when its offset is not below the previous block's,
 * so two usable slots are always at least [BLOCK] apart: at most one lifted liker in any five
 * consecutive cards (about one in eight on average), at positions no fixed pattern predicts. Stable for
 * a viewer within a day, so paging is consistent.
 */
internal class SwipeLikerSlots(
    private val viewerUserId: UUID,
    private val rotationDay: LocalDate,
) {
    fun isSlot(position: Int): Boolean {
        if (position < 0) return false
        val block = position / BLOCK
        val offset = offset(block)
        if (position != block * BLOCK + offset) return false
        return block == 0 || offset >= offset(block - 1)
    }

    private fun offset(block: Int): Int {
        // Keyed (SwipeRankingKey): a client can't compute its own liker slots.
        val digest = SwipeRankingKey.hmac("swipe-liker-slot:$viewerUserId:$rotationDay:$block")
        val value =
            ((digest[0].toInt() and 0xff) shl 24) or
                ((digest[1].toInt() and 0xff) shl 16) or
                ((digest[2].toInt() and 0xff) shl 8) or
                (digest[3].toInt() and 0xff)
        return Math.floorMod(value, BLOCK)
    }

    companion object {
        const val BLOCK: Int = 5
    }
}
