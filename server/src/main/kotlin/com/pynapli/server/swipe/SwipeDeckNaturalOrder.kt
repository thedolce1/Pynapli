package com.pynapli.server.swipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * S2-3 review S3: a deck session's stored natural order (`swipe_deck_sessions.natural_order`, V145).
 *
 * Page 1 of a session ranks the whole radius once and keeps the first [WINDOW] unboosted ids and the
 * boosted in natural order, plus (S2-3b) any live Pineapple liker past the window, flagged
 * [SwipeDeckNaturalEntry.pineappleOnly]: a later page deals a flagged id only while it is still one of
 * the page's front Pineapple cards, so a rewound one never surfaces out of its distance band. A later
 * page sees no NEW Pineapple Like from outside the stored ids until the next whole-radius rank. Later pages re-rank only the ids still left (SwipeDeckQueryAction): the
 * forced-id rank re-applies every eligibility rule, filter and exclusion (swiped, blocks both ways,
 * hides, contact blocks, unmatches, dealt in this session) to those ids, so nothing stale is dealt; only the candidate scan over the radius is saved. The whole
 * radius is ranked again when the list runs out. The deck order is deterministic per viewer and day
 * (every sort key is a function of that one card), so a re-rank of the stored ids puts them in the same
 * relative order a fresh rank would.
 *
 * Per viewer and session only, never shared across viewers; pruned with its session.
 *
 * @property cellKey the viewer cell (or browsed cell) the order was ranked from, keyed
 *   (`SwipeRankingKey.hmacHex("cell:...")`, never a readable location); another cell ranks again.
 * @property complete the list holds everyone the rank could deal (no window cut it).
 * @property relaxed the list was ranked with the relaxation ladder (its re-ranks use the ladder too).
 */
internal data class SwipeDeckNaturalOrder(
    val entries: List<SwipeDeckNaturalEntry>,
    val cellKey: String?,
    val complete: Boolean,
    val relaxed: Boolean,
) {
    fun encode(): String =
        buildJsonObject {
            put("v", 2)
            put("cell", cellKey)
            put("complete", complete)
            put("relaxed", relaxed)
            put("ids", JsonArray(entries.map { JsonPrimitive(it.userId.toString()) }))
            put("boosted", JsonArray(entries.map { JsonPrimitive(it.boosted) }))
            // S2-3b review: optional; an order stored before it decodes as all false.
            put("pineappleOnly", JsonArray(entries.map { JsonPrimitive(it.pineappleOnly) }))
        }.toString()

    companion object {
        /** Unboosted ids kept per rank (the boosted come along, bounded by the rank's boosted window). */
        const val WINDOW: Int = 200

        /**
         * Null for anything unreadable: the page then simply ranks the whole radius again. A v1 order
         * (a readable cell, rungs) still decodes, but its cell never equals a keyed one, so it ranks again.
         */
        fun decode(json: String): SwipeDeckNaturalOrder? =
            runCatching {
                val root = Json.parseToJsonElement(json).jsonObject
                val ids = root.getValue("ids").jsonArray.map { UUID.fromString(it.jsonPrimitive.content) }
                val boosted = root.getValue("boosted").jsonArray.map { it.jsonPrimitive.boolean }
                require(ids.size == boosted.size)
                val pineappleOnly = root["pineappleOnly"]?.jsonArray?.map { it.jsonPrimitive.boolean }
                require(pineappleOnly == null || pineappleOnly.size == ids.size)
                SwipeDeckNaturalOrder(
                    entries =
                        ids.indices.map {
                            SwipeDeckNaturalEntry(ids[it], boosted[it], pineappleOnly = pineappleOnly?.get(it) ?: false)
                        },
                    cellKey = root["cell"]?.jsonPrimitive?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content,
                    complete = root.getValue("complete").jsonPrimitive.boolean,
                    relaxed = root.getValue("relaxed").jsonPrimitive.boolean,
                )
            }.getOrNull()
    }
}
