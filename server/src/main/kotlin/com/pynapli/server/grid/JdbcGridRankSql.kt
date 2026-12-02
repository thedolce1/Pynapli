package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.location.viewerCenterGeomSql
import com.pynapli.server.profiling.profileCount
import java.sql.Connection
import java.util.UUID

/**
 * Cacheable RANK phase of the Grid query. Returns a WINDOW of ranked candidate
 * identity rows (user_id + the cheap ranking / keyset-cursor fields), ordered by
 * the SAME keyset order as the original single query
 * (boost_bucket ASC, order bucket ASC, order_tiebreak ASC, user_id ASC), with NO cursor
 * WHERE clause and LIMIT = [limit] (the caller passes the window size). `boost_bucket` is the rank
 * tier: 0 boosted, 1 normal, 2 demoted (GridActivitySql.demoted); the column keeps its name so
 * cursors and cached windows issued before the tier existed still decode.
 *
 * When [userSpecificViewerId] is null the query is EXCLUSION-FREE: no viewer-self
 * filter and no per-viewer block subquery, so the window can be cached and shared
 * across viewers in the same coarse location + filter class. When it is non-null
 * (uncached bypass paths) the self filter and the per-viewer block subquery are
 * applied inline. The linkedOnly predicate is viewer-specific (the partner must be
 * shown to THIS viewer) and only ever runs uncached (isGridRankCacheEligible).
 *
 * Filter-class predicates (age/gender/relationship/verified/lifestyle/logistics/
 * tonight/intents/linkedOnly) stay in this SQL because they define the cache
 * class. Only per-viewer IDENTITY exclusions move out.
 *
 * Dense pre-cut (2026-12-01): with [precut] on (the default) the rank first runs over a cut holding
 * the smallest order keys near the viewer and returns it only when it provably equals the full rank's rows; otherwise it
 * runs the full rank, unchanged. See [rankWithPrecut]. `precut = false` is the reference path tests
 * compare against.
 */
internal fun Connection.queryGridRank(
    viewerUserId: UUID,
    radiusMeters: Int,
    limit: Int,
    filters: DiscoveryFilters,
    userSpecificViewerId: UUID?,
    orderSeed: String,
    cursor: GridCursorAnchor? = null,
    // People hiding from the viewer (contact blocks): never counted as a shown partner (linkedOnly).
    hiddenFromViewerIds: Set<UUID> = emptySet(),
    // G3-C "Browse a city": replaces the viewer's centre (never anyone else's), so the browser is
    // ranked from the destination but never appears there.
    browseCenter: BrowseCenter? = null,
    precut: Boolean = true,
): List<GridRankRow> =
    queryGridRankTraced(
        viewerUserId = viewerUserId,
        radiusMeters = radiusMeters,
        limit = limit,
        filters = filters,
        userSpecificViewerId = userSpecificViewerId,
        orderSeed = orderSeed,
        cursor = cursor,
        hiddenFromViewerIds = hiddenFromViewerIds,
        browseCenter = browseCenter,
        precut = precut,
    ).rows

/** Which pass produced a rank: a certified dense pre-cut, or the full rank over everyone in the radius. */
internal enum class GridRankPass { PRECUT, FULL }

/**
 * [queryGridRank] plus how it was answered: on a cut pass, [cutKm] is the scan radius in whole km and
 * [cutSize] how many candidates the rank joins ran over. For tests and profiling.
 */
internal data class GridRankResult(
    val rows: List<GridRankRow>,
    val pass: GridRankPass,
    val cutKm: Int? = null,
    val cutSize: Int? = null,
)

/** [queryGridRank], also saying which pass answered it. */
internal fun Connection.queryGridRankTraced(
    viewerUserId: UUID,
    radiusMeters: Int,
    limit: Int,
    filters: DiscoveryFilters,
    userSpecificViewerId: UUID?,
    orderSeed: String,
    cursor: GridCursorAnchor? = null,
    hiddenFromViewerIds: Set<UUID> = emptySet(),
    browseCenter: BrowseCenter? = null,
    precut: Boolean = true,
): GridRankResult {
    val args =
        GridRankArgs(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            limit = limit,
            filters = filters,
            userSpecificViewerId = userSpecificViewerId,
            orderSeed = orderSeed,
            cursor = cursor,
            hiddenFromViewerIds = hiddenFromViewerIds,
            browseCenter = browseCenter,
        )
    // The pre-cut is exact only if its statements read ONE snapshot (review 2026-12-01: under READ
    // COMMITTED a viewer moving, or a far member boosting, between the cut and the rank could leave
    // holes in the page). withPinnedJoinOrder gives a REPEATABLE READ snapshot only when it owns the
    // transaction; inside a caller's transaction the full rank runs (one statement, always complete).
    val ownsTransaction = autoCommit
    return withPinnedJoinOrder {
        val cut = if (precut && ownsTransaction) rankWithPrecut(args) else null
        if (cut != null) {
            profileCount("grid.rank.precut")
            cut
        } else {
            if (precut) profileCount("grid.rank.precutFull")
            GridRankResult(rows = runGridRank(args, cutIds = null), pass = GridRankPass.FULL)
        }
    }
}

private data class GridRankArgs(
    val viewerUserId: UUID,
    val radiusMeters: Int,
    val limit: Int,
    val filters: DiscoveryFilters,
    val userSpecificViewerId: UUID?,
    val orderSeed: String,
    val cursor: GridCursorAnchor?,
    val hiddenFromViewerIds: Set<UUID>,
    val browseCenter: BrowseCenter?,
)

/**
 * The first cut holds the [PRECUT_HEADROOM] x limit smallest order keys near the viewer, so after the
 * usual eligibility and filter losses it still fills the window. Each failed pass multiplies it by
 * [PRECUT_GROWTH]; after [PRECUT_MAX_PASSES] the full rank runs.
 */
internal const val PRECUT_HEADROOM: Int = 4
internal const val PRECUT_GROWTH: Int = 4
internal const val PRECUT_MAX_PASSES: Int = 3

/** A cut: every candidate whose (order bucket, tiebreak) is below ([boundBucket], [boundTiebreak]), plus boosts. */
private class GridPrecut(
    val boundBucket: Int,
    val boundTiebreak: Long,
    val ids: List<UUID>,
)

/**
 * Dense pre-cut. The keyset order is (tier, order bucket, tiebreak, id), where the order bucket is the
 * whole-km cell-to-cell distance for people who show distance and a location-independent pseudo-random
 * km for people who hide it (V95), and the tiebreak is md5 of the viewer-cell seed and the id. None of
 * these depends on who else is ranked, so they can be computed for a member without the rank's joins.
 *
 * A pass picks K, the km bucket of the n-th nearest home (a GiST nearest-first walk of n entries), and a
 * key bound B = the n-th smallest (bucket, tiebreak) among homes and Travel points within K km + cell
 * slack (computed with no joins: [selectPrecut]), never above (K km, 0). The cut set C is everyone in
 * that scan with key below B, every boosted member in the radius, and every hidden-distance member in
 * the radius with key below B. Anyone outside C is not boosted and has key >= B, because a member who
 * shows distance with key below B has a bucket under K and so is in the scan, keyed exactly. The rank
 * SQL runs unchanged over C, and a returned row is exact when every outsider sorts after it: tier < m,
 * or tier = m with key below B, where m (the lowest tier an outsider after the cursor can have) is 1, or
 * 2 when the cursor is already in tier 2 or a probe shows no outsider can be tier 1
 * ([hasTierOneCandidateOutsideCut]). A pass is accepted only when it fills [GridRankArgs.limit] rows and
 * its LAST row is exact (the order is monotone in that test); a short pass is never accepted, since a
 * short window means "this is everyone". The key bound (not a km cut) is what keeps a metro packed into
 * one cell bounded: bucket 0 is cut by tiebreak, exactly where the full rank's order would cut it.
 * Returns null when no cut applies or none certified, and the caller runs the full rank.
 */
private fun Connection.rankWithPrecut(args: GridRankArgs): GridRankResult? {
    if (args.limit <= 0) return null
    // The largest scan strictly inside the radius; on a 250/500 km step at most 100 km, which keeps the
    // scan inside the uncapped 100 km part of the wide pre-filter.
    val maxCutKm = (minOf(args.radiusMeters, CoarseLocation.WIDE_RADIUS_ABOVE_METERS + 1) - 1) / 1_000
    if (maxCutKm < 1) return null
    val cursor = args.cursor
    // Outsiders are never boosted; after a tier-2 cursor every outsider still to come is tier 2.
    val lowestOutsiderTier = maxOf(1, cursor?.boostBucket ?: 0)
    var n = args.limit * PRECUT_HEADROOM
    repeat(PRECUT_MAX_PASSES) {
        var cutKm = nthNearestHomeKm(args, n) ?: return null
        // A deeper page needs the cursor's bucket inside the scan.
        if (cursor != null && cursor.boostBucket >= 1) cutKm = maxOf(cutKm, cursor.orderBucket / 1_000 + 1)
        if (cutKm > maxCutKm) return null
        val cut = selectPrecut(args, n, cutKm)
        val rows = runGridRank(args, cut.ids)
        if (rows.size >= args.limit) {
            val last = rows.last()
            if (last.isExactUnderCut(cut, lowestOutsiderTier)) {
                return GridRankResult(rows = rows, pass = GridRankPass.PRECUT, cutKm = cutKm, cutSize = cut.ids.size)
            }
            // The window reaches tier 2 inside the cut: exact only if nobody outside the cut can be tier 1.
            val exactIfNoTierOneOutside = lowestOutsiderTier == 1 && last.isExactUnderCut(cut, lowestOutsiderTier = 2)
            if (exactIfNoTierOneOutside && !hasTierOneCandidateOutsideCut(args, cut)) {
                return GridRankResult(rows = rows, pass = GridRankPass.PRECUT, cutKm = cutKm, cutSize = cut.ids.size)
            }
        }
        profileCount("grid.rank.precutGrow")
        n *= PRECUT_GROWTH
    }
    return null
}

private fun GridRankRow.isExactUnderCut(
    cut: GridPrecut,
    lowestOutsiderTier: Int,
): Boolean {
    val keyBelowBound = orderBucket < cut.boundBucket || (orderBucket == cut.boundBucket && orderTiebreak < cut.boundTiebreak)
    return boostBucket < lowestOutsiderTier || (boostBucket == lowestOutsiderTier && keyBelowBound)
}

private fun viewerLocationCte(browseCenter: BrowseCenter?): String =
    """
    viewer_location AS (
        -- Passport/travel mode (SWIPE_IMPLEMENTATION_SPEC L339-354): when the
        -- viewer has an active travel_locations row, its geom overrides the
        -- real GPS location for discovery. A G3-C browse centre, when set, overrides both.
        -- Ranked from the CENTRE OF THE VIEWER'S CELL, never their exact GPS (L-10/L-14): every
        -- distance, radius test and order key below is a function of (viewer cell, target cell).
        SELECT pynapli_location_cell(${viewerCenterGeomSql(browseCenter)}) AS geom
        FROM user_locations ul
        LEFT JOIN travel_locations tl
          ON tl.user_id = ul.user_id
         AND tl.status = 'active'
         AND tl.active_until IS NULL
        WHERE ul.user_id = ?
    )
    """.trimIndent()

/**
 * The km bucket (floor + 1) of the [n]-th nearest stored home to the viewer's cell: a GiST
 * nearest-first walk of [n] index entries, whatever the density. Only sizes the scan; exactness never
 * depends on it. Null when fewer than [n] homes exist.
 */
private fun Connection.nthNearestHomeKm(
    args: GridRankArgs,
    n: Int,
): Int? {
    val sql =
        """
        WITH ${viewerLocationCte(args.browseCenter)}
        SELECT ST_Distance(v.geom, knn.geom) AS distance_m
        FROM viewer_location v
        CROSS JOIN LATERAL (
            SELECT knn_home.geom
            FROM user_locations knn_home
            ORDER BY knn_home.geom <-> v.geom
            LIMIT 1 OFFSET ?
        ) knn
        """.trimIndent()
    return prepareStatement(sql).use { statement ->
        statement.setObject(1, args.viewerUserId)
        statement.setInt(2, (n - 1).coerceAtLeast(0))
        statement.executeQuery().use { rs ->
            if (rs.next()) (rs.getDouble("distance_m") / 1_000.0).toInt() + 1 else null
        }
    }
}

/**
 * The cut for one pass (see [rankWithPrecut]), in one statement with no rank joins:
 *  - cut_scan: every home and active Travel point within [cutKm] km + cell slack, keyed as if it showed
 *    distance (cell-to-cell bucket of that point, tiebreak). A member who hides distance or travels may
 *    get a key here that is not their real one; that only ever adds them, never drops anyone.
 *  - cut_bound: the [n]-th smallest key under [cutKm] km (after the cursor, on a deep page), else
 *    ([cutKm] km, 0).
 *  - the ids: scan rows below the bound, active boosts, and Grid-visible hidden-distance members (V142
 *    partial index) whose real key is below the bound; the last two only if the full pre-filter would
 *    hold them (padded radius, or on a 250/500 km step the uncapped 100 km set or the nearest-first
 *    pools), exactly the membership [CoarseLocation.nearbyIdsSql] gives, so the cut never adds anyone
 *    the full rank would not consider. Scan rows need no such test: [cutKm] km + slack lies inside it.
 */
private fun Connection.selectPrecut(
    args: GridRankArgs,
    n: Int,
    cutKm: Int,
): GridPrecut {
    val wide = args.radiusMeters > CoarseLocation.WIDE_RADIUS_ABOVE_METERS
    val widePoolCte =
        if (wide) {
            "precut_wide_pool AS (\n" + CoarseLocation.widePoolIdsSql() + "\n),\n"
        } else {
            ""
        }
    val widePoolMembership =
        if (wide) "OR cut_extra.user_id IN (SELECT cut_wp.user_id FROM precut_wide_pool cut_wp)" else ""
    val cutSql =
        """
        cut_scan AS MATERIALIZED (
            SELECT scan_home.user_id,
                   pynapli_order_bucket_m(true, pynapli_coarse_distance_m(v.geom, scan_home.geom), ?::integer, ?::text, scan_home.user_id) AS b,
                   pynapli_order_tiebreak(?::text, scan_home.user_id) AS t
            FROM viewer_location v
            JOIN user_locations scan_home ON ST_DWithin(v.geom, scan_home.geom, ?)
            UNION ALL
            SELECT scan_travel.user_id,
                   pynapli_order_bucket_m(true, pynapli_coarse_distance_m(v.geom, scan_travel.geom), ?::integer, ?::text, scan_travel.user_id) AS b,
                   pynapli_order_tiebreak(?::text, scan_travel.user_id) AS t
            FROM viewer_location v
            JOIN travel_locations scan_travel
              ON scan_travel.status = 'active'
             AND scan_travel.active_until IS NULL
             AND ST_DWithin(v.geom, scan_travel.geom, ?)
        ),
        cut_bound AS MATERIALIZED (
            SELECT COALESCE(nth.b, ?::integer) AS bound_b,
                   COALESCE(nth.t, 0::bigint) AS bound_t
            FROM (SELECT 1 AS one) one_row
            LEFT JOIN LATERAL (
                SELECT s.b, s.t
                FROM cut_scan s
                WHERE s.b < ?::integer
                  AND (?::boolean = false OR (s.b, s.t) >= (?::integer, ?::bigint))
                ORDER BY s.b, s.t
                LIMIT 1 OFFSET ?
            ) nth ON true
        ),
        cut_ids AS (
            SELECT s.user_id
            FROM cut_scan s
            CROSS JOIN cut_bound cb
            WHERE (s.b, s.t) < (cb.bound_b, cb.bound_t)
            UNION
            SELECT cut_extra.user_id
            FROM viewer_location v
            JOIN (
                SELECT cut_ba.user_id
                FROM boost_activations cut_ba
                WHERE cut_ba.status = 'active'
                  AND cut_ba.ends_at > now()
                UNION
                SELECT cut_hd.user_id
                FROM discovery_settings cut_hd
                CROSS JOIN cut_bound hd_cb
                WHERE cut_hd.show_distance = false
                  AND cut_hd.grid_visible = true
                  AND cut_hd.incognito = false
                  AND (
                      pynapli_order_bucket_m(false, 0::double precision, ?::integer, ?::text, cut_hd.user_id),
                      pynapli_order_tiebreak(?::text, cut_hd.user_id)
                  ) < (hd_cb.bound_b, hd_cb.bound_t)
            ) cut_extra ON true
            LEFT JOIN user_locations cut_extra_home ON cut_extra_home.user_id = cut_extra.user_id
            WHERE ST_DWithin(v.geom, cut_extra_home.geom, ?)
               OR EXISTS (
                   SELECT 1
                   FROM travel_locations cut_extra_travel
                   WHERE cut_extra_travel.user_id = cut_extra.user_id
                     AND cut_extra_travel.status = 'active'
                     AND cut_extra_travel.active_until IS NULL
                     AND ST_DWithin(v.geom, cut_extra_travel.geom, ?)
               )
               $widePoolMembership
        )
        SELECT cb.bound_b,
               cb.bound_t,
               ARRAY(SELECT c.user_id FROM cut_ids c) AS ids
        FROM cut_bound cb
        """.trimIndent()
    val sql = "WITH " + viewerLocationCte(args.browseCenter) + ",\n" + widePoolCte + cutSql
    val cursor = args.cursor?.takeIf { it.boostBucket >= 1 }
    val paddedRadius = args.radiusMeters + CoarseLocation.CELL_PAD_METERS
    val cutPadded = cutKm * 1_000.0 + CoarseLocation.CELL_PAD_METERS
    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setObject(index++, args.viewerUserId)
        if (wide) {
            // precut_wide_pool: the two capped nearest-first pools, padded radius each.
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index++, paddedRadius)
        }
        // cut_scan, homes then Travel points: radius step, seed (bucket), seed (tiebreak), scan radius.
        repeat(2) {
            statement.setInt(index++, args.radiusMeters)
            statement.setString(index++, args.orderSeed)
            statement.setString(index++, args.orderSeed)
            statement.setDouble(index++, cutPadded)
        }
        // cut_bound: fallback bucket, bucket ceiling, cursor gate + key, offset.
        statement.setInt(index++, cutKm * 1_000)
        statement.setInt(index++, cutKm * 1_000)
        statement.setBoolean(index++, cursor != null)
        statement.setObject(index++, cursor?.orderBucket)
        statement.setObject(index++, cursor?.orderTiebreak)
        statement.setInt(index++, (n - 1).coerceAtLeast(0))
        // Hidden-distance key: radius step, seed (bucket), seed (tiebreak).
        statement.setInt(index++, args.radiusMeters)
        statement.setString(index++, args.orderSeed)
        statement.setString(index++, args.orderSeed)
        // Pre-filter membership of boosts and hidden-distance members: padded radius, or on a wide step
        // the uncapped 100 km part (the pools are tested by the IN above).
        val membership =
            if (wide) CoarseLocation.WIDE_RADIUS_ABOVE_METERS + CoarseLocation.CELL_PAD_METERS else paddedRadius
        statement.setDouble(index++, membership)
        statement.setDouble(index, membership)
        statement.executeQuery().use { rs ->
            rs.next()
            val ids = (rs.getArray("ids").array as Array<*>).map { it as UUID }
            GridPrecut(boundBucket = rs.getInt("bound_b"), boundTiebreak = rs.getLong("bound_t"), ids = ids)
        }
    }
}

/**
 * Conservative probe for a tier-2 window: could anyone in the radius but outside the cut be tier 1?
 * Tier 1 needs an approved, ready, visible public photo (GridActivitySql.demoted), so this asks whether
 * any owner of one lives in the padded radius (home or active Travel point) outside the cut set. It
 * ignores dormancy, eligibility and filters, so a "yes" may be false (costs a bigger cut, never
 * correctness); a "no" is exact. Driven from the profile albums: instant when nobody has photos (the
 * synthetic load seed), stops at the first hit in a pictured metro, but a "no" in a pictured database
 * reads every visible profile album.
 */
private fun Connection.hasTierOneCandidateOutsideCut(
    args: GridRankArgs,
    cut: GridPrecut,
): Boolean {
    val sql =
        """
        WITH ${viewerLocationCte(args.browseCenter)}
        SELECT EXISTS (
            SELECT 1
            FROM viewer_location v
            JOIN media_albums probe_ma
              ON probe_ma.kind = 'profile'
             AND probe_ma.visibility_status = 'visible'
             AND probe_ma.deleted_at IS NULL
            LEFT JOIN user_locations probe_home ON probe_home.user_id = probe_ma.owner_user_id
            WHERE NOT (probe_ma.owner_user_id = ANY(?::uuid[]))
              AND EXISTS (
                  SELECT 1
                  FROM media_album_items probe_mai
                  JOIN media_assets probe_m
                    ON probe_m.id = probe_mai.media_asset_id
                   AND probe_m.owner_user_id = probe_ma.owner_user_id
                   AND probe_m.deleted_at IS NULL
                  WHERE probe_mai.album_id = probe_ma.id
                    AND probe_mai.removed_at IS NULL
                    AND probe_m.media_type = 'image'
                    AND probe_m.processing_status = 'ready'
                    AND probe_m.moderation_status = 'approved'
                    AND probe_m.intended_album_kind = 'profile'
              )
              AND (
                  ST_DWithin(v.geom, probe_home.geom, ?)
                  OR EXISTS (
                      SELECT 1
                      FROM travel_locations probe_tl
                      WHERE probe_tl.user_id = probe_ma.owner_user_id
                        AND probe_tl.status = 'active'
                        AND probe_tl.active_until IS NULL
                        AND ST_DWithin(v.geom, probe_tl.geom, ?)
                  )
              )
        ) AS tier_one_outside
        """.trimIndent()
    return prepareStatement(sql).use { statement ->
        val paddedRadius = args.radiusMeters + CoarseLocation.CELL_PAD_METERS
        statement.setObject(1, args.viewerUserId)
        statement.setArray(2, createArrayOf("uuid", cut.ids.toTypedArray()))
        statement.setDouble(3, paddedRadius)
        statement.setDouble(4, paddedRadius)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean("tier_one_outside")
        }
    }
}

/**
 * One rank pass. [cutIds] null is the full rank over everyone in the radius (the SQL as it was before
 * the pre-cut); otherwise `nearby_ids` is the cut set from [selectPrecut] and everything after it is
 * the same SQL.
 */
private fun Connection.runGridRank(
    args: GridRankArgs,
    cutIds: List<UUID>?,
): List<GridRankRow> {
    val radiusMeters = args.radiusMeters
    val cursor = args.cursor
    val userSpecificViewerId = args.userSpecificViewerId
    val paddedRadius = radiusMeters + CoarseLocation.CELL_PAD_METERS
    val candidateIdsCtes =
        if (cutIds == null) {
            "nearby_ids AS (\n" + CoarseLocation.nearbyIdsSql(radiusMeters) + "\n)"
        } else {
            "nearby_ids AS MATERIALIZED (\nSELECT unnest(?::uuid[]) AS user_id\n)"
        }
    val sql =
        """
        WITH ${viewerLocationCte(args.browseCenter)},
        -- Candidate ids from two index-backed radius lookups (home GPS, active travel point). The
        -- radius test below is an OR across two LEFT-JOINed tables, which no index can serve, so
        -- without this every visible user was scanned and distance-tested (EXPLAIN on 106k users:
        -- seq scan, ~1.1 s). The radius here is padded by the cell slack so the exact cell-to-cell
        -- membership test in base_candidates never misses a candidate.
        -- G3-G: above 100 km (the 250 and 500 km steps) the two lookups are nearest-first and capped
        -- (CoarseLocation.nearbyIdsSql), so a wide step in a dense metro stays bounded.
        -- Dense pre-cut: on a cut pass nearby_ids is the cut set instead (selectPrecut).
        $candidateIdsCtes,
        -- Rank tier inputs (plan G3) for the nearby candidates only: one set each, which the planner
        -- builds once and hash-joins (G2-2 ticket 6). No bind parameters.
        tier_boosted AS (
            SELECT DISTINCT tier_ba.user_id
            FROM boost_activations tier_ba
            WHERE tier_ba.status = 'active'
              AND tier_ba.ends_at > now()
              AND tier_ba.user_id IN (SELECT tier_bn.user_id FROM nearby_ids tier_bn)
        ),
        tier_photo_owners AS (
            ${GridActivitySql.approvedProfilePhotoOwners(candidates = "nearby_ids", tag = "tier_po")}
        ),
        -- MATERIALIZED: planned as its own unit, so Postgres does not search join orders across
        -- every tier set and filter fragment on each call (planning 14 ms -> 4.5 ms; same results).
        base_candidates AS MATERIALIZED (
            SELECT u.id AS user_id,
                   COALESCE(NULLIF(p.display_name, ''), 'New member') AS display_name,
                   ds.show_distance,
                   -- Rank tier (plan G3), the first keyset column: 0 boosted, 1 everyone else,
                   -- 2 demoted (dormant 30+ days, or no approved public photo) so a thin member base
                   -- shows real, active, pictured people first. A boost outranks demotion. It depends
                   -- only on the candidate, never the viewer, so the shared window stays shareable.
                   -- G2-2: the tier reads three set lookups joined below (tier_boosted, tier_photo_owners,
                   -- user_last_active), not correlated subqueries per candidate before the LIMIT. Same
                   -- rule as GridActivitySql.demoted, so the order is unchanged (GridRankOrderPinTest).
                   CASE
                       WHEN tier_boost.user_id IS NOT NULL THEN 0
                       WHEN ${GridActivitySql.demotedJoined(user = "u", lastActive = "tier_ula", photoOwner = "tier_photo")} THEN 2
                       ELSE 1
                   END AS boost_bucket,
                   -- Cell-to-cell distance from the target's EFFECTIVE location (travel point when
                   -- travelling, else home): never a raw GPS distance, never a traveller's home.
                   pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) AS distance_meters,
                   target_travel.id IS NOT NULL AS visiting
            FROM viewer_location v
            JOIN nearby_ids n ON true
            JOIN user_locations ul ON ul.user_id = n.user_id
            JOIN users u ON u.id = ul.user_id
            JOIN profiles p ON p.user_id = u.id
            JOIN discovery_settings ds ON ds.user_id = u.id
            LEFT JOIN account_risk_states ars ON ars.user_id = u.id
            LEFT JOIN travel_locations target_travel
              ON target_travel.user_id = u.id
             AND target_travel.status = 'active'
             AND target_travel.active_until IS NULL
            LEFT JOIN tier_boosted tier_boost ON tier_boost.user_id = u.id
            LEFT JOIN tier_photo_owners tier_photo ON tier_photo.user_id = u.id
            LEFT JOIN user_last_active tier_ula ON tier_ula.user_id = u.id
            WHERE (?::uuid IS NULL OR u.id <> ?::uuid)
              AND u.status = 'active'
              AND u.deleted_at IS NULL
              AND p.visibility_status = 'visible'
              AND ds.grid_visible = true
              AND ds.incognito = false
              AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
              AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- Radius membership (L-09): cell-to-cell distance of the EFFECTIVE location within the
              -- snapped radius step. A traveller is matched only where they are travelling.
              AND pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) <= ?
              -- Every Grid filter (GridFilterSql), shared with "Visiting soon".
              ${GridFilterSql.predicates()}
              -- Per-viewer self/block exclusion ONLY when userSpecificViewerId is
              -- set (uncached path). On the cached path these are applied in Kotlin
              -- (self) or post-repository in GridService (block).
              AND (
                  ?::uuid IS NULL
                  OR NOT EXISTS (
                      SELECT 1
                      FROM user_blocks ub
                      WHERE (ub.blocker_user_id = ?::uuid AND ub.blocked_user_id = u.id)
                         OR (ub.blocker_user_id = u.id AND ub.blocked_user_id = ?::uuid)
                  )
              )
        ),
        ranked_candidates AS (
            -- L-08 order key: whole-km coarse bucket (or a distance-independent bucket when the
            -- candidate hides distance) + a stable pseudo-random tiebreak seeded by the viewer cell.
            SELECT bc.*,
                   pynapli_order_bucket_m(bc.show_distance, bc.distance_meters, ?, ?, bc.user_id) AS distance_bucket_meters,
                   pynapli_order_tiebreak(?, bc.user_id) AS order_tiebreak
            FROM base_candidates bc
        ),
        paged_candidates AS (
            SELECT *
            FROM ranked_candidates
            WHERE (
                -- Keyset cursor predicate (same as the original single query).
                -- Applied here on the uncached path only; the cached path passes
                -- cursor=null and slices the shared window in Kotlin.
                ?::boolean = false
                OR boost_bucket > ?::integer
                OR (boost_bucket = ?::integer AND distance_bucket_meters > ?::integer)
                OR (
                    boost_bucket = ?::integer
                    AND distance_bucket_meters = ?::integer
                    AND order_tiebreak > ?::bigint
                )
                OR (
                    boost_bucket = ?::integer
                    AND distance_bucket_meters = ?::integer
                    AND order_tiebreak = ?::bigint
                    AND user_id > ?::uuid
                )
            )
        )
        SELECT pc.user_id,
               pc.display_name,
               pc.show_distance,
               pc.boost_bucket,
               pc.distance_bucket_meters,
               pc.distance_meters,
               pc.order_tiebreak,
               pc.visiting
        FROM paged_candidates pc
        ORDER BY pc.boost_bucket ASC,
                 pc.distance_bucket_meters ASC,
                 pc.order_tiebreak ASC,
                 pc.user_id ASC
        LIMIT ?
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        // Bound in SQL order; the running index keeps added placeholders from shifting the rest.
        var index = 1
        statement.setObject(index++, args.viewerUserId)
        if (cutIds == null) {
            // nearby_ids index pre-filter radius (home GPS + travel point), padded by the cell slack.
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index++, paddedRadius)
        } else {
            statement.setArray(index++, createArrayOf("uuid", cutIds.toTypedArray()))
        }
        // self exclusion gate.
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        // Exact cell-to-cell radius membership.
        statement.setDouble(index++, radiusMeters.toDouble())
        index = GridFilterSql.bind(statement, this, index, args.filters, args.viewerUserId, args.hiddenFromViewerIds)
        // per-viewer block exclusion (self path).
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        // Order key: radius (hidden placement span), seed, seed.
        statement.setInt(index++, radiusMeters)
        statement.setString(index++, args.orderSeed)
        statement.setString(index++, args.orderSeed)
        // Keyset cursor predicate (no-op when cursor is null).
        statement.setBoolean(index++, cursor != null)
        statement.setObject(index++, cursor?.boostBucket)
        statement.setObject(index++, cursor?.boostBucket)
        statement.setObject(index++, cursor?.orderBucket)
        statement.setObject(index++, cursor?.boostBucket)
        statement.setObject(index++, cursor?.orderBucket)
        statement.setObject(index++, cursor?.orderTiebreak)
        statement.setObject(index++, cursor?.boostBucket)
        statement.setObject(index++, cursor?.orderBucket)
        statement.setObject(index++, cursor?.orderTiebreak)
        statement.setObject(index++, cursor?.userId)
        statement.setInt(index, args.limit)
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        GridRankRow(
                            userId = rs.getObject("user_id", UUID::class.java),
                            displayName = rs.getString("display_name"),
                            showDistance = rs.getBoolean("show_distance"),
                            boostBucket = rs.getInt("boost_bucket"),
                            orderBucket = rs.getInt("distance_bucket_meters"),
                            distanceMeters = rs.getDouble("distance_meters"),
                            orderTiebreak = rs.getLong("order_tiebreak"),
                            visiting = rs.getBoolean("visiting"),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Runs [block] with the planner held to the join order the rank SQL is written in (nearby_ids drives),
 * scoped to one short read transaction so nothing else on the pooled connection is affected. The
 * planner otherwise spends as long searching join orders across the tier sets and filter fragments
 * as the query takes to run (measured: 48 -> 38 ms per rank under 10 concurrent clients). A caller
 * already inside a transaction keeps the planner's own choice, since SET LOCAL would outlive the rank.
 * The dense pre-cut's passes (estimate, cut ranks, probe, full rank) all run inside the one transaction,
 * at REPEATABLE READ READ ONLY so they all see one snapshot.
 */
internal inline fun <T> Connection.withPinnedJoinOrder(block: () -> T): T {
    if (!autoCommit) return block()
    autoCommit = false
    try {
        createStatement().use { statement ->
            // One snapshot for every statement of the rank (the dense pre-cut runs several). Read-only
            // REPEATABLE READ never raises serialization failures. Must come before any query.
            statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            statement.execute("SET LOCAL join_collapse_limit = 1")
            statement.execute("SET LOCAL from_collapse_limit = 1")
        }
        val result = block()
        commit()
        return result
    } catch (error: Throwable) {
        runCatching { rollback() }
        throw error
    } finally {
        autoCommit = true
    }
}
