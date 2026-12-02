package com.pynapli.server.swipe

import java.security.MessageDigest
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
 * index), so both caps hold across pages and across the relaxed append (SwipeDeckQueryAction lays out
 * the merged strict + relaxed list once, from the page's start position).
 *
 * Three queues, each in the order given:
 *  - boosted: only at boost slots (deck position % [BOOST_SLOT_EVERY] == 0): at most one in four;
 *  - lifted likers ([likerLift] > 0: someone who liked (1) or Pineapple-liked (2) the viewer and sits
 *    beyond this page in natural order): only at [SwipeLikerSlots] (at most one in any five consecutive
 *    deck positions, seeded per viewer and day), Pineapple Likes first. A boost slot wins a collision;
 *    a row both boosted and a liker counts as boosted only;
 *  - everyone else (including likers already inside the page in natural order: they keep their place).
 * A lifted card from outside the viewer's filters ([isOutside], the relaxed append) waits until the
 * in-filter regular cards are gone, so a Boost or a like never lifts a relaxed card above them. Once no
 * regular card is left, the remaining boosted then lifted likers follow in order (as the Boost rule
 * always did) rather than leaving the deck short.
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
    ): List<T> {
        if (limit <= 0 || items.isEmpty()) return emptyList()
        val boosted = ArrayDeque(items.filter(isBoosted))
        val likers =
            ArrayDeque(
                items
                    .filter { !isBoosted(it) && likerLift(it) > 0 }
                    // Stable: in-filter before relaxed, then Pineapple Likes before likes, then as given.
                    .sortedWith(compareBy<T>({ isOutside(it) }, { -likerLift(it) })),
            )
        val regular = ArrayDeque(items.filter { !isBoosted(it) && likerLift(it) <= 0 })
        val page = ArrayList<T>(minOf(limit, items.size))

        // A lifted card from the relaxed append may not jump in-filter regular cards.
        fun liftable(queue: ArrayDeque<T>): Boolean =
            queue.isNotEmpty() && (!isOutside(queue.first()) || regular.isEmpty() || isOutside(regular.first()))

        while (page.size < limit && (boosted.isNotEmpty() || likers.isNotEmpty() || regular.isNotEmpty())) {
            val position = startPosition + page.size
            page +=
                when {
                    regular.isEmpty() -> if (boosted.isNotEmpty()) boosted.removeFirst() else likers.removeFirst()
                    position % BOOST_SLOT_EVERY == 0 && liftable(boosted) -> boosted.removeFirst()
                    likerSlots?.isSlot(position) == true && liftable(likers) -> likers.removeFirst()
                    else -> regular.removeFirst()
                }
        }
        return page
    }

    /**
     * Which likers to lift: those (not boosted, [likerPriority] > 0) that sit beyond the first [limit]
     * unboosted rows in natural order. A liker already inside the page keeps their natural place, so
     * they carry no ordering tell at all; only the ones the page would not reach are mixed in.
     */
    fun <T> liftedLikers(
        rows: List<T>,
        limit: Int,
        isBoosted: (T) -> Boolean,
        likerPriority: (T) -> Int,
    ): Set<T> =
        rows
            .filterNot(isBoosted)
            .drop(limit.coerceAtLeast(0))
            .filter { likerPriority(it) > 0 }
            .toSet()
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
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest("swipe-liker-slot:$viewerUserId:$rotationDay:$block".toByteArray())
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
