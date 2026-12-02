package com.pynapli.server.swipe

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * S2-3 rotating order. The deck's tiebreak (`pynapli_order_tiebreak`, md5 of seed and candidate id) is
 * seeded per viewer and UTC day instead of per cell, so two viewers in one cell see different orders
 * among equals, a returning viewer gets a fresh order each day, and the order is stable within the day
 * (paging stays consistent). The day is the deck session's `generatedAt` day, so a deck dealt before
 * midnight keeps its order on the pages after it.
 *
 * A Psync deck is one deck shared by two partners: its seed uses the smaller of the two ids, so it does
 * not depend on which partner asked.
 *
 * The hidden-distance placement bucket keeps its cell seed (L-08): nothing about location privacy
 * changes.
 */
internal object SwipeDeckRotation {
    fun day(at: Instant): LocalDate = LocalDate.ofInstant(at, ZoneOffset.UTC)

    fun seed(
        viewerUserId: UUID,
        coViewerUserId: UUID?,
        day: LocalDate,
    ): String {
        val owner =
            if (coViewerUserId == null) {
                viewerUserId
            } else {
                minOf(viewerUserId.toString(), coViewerUserId.toString()).let(UUID::fromString)
            }
        // Keyed (SwipeRankingKey): the order can't be recomputed outside the server, so a lifted liker
        // can't be spotted as out of place.
        return "deck:" + SwipeRankingKey.hmacHex("order:$owner:$day")
    }
}
