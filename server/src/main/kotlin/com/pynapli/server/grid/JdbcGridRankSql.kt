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
 * [queryGridRank] plus how it was answered: on a cut pass, [cutKm] is the scan radius in whole km,
 * [cutSize] how many candidates the rank joins ran over, and [probed] whether the tier-1 probe
 * ([hasTierOneCandidateOutsideCut]) certified it. For tests and profiling.
 */
internal data class GridRankResult(
    val rows: List<GridRankRow>,
    val pass: GridRankPass,
    val cutKm: Int? = null,
    val cutSize: Int? = null,
    val probed: Boolean = false,
)

/**
 * Test seam for the dense pre-cut; production always runs [DEFAULT].
 *  - [globalDriverCap]: the hidden-distance set and the tier-1 probe each read one of two exact sources,
 *    global while small, otherwise local: the global set (Grid-visible hidden-distance members from the V142 index; visible profile
 *    albums) when it holds at most this many rows, else the location lookups around the viewer. A
 *    negative cap always reads the location lookups; [Int.MAX_VALUE] always reads the global set.
 *  - [afterCut]: runs on every pass between choosing the cut and ranking it, inside the rank's
 *    transaction, so a test can commit a concurrent change at the riskiest moment.
 */
internal class GridPrecutSeam(
    // null (production): adaptive, see [adaptiveGlobalDriverCap]; a test may force either source.
    val globalDriverCap: Int? = null,
    val afterCut: (() -> Unit)? = null,
) {
    companion object {
        val DEFAULT: GridPrecutSeam = GridPrecutSeam()
    }
}

/** [queryGridRank], also saying which pass answered it. [seam] is for tests only. */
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
    seam: GridPrecutSeam = GridPrecutSeam.DEFAULT,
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
        val cut = if (precut && ownsTransaction) rankWithPrecut(args, seam) else null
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
 * [PRECUT_GROWTH]; after [PRECUT_MAX_PASSES] the full rank runs. A pass that fills less than
 * 1/[PRECUT_FAR_SHORT_DIVISOR] of the window would fall short again at x[PRECUT_GROWTH], so it jumps
 * straight to the largest cut (whose K usually sends a sparse or heavily filtered area to the full rank
 * at once).
 */
internal const val PRECUT_HEADROOM: Int = 4
internal const val PRECUT_GROWTH: Int = 4
internal const val PRECUT_MAX_PASSES: Int = 3
internal const val PRECUT_FAR_SHORT_DIVISOR: Int = 4

/** See [GridPrecutSeam.globalDriverCap]: the floor of the adaptive cap (small towns still read globally while the global set is tiny). */
internal const val PRECUT_GLOBAL_DRIVER_CAP: Int = 2_000

/**
 * The global sets (hidden-distance members, visible profile albums) are read globally while they hold at
 * most about as many rows as the radius holds homes: [n] homes lie within [cutKm] km, so the radius holds
 * roughly n x (radius / cutKm)^2 (on a wide step: the 100 km part plus the two 5,000-nearest pools).
 * Either source is exact; this only picks the cheaper one.
 */
private fun adaptiveGlobalDriverCap(
    args: GridRankArgs,
    n: Int,
    cutKm: Int,
): Int {
    val radiusKm = minOf(args.radiusMeters, CoarseLocation.WIDE_RADIUS_ABOVE_METERS) / 1_000.0
    val ratio = radiusKm / cutKm.coerceAtLeast(1)
    val wideExtra = if (args.radiusMeters > CoarseLocation.WIDE_RADIUS_ABOVE_METERS) 10_000.0 else 0.0
    val estimate = n * ratio * ratio + wideExtra
    return estimate.coerceIn(PRECUT_GLOBAL_DRIVER_CAP.toDouble(), 1_000_000.0).toInt()
}

/** A cut: every candidate whose (order bucket, tiebreak) is below ([boundBucket], [boundTiebreak]), plus boosts. */
private class GridPrecut(
    val boundBucket: Int,
    val boundTiebreak: Long,
    val ids: List<UUID>,
) {
    fun isBelowBound(
        bucket: Int,
        tiebreak: Long,
    ): Boolean = bucket < boundBucket || (bucket == boundBucket && tiebreak < boundTiebreak)
}

/** A hidden-distance member's real order key ([selectHiddenDistanceKeys]). */
private class GridPrecutKey(
    val userId: UUID,
    val bucket: Int,
    val tiebreak: Long,
)

/**
 * Dense pre-cut. The keyset order is (tier, order bucket, tiebreak, id), where the order bucket is the
 * distance label's bucket of the cell-to-cell distance for people who show distance (V187: 1 km under
 * 2 km, whole km to 10 km, then coarser steps) and a location-independent pseudo-random km for people who
 * hide it (V95), and the tiebreak is md5 of the viewer-cell seed and the id. None of
 * these depends on who else is ranked, so they can be computed for a member without the rank's joins.
 *
 * A pass picks K, the km bucket of the n-th nearest home (a GiST nearest-first walk of n entries) snapped up
 * to an order-bucket edge and at most the radius (100 km on a wide step), and a
 * key bound B = the n-th smallest (bucket, tiebreak) among homes and Travel points within K km + cell
 * slack (computed with no joins: [selectPrecut]), never above (K km, 0). The cut set C is everyone in
 * that scan with key below B, every boosted member in the radius, and every hidden-distance member in
 * the radius with key below B ([selectHiddenDistanceKeys], read once per request). Anyone outside C is
 * not boosted and has key >= B, because a member who shows distance with key below B has a bucket under
 * K and so is in the scan, keyed exactly. The rank SQL runs unchanged over C, and a returned row is
 * exact when every outsider sorts after it: tier < m, or tier = m with key below B, where m (the lowest
 * tier an outsider after the cursor can have) is 1, or 2 when the cursor is already in tier 2 or a probe
 * shows no outsider can be tier 1 ([hasTierOneCandidateOutsideCut]). A pass is accepted only when it
 * fills [GridRankArgs.limit] rows and its LAST row is exact (the order is monotone in that test); a
 * short pass is never accepted, since a short window means "this is everyone". The key bound (not a km
 * cut) is what keeps a metro packed into one cell bounded: bucket 0 is cut by tiebreak, exactly where
 * the full rank's order would cut it. Every statement reads the one REPEATABLE READ snapshot of
 * [withPinnedJoinOrder]. Returns null when no cut applies or none certified, and the caller runs the
 * full rank.
 */
private fun Connection.rankWithPrecut(
    args: GridRankArgs,
    seam: GridPrecutSeam,
): GridRankResult? {
    if (args.limit <= 0) return null
    // The largest scan: the radius edge itself (SEC-5 review #6: cuts are snapped up to order-bucket edges, so
    // "strictly inside" never let the 2 km step or a cut snapped onto the radius run; a scan of the whole radius
    // is still bounded by the key bound, and cutKm km + cell slack stays inside the padded pre-filter). On a
    // 250/500 km step at most 100 km, which keeps the scan inside the uncapped 100 km part of the wide pre-filter.
    val maxCutKm = minOf(args.radiusMeters, CoarseLocation.WIDE_RADIUS_ABOVE_METERS) / 1_000
    if (maxCutKm < 1) return null
    val cursor = args.cursor
    // Outsiders are never boosted; after a tier-2 cursor every outsider still to come is tier 2.
    val lowestOutsiderTier = maxOf(1, cursor?.boostBucket ?: 0)
    val firstN = args.limit * PRECUT_HEADROOM
    var lastN = firstN
    repeat(PRECUT_MAX_PASSES - 1) { lastN *= PRECUT_GROWTH }
    // Read once per request (on the first pass that gets this far) and filtered by each pass's bound.
    var hiddenKeys: List<GridPrecutKey>? = null
    var nextN: Int? = firstN
    while (nextN != null) {
        val n: Int = nextN
        var cutKm = nthNearestHomeKm(args, n) ?: return null
        // A deeper page needs the cursor's bucket inside the scan.
        if (cursor != null && cursor.boostBucket >= 1) cutKm = maxOf(cutKm, cursor.orderBucket / 1_000 + 1)
        // SEC-5 (#33): order buckets are the distance label's buckets, so a key below (K km, 0) means a
        // cell distance under K km only when K is a label edge: snap up to one (2 km at least).
        cutKm = CoarseLocation.orderBucketEdgeKmAtOrAbove(cutKm)
        if (cutKm > maxCutKm) return null
        val scanned = selectPrecut(args, n, cutKm)
        // Read the global set only while it is smaller than the homes this radius holds (estimated from
        // this pass: n homes lie within cutKm), so neither source dominates (measured 2026-12-01: with
        // 6,300 hidden members in a 60k metro the local walk cost ~230 ms, the global read far less).
        val driverCap = seam.globalDriverCap ?: adaptiveGlobalDriverCap(args, n, cutKm)
        val hidden = hiddenKeys ?: selectHiddenDistanceKeys(args, driverCap)
        if (hiddenKeys == null) {
            hiddenKeys = hidden
            profileCount("grid.rank.precutHidden", hidden.size)
        }
        // A hidden member already in the scan is ranked once: the rank's nearby_ids is not deduplicated.
        val hiddenBelowBound = hidden.filter { scanned.isBelowBound(it.bucket, it.tiebreak) }.map { it.userId }
        val cut = GridPrecut(scanned.boundBucket, scanned.boundTiebreak, (scanned.ids + hiddenBelowBound).distinct())
        seam.afterCut?.invoke()
        val rows = runGridRank(args, cut.ids)
        if (rows.size >= args.limit) {
            val last = rows.last()
            if (last.isExactUnderCut(cut, lowestOutsiderTier)) {
                return GridRankResult(rows = rows, pass = GridRankPass.PRECUT, cutKm = cutKm, cutSize = cut.ids.size)
            }
            // The window reaches tier 2 inside the cut: exact only if nobody outside the cut can be tier 1.
            val exactIfNoTierOneOutside = lowestOutsiderTier == 1 && last.isExactUnderCut(cut, lowestOutsiderTier = 2)
            if (exactIfNoTierOneOutside && !hasTierOneCandidateOutsideCut(args, cut, driverCap)) {
                return GridRankResult(rows = rows, pass = GridRankPass.PRECUT, cutKm = cutKm, cutSize = cut.ids.size, probed = true)
            }
        }
        profileCount("grid.rank.precutGrow")
        nextN =
            when {
                n >= lastN -> null
                // Far short of the window: x4 would be short again, so go straight to the largest cut.
                rows.size * PRECUT_FAR_SHORT_DIVISOR < args.limit -> lastN
                else -> n * PRECUT_GROWTH
            }
    }
    return null
}

private fun GridRankRow.isExactUnderCut(
    cut: GridPrecut,
    lowestOutsiderTier: Int,
): Boolean = boostBucket < lowestOutsiderTier || (boostBucket == lowestOutsiderTier && cut.isBelowBound(orderBucket, orderTiebreak))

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
         AND pynapli_travel_held(tl.user_id)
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
 * The scanned part of the cut for one pass (see [rankWithPrecut]), in one statement with no rank joins:
 *  - cut_scan: every home and active Travel point within [cutKm] km + cell slack, keyed as if it showed
 *    distance (cell-to-cell bucket of that point, tiebreak). A member who hides distance or travels may
 *    get a key here that is not their real one; that only ever adds them, never drops anyone.
 *  - cut_bound: the [n]-th smallest key under [cutKm] km (after the cursor, on a deep page), else
 *    ([cutKm] km, 0).
 *  - the ids: scan rows below the bound and active boosts; a boost only if the full pre-filter would hold
 *    it (padded radius, or on a 250/500 km step the uncapped 100 km set or the nearest-first pools),
 *    exactly the membership [CoarseLocation.nearbyIdsSql] gives, so the cut never adds anyone the full
 *    rank would not consider. Scan rows need no such test: [cutKm] km + slack lies inside it.
 * Hidden-distance members below the bound are added by the caller ([selectHiddenDistanceKeys]).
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
             AND pynapli_travel_held(scan_travel.user_id)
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
            JOIN boost_activations cut_extra
              ON cut_extra.status = 'active'
             AND cut_extra.ends_at > now()
            LEFT JOIN user_locations cut_extra_home ON cut_extra_home.user_id = cut_extra.user_id
            WHERE ST_DWithin(v.geom, cut_extra_home.geom, ?)
               OR EXISTS (
                   SELECT 1
                   FROM travel_locations cut_extra_travel
                   WHERE cut_extra_travel.user_id = cut_extra.user_id
                     AND cut_extra_travel.status = 'active'
                     AND cut_extra_travel.active_until IS NULL
                     AND pynapli_travel_held(cut_extra_travel.user_id)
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
    val paddedRadius = args.radiusMeters + CoarseLocation.PREFILTER_PAD_METERS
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
        // Pre-filter membership of boosts: padded radius, or on a wide step the uncapped 100 km part (the
        // pools are tested by the IN above).
        val membership =
            if (wide) CoarseLocation.WIDE_RADIUS_ABOVE_METERS + CoarseLocation.PREFILTER_PAD_METERS else paddedRadius
        statement.setDouble(index++, membership)
        statement.setDouble(index, membership)
        statement.executeQuery().use { rs ->
            rs.next()
            val ids = (rs.getArray("ids").array as Array<*>).map { it as UUID }
            GridPrecut(boundBucket = rs.getInt("bound_b"), boundTiebreak = rs.getLong("bound_t"), ids = ids)
        }
    }
}

/** Every Grid-visible member who hides distance (the V142 partial index). */
private const val HIDDEN_DISTANCE_MEMBERS_SQL =
    "SELECT 1 FROM discovery_settings WHERE show_distance = false AND grid_visible = true AND incognito = false"

/** Every visible profile album: the owners of approved public photos are among their owners. */
private const val VISIBLE_PROFILE_ALBUMS_SQL =
    "SELECT 1 FROM media_albums WHERE kind = 'profile' AND visibility_status = 'visible' AND deleted_at IS NULL"

/**
 * Whether the global set [globalSetSql] (rows of `SELECT 1 ...`) holds at most [cap] rows: reads at most
 * [cap] + 1 of them. See [GridPrecutSeam.globalDriverCap].
 */
private fun Connection.fitsGlobalDriverCap(
    globalSetSql: String,
    cap: Int,
): Boolean {
    if (cap < 0) return false
    if (cap == Int.MAX_VALUE) return true
    return prepareStatement("SELECT count(*) AS capped_count FROM (\n$globalSetSql\nLIMIT ?\n) capped").use { statement ->
        statement.setInt(1, cap + 1)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getLong("capped_count") <= cap
        }
    }
}

/**
 * The real order key of every Grid-visible member who hides distance and is in the full rank's
 * pre-filter, read ONCE per request; each pass keeps those below its bound. Their bucket ignores where
 * they are (V95), so a member 20 km out can sit in bucket 0 and a nearest-first scan alone would drop
 * them. Membership is exactly [CoarseLocation.nearbyIdsSql] (padded radius, or on a 250/500 km step the
 * uncapped 100 km set plus the nearest-first pools): a superset is not safe on a wide step, where a
 * member inside the circle but outside the pools would pass the rank's own radius test.
 *
 * Two exact sources, global while small, otherwise local ([GridPrecutSeam.globalDriverCap]): while few members hide
 * distance anywhere, the V142 partial index with a membership test per member (two md5s each only for
 * those in the pre-filter); otherwise the pre-filter's own GiST lookups around the viewer, joined to
 * discovery_settings, so the cost is local to the radius whatever the database holds (in one dense metro
 * with many hidden members that walk can exceed the global set; the cap is a fixed size, not a comparison).
 */
private fun Connection.selectHiddenDistanceKeys(
    args: GridRankArgs,
    globalDriverCap: Int,
): List<GridPrecutKey> {
    val globalDriver = fitsGlobalDriverCap(HIDDEN_DISTANCE_MEMBERS_SQL, globalDriverCap)
    profileCount(if (globalDriver) "grid.rank.precutHiddenGlobal" else "grid.rank.precutHiddenLocal")
    val wide = args.radiusMeters > CoarseLocation.WIDE_RADIUS_ABOVE_METERS
    val paddedRadius = args.radiusMeters + CoarseLocation.PREFILTER_PAD_METERS
    val keyColumns =
        """
        SELECT hd.user_id,
               pynapli_order_bucket_m(false, 0::double precision, ?::integer, ?::text, hd.user_id) AS b,
               pynapli_order_tiebreak(?::text, hd.user_id) AS t
        """.trimIndent()
    val sql =
        if (globalDriver) {
            val widePoolCte = if (wide) ",\nprecut_wide_pool AS (\n" + CoarseLocation.widePoolIdsSql() + "\n)" else ""
            val widePoolMembership =
                if (wide) "OR hd.user_id IN (SELECT hd_wp.user_id FROM precut_wide_pool hd_wp)" else ""
            "WITH " + viewerLocationCte(args.browseCenter) + widePoolCte + "\n" + keyColumns + "\n" +
                """
                FROM viewer_location v
                JOIN discovery_settings hd
                  ON hd.show_distance = false
                 AND hd.grid_visible = true
                 AND hd.incognito = false
                LEFT JOIN user_locations hd_home ON hd_home.user_id = hd.user_id
                WHERE ST_DWithin(v.geom, hd_home.geom, ?)
                   OR EXISTS (
                       SELECT 1
                       FROM travel_locations hd_travel
                       WHERE hd_travel.user_id = hd.user_id
                         AND hd_travel.status = 'active'
                         AND hd_travel.active_until IS NULL
                         AND pynapli_travel_held(hd_travel.user_id)
                         AND ST_DWithin(v.geom, hd_travel.geom, ?)
                   )
                   $widePoolMembership
                """.trimIndent()
        } else {
            "WITH " + viewerLocationCte(args.browseCenter) + ",\nhidden_near AS (\n" +
                CoarseLocation.nearbyIdsSql(args.radiusMeters) + "\n)\n" + keyColumns + "\n" +
                """
                FROM hidden_near hn
                JOIN discovery_settings hd ON hd.user_id = hn.user_id
                WHERE hd.show_distance = false
                  AND hd.grid_visible = true
                  AND hd.incognito = false
                """.trimIndent()
        }
    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setObject(index++, args.viewerUserId)
        // Global: the wide pools (padded radius each). Location: nearbyIdsSql's two lookups (padded radius
        // each, on every step).
        if (!globalDriver || wide) {
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index++, paddedRadius)
        }
        // Key: radius step (hidden placement span), seed (bucket), seed (tiebreak).
        statement.setInt(index++, args.radiusMeters)
        statement.setString(index++, args.orderSeed)
        statement.setString(index++, args.orderSeed)
        if (globalDriver) {
            // Home / Travel point membership: padded radius, or on a wide step the uncapped 100 km part.
            val membership =
                if (wide) CoarseLocation.WIDE_RADIUS_ABOVE_METERS + CoarseLocation.PREFILTER_PAD_METERS else paddedRadius
            statement.setDouble(index++, membership)
            statement.setDouble(index, membership)
        }
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        GridPrecutKey(
                            userId = rs.getObject("user_id", UUID::class.java),
                            bucket = rs.getInt("b"),
                            tiebreak = rs.getLong("t"),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Probe for a window that reaches tier 2 inside the cut: could anyone in the full rank's pre-filter but
 * outside the cut be tier 1? Tier 1 is exactly "not boosted and not demoted" (GridActivitySql.demoted:
 * active within 30 days AND an approved, ready, visible public photo), and every boost in the radius is
 * already in the cut, so the probe asks for an active (users.status, not deleted) member outside the cut
 * whose [GridActivitySql.demoted] is not true: the rank's own tier rule, NULLs included. It ignores the
 * rest of eligibility and the filters, so a "yes" may be false (costs a bigger cut, never correctness);
 * a "no" is exact. The candidate set may be a superset of the pre-filter (padded radius); a superset only
 * adds "yes" answers.
 *
 * Two exact drivers, global while small, otherwise local ([GridPrecutSeam.globalDriverCap]): while few visible profile
 * albums exist anywhere (the photo-less synthetic load seed), it walks their owners; otherwise it walks
 * the GiST radius lookups around the viewer (homes and active Travel points in the padded radius, or on a
 * wide step the 100 km set plus the nearest-first pools), streaming, so a "yes" stops at its first hit
 * and a "no" costs the members in the radius, never the whole database. The cut is anti-joined as a
 * hashed set.
 */
private fun Connection.hasTierOneCandidateOutsideCut(
    args: GridRankArgs,
    cut: GridPrecut,
    globalDriverCap: Int,
): Boolean {
    val globalDriver = fitsGlobalDriverCap(VISIBLE_PROFILE_ALBUMS_SQL, globalDriverCap)
    profileCount(if (globalDriver) "grid.rank.precutProbeGlobal" else "grid.rank.precutProbeLocal")
    val wide = args.radiusMeters > CoarseLocation.WIDE_RADIUS_ABOVE_METERS
    val paddedRadius = args.radiusMeters + CoarseLocation.PREFILTER_PAD_METERS
    val tierOne =
        """
        AND probe_u.status = 'active'
        AND probe_u.deleted_at IS NULL
        AND ${GridActivitySql.demoted(user = "probe_u", tag = "probe_tier")} IS NOT TRUE
        """.trimIndent()
    val sql =
        if (globalDriver) {
            "WITH " + viewerLocationCte(args.browseCenter) + "\n" +
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM viewer_location v
                    JOIN media_albums probe_ma
                      ON probe_ma.kind = 'profile'
                     AND probe_ma.visibility_status = 'visible'
                     AND probe_ma.deleted_at IS NULL
                    JOIN users probe_u ON probe_u.id = probe_ma.owner_user_id
                    LEFT JOIN user_locations probe_home ON probe_home.user_id = probe_ma.owner_user_id
                    WHERE probe_ma.owner_user_id NOT IN (SELECT unnest(?::uuid[]))
                      AND (
                          ST_DWithin(v.geom, probe_home.geom, ?)
                          OR EXISTS (
                              SELECT 1
                              FROM travel_locations probe_tl
                              WHERE probe_tl.user_id = probe_ma.owner_user_id
                                AND probe_tl.status = 'active'
                                AND probe_tl.active_until IS NULL
                                AND pynapli_travel_held(probe_tl.user_id)
                                AND ST_DWithin(v.geom, probe_tl.geom, ?)
                          )
                      )
                """.trimIndent() + "\n" + tierOne + "\n) AS tier_one_outside"
        } else {
            // UNION ALL, not UNION: no dedup of the whole radius before the first hit. The wide pools are
            // parenthesised so their own UNION does not dedup the branches before them.
            val homeRadius = if (wide) "${CoarseLocation.WIDE_RADIUS_ABOVE_METERS + CoarseLocation.PREFILTER_PAD_METERS}" else "?"
            val widePool =
                if (wide) {
                    "UNION ALL\nSELECT probe_pool.user_id\nFROM (\n" + CoarseLocation.widePoolIdsSql() + "\n) probe_pool"
                } else {
                    ""
                }
            "WITH " + viewerLocationCte(args.browseCenter) + "\n" +
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM (
                        SELECT probe_home.user_id
                        FROM viewer_location v
                        JOIN user_locations probe_home ON ST_DWithin(v.geom, probe_home.geom, $homeRadius)
                        UNION ALL
                        SELECT probe_travel.user_id
                        FROM viewer_location v
                        JOIN travel_locations probe_travel
                          ON probe_travel.status = 'active'
                         AND probe_travel.active_until IS NULL
                         AND pynapli_travel_held(probe_travel.user_id)
                         AND ST_DWithin(v.geom, probe_travel.geom, $homeRadius)
                """.trimIndent() + "\n" + widePool + "\n" +
                """
                ) probe_cand
                JOIN users probe_u ON probe_u.id = probe_cand.user_id
                WHERE probe_cand.user_id NOT IN (SELECT unnest(?::uuid[]))
                """.trimIndent() + "\n" + tierOne + "\n) AS tier_one_outside"
        }
    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setObject(index++, args.viewerUserId)
        val cutIds = createArrayOf("uuid", cut.ids.toTypedArray())
        if (globalDriver) {
            statement.setArray(index++, cutIds)
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index, paddedRadius)
        } else {
            // Narrow: the home and Travel lookups; wide: the two pools (the 100 km lookups are literals).
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index++, paddedRadius)
            statement.setArray(index, cutIds)
        }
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
/**
 * SEC-5 review #7: the Grid's radius membership over the `grid_cell` distance ([runGridRank]); equal to
 * `pynapli_membership_distance_m(ds.show_distance, v.geom, effective point)` (V187).
 */
private val GRID_MEMBERSHIP_METERS_SQL: String =
    CoarseLocation.membershipFromDistanceSql(
        showDistance = "ds.show_distance",
        viewer = "v.geom",
        target = "COALESCE(target_travel.geom, ul.geom)",
        distance = "grid_cell.distance_meters",
    )

private fun Connection.runGridRank(
    args: GridRankArgs,
    cutIds: List<UUID>?,
): List<GridRankRow> {
    val radiusMeters = args.radiusMeters
    val cursor = args.cursor
    val userSpecificViewerId = args.userSpecificViewerId
    val paddedRadius = radiusMeters + CoarseLocation.PREFILTER_PAD_METERS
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
                   grid_cell.distance_meters,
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
             AND pynapli_travel_held(target_travel.user_id)
            LEFT JOIN tier_boosted tier_boost ON tier_boost.user_id = u.id
            LEFT JOIN tier_photo_owners tier_photo ON tier_photo.user_id = u.id
            LEFT JOIN user_last_active tier_ula ON tier_ula.user_id = u.id
            -- Last in the join order, fenced: the spheroid distance runs once per candidate that passed every
            -- per-table predicate, and the radius membership below reuses it (SEC-5 review #7).
            CROSS JOIN LATERAL (
                SELECT pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) AS distance_meters
                OFFSET 0
            ) grid_cell
            WHERE (?::uuid IS NULL OR u.id <> ?::uuid)
              AND u.status = 'active'
              AND u.deleted_at IS NULL
              AND p.visibility_status = 'visible'
              AND ds.grid_visible = true
              AND ds.incognito = false
              AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
              AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- Radius membership (L-09): cell-to-cell distance of the EFFECTIVE location within the
              -- snapped radius step. A traveller is matched only where they are travelling. SEC-5 (#31):
              -- a member hiding distance is matched from their coarse 0.05-degree block, never their cell.
              AND $GRID_MEMBERSHIP_METERS_SQL <= ?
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
            -- L-08 order key: the distance label's bucket (V187; or a distance-independent bucket when the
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
