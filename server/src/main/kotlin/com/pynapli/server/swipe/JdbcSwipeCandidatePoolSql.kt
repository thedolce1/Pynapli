package com.pynapli.server.swipe

import com.pynapli.server.discovery.CoupleVerifiedFilterSql
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.grid.GridActivitySql
import java.sql.Connection
import java.util.UUID

/**
 * S2-5: loads the SHARED, VIEWER-FREE candidate pool of [key] (SwipeCandidatePool.kt). Takes only the
 * key: no viewer id, no exclusion set, no seed but the cell's, so nothing about a viewer can reach the
 * shared value. The text is the uncached rank's own (deckCandidateJoinsSql, deckCandidateEligibilitySql,
 * RelaxLevels, GridActivitySql tiers, the same order bucket and band functions), minus every viewer rule.
 *
 * The pool is COMPLETE for the key (every rung of the key's ladder), not a window. More than [maxRows]
 * candidates returns an oversize marker with no rows: that key ranks uncached until it expires.
 *
 * S2-4a mutual match: the key carries the viewer's kinds, liker kinds, liker-linked switch, looking-for
 * and Everyone switch (tiny enumerations), so the shared eligibility applies the viewer-free parts of
 * "Who can like me" and "Matches you" here, and each row keeps `linked` (any active link) and
 * `single_match` (its single kinds meet the key's looking-for) for the per-viewer "Matches you" couple
 * decision, and `admits_single` / `admits_couple` (its likes_from admits the key's liker kinds / couples)
 * for the per-viewer "Who can like me" decision of a linked viewer (selectFromSwipePool).
 *
 * Binds, in order: cell longitude and latitude (hundredths of a degree), the hidden-bucket seed (keyed
 * from the cell, as the rank's), the padded radius twice (candidate pre-filter), "Prefer verified" twice
 * (base score, couple candidate), the mutual-match columns (looking-for twice, liker kinds), the strict-filter columns
 * (RelaxLevels without the partner gate; none on a strict key), the eligibility (widest rung's filters
 * and radius, then the key's mutual match), the strict radius (hidden pseudo-band span), then the row
 * limit (maxRows + 1).
 */
internal fun Connection.loadSwipeCandidatePool(
    key: SwipePoolKey,
    maxRows: Int,
    nowMillis: Long = System.currentTimeMillis(),
): SwipeCandidatePool {
    val filters = key.filters
    val relaxation = key.relaxation
    val widestFilters = relaxation.lastOrNull()?.filters ?: filters
    val widestRadius = (relaxation.map { it.radiusMeters } + key.radiusMeters).max()
    val paddedRadius = widestRadius + CoarseLocation.CELL_PAD_METERS
    val levels = RelaxLevels(filters, key.radiusMeters, relaxation, partnerGate = false)
    val sql =
        """
        WITH viewer_location AS (
            -- The key's cell centre, snapped by the same function the rank snaps the viewer with, so the
            -- geometry is bit-identical to the rank's (a cell centre is already on the grid).
            SELECT pynapli_location_cell(
                       ST_SetSRID(ST_MakePoint(?::double precision / 100.0, ?::double precision / 100.0), 4326)::geography
                   ) AS geom,
                   ?::text AS order_seed
        ),
        candidate_ids AS (
${CoarseLocation.nearbyIdsSql(widestRadius)}
        ),
        tier_photo_owners AS (
            ${GridActivitySql.approvedProfilePhotoOwners(candidates = "candidate_ids", tag = "tier_po")}
        ),
        candidates AS MATERIALIZED (
            SELECT u.id AS user_id,
                   p.display_age,
                   ds.show_distance,
                   coarse.distance_meters,
                   EXISTS (
                       SELECT 1
                       FROM boost_activations ba
                       WHERE ba.user_id = u.id
                         AND ba.status = 'active'
                         AND ba.ends_at > now()
                   ) AS is_boosted,
                   -- "Prefer verified", the viewer-free half: +1 when photo-verified.
                   (CASE WHEN ?::boolean AND p.verified_at IS NOT NULL THEN 1 ELSE 0 END) AS base_score,
                   -- A viewer-free superset of the couple-verified badge (CoupleVerifiedFilterSql): verified,
                   -- with an active link to a verified partner. Whether that partner is shown to a given
                   -- viewer is tested per viewer (selectFromSwipePool).
                   (CASE WHEN ?::boolean AND p.verified_at IS NOT NULL THEN EXISTS (
                       SELECT 1
                       FROM user_profile_links cc_upl
                       JOIN profiles cc_partner ON cc_partner.user_id = cc_upl.linked_user_id
                       WHERE cc_upl.user_id = u.id
                         AND cc_upl.status = 'active'
                         AND cc_upl.unlinked_at IS NULL
                         AND cc_partner.verified_at IS NOT NULL
                   ) ELSE false END) AS couple_candidate${SwipeMutualMatchSql.poolColumnsSql()},
                   ${GridActivitySql.demotedJoined(user = "u", lastActive = "tier_ula", photoOwner = "tier_photo")} AS demoted${levels.strictColumnsSql(1)}
            ${deckCandidateJoinsSql()}
            WHERE ${deckCandidateEligibilitySql()}
        )
        SELECT c.user_id,
               ${levels.relaxLevelSql("c")} AS relax_level,
               CASE WHEN c.is_boosted THEN 0 WHEN c.demoted THEN 2 ELSE 1 END AS rank_tier,
               c.base_score,
               pynapli_public_distance_m(
                   pynapli_order_bucket_m(c.show_distance, c.distance_meters, ?, v.order_seed, c.user_id)::double precision
               ) AS order_band,
               c.is_boosted,
               c.couple_candidate,
               c.linked,
               c.single_match,
               c.admits_single,
               c.admits_couple
        FROM candidates c
        CROSS JOIN viewer_location v
        LIMIT ?
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setDouble(index++, key.cellLongitude.toDouble())
        statement.setDouble(index++, key.cellLatitude.toDouble())
        statement.setString(index++, SwipeRankingKey.hmacHex("hidden:${key.cellKey}"))
        statement.setDouble(index++, paddedRadius)
        statement.setDouble(index++, paddedRadius)
        statement.setBoolean(index++, filters.verifiedPreferred)
        statement.setBoolean(index++, filters.verifiedPreferred)
        index = SwipeMutualMatchSql.bindPoolColumns(statement, this, index, key.mutual)
        // No partner gate in the pool (partnerGate = false): no viewer is bound here.
        index = levels.bindStrictColumns(statement, this, index, emptyList(), emptySet())
        index = bindDeckCandidateEligibility(statement, this, index, widestFilters, widestRadius, key.mutual)
        statement.setInt(index++, key.radiusMeters)
        statement.setInt(index++, maxRows + 1)
        statement.executeQuery().use { rs ->
            val rows = ArrayList<SwipePoolRow>()
            while (rs.next()) {
                rows +=
                    SwipePoolRow(
                        userId = rs.getObject("user_id", UUID::class.java),
                        relaxLevel = rs.getInt("relax_level"),
                        rankTier = rs.getInt("rank_tier"),
                        baseScore = rs.getInt("base_score"),
                        orderBand = rs.getInt("order_band"),
                        isBoosted = rs.getBoolean("is_boosted"),
                        coupleCandidate = rs.getBoolean("couple_candidate"),
                        linked = rs.getBoolean("linked"),
                        singleMatch = rs.getBoolean("single_match"),
                        admitsSingle = rs.getBoolean("admits_single"),
                        admitsCouple = rs.getBoolean("admits_couple"),
                    )
            }
            if (rows.size > maxRows) {
                SwipeCandidatePool(rows = emptyList(), oversize = true, loadedAtMillis = nowMillis)
            } else {
                SwipeCandidatePool(rows = rows, oversize = false, loadedAtMillis = nowMillis)
            }
        }
    }
}

/**
 * What one viewer's deck takes from a pool: the ids to re-rank ([ids]: the top of the unboosted order,
 * the top of the boosted, the live Pineapple senders) and how many unboosted / boosted rows the order
 * had (each counted up to its fetch bound), which says whether the natural order is complete.
 */
internal class SwipePoolSelection(
    val ids: Set<UUID>,
    val unboostedCount: Int,
    val boostedCount: Int,
    /** The ids picked from the top of either order (not only as a Pineapple sender). */
    val orderIds: Set<UUID> = ids,
)

/**
 * S2-5, one viewer over a shared pool: ONE statement that applies the viewer's exclusions and orders the
 * pool exactly as the uncached rank orders (relax_level, rank_tier, soft_score DESC, order_band, the
 * viewer's keyed tiebreak, id), returning:
 *  - the first [unboostedFetch] unboosted and [boostedFetch] boosted ids of that order;
 *  - the viewer's live Pineapple senders among the surviving rung-0 pool rows (the rank's own lookup:
 *    the same liveness, newest first, the same bound), so a deep sender is re-ranked too (S2-3b).
 *
 * Exclusions: self; the viewer's live decisions (the rank's viewer_swiped: one scan, a hash anti-join);
 * [excludedTargetUserIds] (dealt, blocks both ways, hides, contact blocks, unmatches; hash anti-join).
 * The couple half of "Prefer verified" runs the badge predicate (CoupleVerifiedFilterSql, with the
 * viewer and [hiddenFromViewerIds]) only for the pool's couple candidates.
 *
 * S2-4a: the viewer's side of "Matches you" and, for a linked viewer, "Who can like me" are decided in
 * `eligible` (so the Pineapple lookup and the counts see exactly the rows the rank would): a linked row
 * whose single and couple answers differ runs the partner gate for this viewer, and a row whose
 * likes_from answers differ for a linked viewer runs the reversed gate (is the viewer's partner shown to
 * that row: [likerPartnerHidesFrom]) ([SwipeMutualMatchSql.poolPerViewerSql]).
 *
 * Binds, in order: the eleven pool column arrays, the viewer (live decisions), the excluded ids, the
 * viewer (self), the mutual-match decision (SwipeMutualMatchSql.bindPoolPerViewer), the rotation seed,
 * the couple-verified predicate (on, the hidden-from array, the viewer six times), the Pineapple lookup (on/off, the viewer, its bound), the unboosted and boosted fetch.
 */
internal fun Connection.selectFromSwipePool(
    pool: List<SwipePoolRow>,
    viewerUserId: UUID,
    excludedTargetUserIds: Set<UUID>,
    hiddenFromViewerIds: Set<UUID>,
    rotationSeed: String,
    unboostedFetch: Int,
    boostedFetch: Int,
    pineappleLikes: Boolean,
    // S2-4a: this viewer's mutual match (the same one the pool key carries).
    mutual: SwipeMutualMatch,
    // S2-4a "Who can like me": whom the viewer's linked partner hides from (the reversed partner gate).
    likerPartnerHidesFrom: Set<UUID>,
): SwipePoolSelection {
    if (pool.isEmpty()) return SwipePoolSelection(emptySet(), 0, 0, emptySet())
    val sql =
        """
        WITH pool AS (
            SELECT *
            FROM unnest(
                     ?::uuid[], ?::integer[], ?::integer[], ?::integer[], ?::integer[], ?::boolean[], ?::boolean[], ?::boolean[], ?::boolean[],
                     ?::boolean[], ?::boolean[]
                 ) AS pool_row(
                     user_id, relax_level, rank_tier, base_score, order_band, is_boosted, couple_candidate, linked, single_match,
                     admits_single, admits_couple
                 )
        ),
        viewer_swiped AS MATERIALIZED (
            ${SwipeDeckViewerSql.liveDecisionTargets()}
        ),
        excluded AS MATERIALIZED (
            SELECT DISTINCT excluded_id AS user_id FROM unnest(?::uuid[]) AS excluded_row(excluded_id)
        ),
        eligible AS MATERIALIZED (
            SELECT pool.*
            FROM pool
            WHERE pool.user_id <> ?::uuid
              AND NOT ${SwipeDeckViewerSql.stillSwiped("pool.user_id")}
              AND NOT EXISTS (SELECT 1 FROM excluded x WHERE x.user_id = pool.user_id)
              -- S2-4a "Matches you" (the viewer's side) and "Who can like me", exact for this viewer.
              ${SwipeMutualMatchSql.poolPerViewerSql()}
        ),
        scored AS (
            SELECT e.user_id,
                   e.relax_level,
                   e.rank_tier,
                   e.order_band,
                   e.is_boosted,
                   e.base_score + (CASE WHEN cv.hit IS NULL THEN 0 ELSE 1 END) AS soft_score,
                   pynapli_order_tiebreak(?::text, e.user_id) AS order_tiebreak
            FROM eligible e
            -- The couple half of "Prefer verified": exactly the badge for this viewer, only for the
            -- pool's couple candidates (the pool sets none unless the key prefers verified).
            LEFT JOIN LATERAL (
                SELECT 1 AS hit
                FROM users u
                JOIN profiles p ON p.user_id = u.id
                JOIN discovery_settings ds ON ds.user_id = u.id
                WHERE e.couple_candidate
                  AND u.id = e.user_id
                  ${CoupleVerifiedFilterSql.predicate(user = "u", profile = "p", settings = "ds", viewerCount = 1)}
            ) cv ON true
        ),
        numbered AS (
            SELECT s.user_id,
                   s.is_boosted,
                   ROW_NUMBER() OVER (
                       PARTITION BY s.is_boosted
                       ORDER BY s.relax_level ASC, s.rank_tier ASC, s.soft_score DESC, s.order_band ASC, s.order_tiebreak ASC, s.user_id ASC
                   ) AS group_rank
            FROM scored s
        ),
        pineapple AS (
            SELECT pk.actor_user_id AS user_id
            FROM swipe_actions pk
            JOIN eligible pk_e ON pk_e.user_id = pk.actor_user_id AND pk_e.relax_level = 0
            LEFT JOIN travel_locations pk_tl ON pk_tl.id = pk.travel_location_id
            WHERE ${SwipeDeckViewerSql.livePineappleOnViewer()}
            ORDER BY pk.created_at DESC, pk.actor_user_id ASC
            LIMIT ?
        )
        SELECT n.user_id, n.is_boosted, FALSE AS pineapple
        FROM numbered n
        WHERE (NOT n.is_boosted AND n.group_rank <= ?)
           OR (n.is_boosted AND n.group_rank <= ?)
        UNION ALL
        SELECT pa.user_id, FALSE AS is_boosted, TRUE AS pineapple
        FROM pineapple pa
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setArray(index++, createArrayOf("uuid", pool.map { it.userId }.toTypedArray()))
        statement.setArray(index++, createArrayOf("int4", pool.map { it.relaxLevel }.toTypedArray()))
        statement.setArray(index++, createArrayOf("int4", pool.map { it.rankTier }.toTypedArray()))
        statement.setArray(index++, createArrayOf("int4", pool.map { it.baseScore }.toTypedArray()))
        statement.setArray(index++, createArrayOf("int4", pool.map { it.orderBand }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.isBoosted }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.coupleCandidate }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.linked }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.singleMatch }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.admitsSingle }.toTypedArray()))
        statement.setArray(index++, createArrayOf("bool", pool.map { it.admitsCouple }.toTypedArray()))
        // viewer_swiped, excluded, self.
        statement.setObject(index++, viewerUserId)
        statement.setArray(index++, createArrayOf("uuid", excludedTargetUserIds.toTypedArray()))
        statement.setObject(index++, viewerUserId)
        index = SwipeMutualMatchSql.bindPoolPerViewer(statement, this, index, mutual, viewerUserId, hiddenFromViewerIds, likerPartnerHidesFrom)
        // scored: the tiebreak seed, then the couple-verified badge predicate (always on here: the pool
        // flags candidates only when the key prefers verified).
        statement.setString(index++, rotationSeed)
        index = CoupleVerifiedFilterSql.bind(statement, this, index, true, viewerUserId, hiddenFromViewerIds)
        // pineapple: on/off, the viewer, the bound.
        statement.setBoolean(index++, pineappleLikes)
        statement.setObject(index++, viewerUserId)
        statement.setInt(index++, SwipeDeckPineapple.LOOKUP_LIMIT)
        statement.setInt(index++, unboostedFetch)
        statement.setInt(index++, boostedFetch)
        statement.executeQuery().use { rs ->
            val ids = LinkedHashSet<UUID>()
            val orderIds = HashSet<UUID>()
            var unboosted = 0
            var boosted = 0
            while (rs.next()) {
                val id = rs.getObject("user_id", UUID::class.java)
                ids += id
                if (!rs.getBoolean("pineapple")) {
                    orderIds += id
                    if (rs.getBoolean("is_boosted")) boosted++ else unboosted++
                }
            }
            SwipePoolSelection(ids = ids, unboostedCount = unboosted, boostedCount = boosted, orderIds = orderIds)
        }
    }
}
