package com.pynapli.server.distance

import com.pynapli.shared.distance.DiscoveryRadiusSteps
import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.settings.AppSettings
import kotlin.math.floor

/**
 * Public distance bucket. Callers must pass a COARSE distance (cell to cell, see
 * [CoarseLocation]) — never a raw GPS distance — so the reading cannot move when either side
 * shifts a few metres. Mirrors SQL `pynapli_public_distance_m` (V135, was V94) exactly:
 * under 2 km reads "1 km"; under 10 km whole km; under 50 km 5 km steps; under 100 km 10 km steps;
 * under 250 km 25 km steps; beyond that 50 km steps (G3-G: the 250 and 500 km radius steps).
 */
fun Double.toPublicDistanceMeters(): Int =
    when {
        this < 2_000.0 -> 1_000
        this < 10_000.0 -> (floor(this / 1_000.0) * 1_000).toInt()
        this < 50_000.0 -> (floor(this / 5_000.0) * 5_000).toInt()
        this < 100_000.0 -> (floor(this / 10_000.0) * 10_000).toInt()
        this < 250_000.0 -> (floor(this / 25_000.0) * 25_000).toInt()
        else -> (floor(this / 50_000.0) * 50_000).toInt()
    }

fun Double.toPublicDistanceLabel(): String =
    formatDistanceForUnit(
        distanceMeters = toPublicDistanceMeters(),
        fallbackLabel = null,
        distanceUnit = AppSettings.UNIT_METRIC,
    ).orEmpty()

/**
 * Coarse-location rules shared by every discovery surface (Grid, Swipe deck ordering, Playing
 * Tonight, profile peek). Every observable distance, ordering key and radius membership is a
 * function of (viewer cell, target cell) only.
 */
object CoarseLocation {
    /** Cell size in degrees (both axes). 0.01 deg is ~1.1 km north-south. */
    const val CELL_DEGREES: Double = 0.01

    /**
     * Upper bound on |cell distance - raw distance| for two points: each point is at most half a
     * cell diagonal (~786 m at the equator) from its cell centre. Raw-geom index pre-filters pad the
     * radius by this so the exact cell-to-cell test never misses a candidate.
     */
    const val CELL_PAD_METERS: Double = 1_600.0

    /**
     * SEC-5 (#31): radius membership of a member who hides distance is judged from their effective
     * point snapped to this coarser grid (SQL `pynapli_hidden_distance_point`, V187), never from their
     * 0.01-degree cell, so stepping the radius and moving one's own centre can bracket them only to this
     * block (~5.6 km north-south, narrower east-west away from the equator). The same size as the Tonight
     * "Just my city" fallback ([com.pynapli.server.tonight.JdbcTonightFeedRepository]).
     */
    const val HIDDEN_DISTANCE_CELL_DEGREES: Double = 0.05

    /**
     * Upper bound on how far a hidden-distance member's coarse point sits from their stored cell: half
     * the diagonal of a [HIDDEN_DISTANCE_CELL_DEGREES] block at the equator (~3.94 km), rounded up.
     */
    const val HIDDEN_DISTANCE_PAD_METERS: Double = 4_000.0

    /**
     * The pad every radius pre-filter adds to the radius step, so the exact membership test that runs
     * after it never misses anyone: the cell slack for members who show distance, the coarse-block slack
     * for members who hide it (SEC-5), whichever is larger.
     *
     * Cost (SEC-5 review #7): the index pre-filters read only `user_locations` / `travel_locations`, which
     * don't know who hides distance, so the larger pad applies to everyone: about 2.8x the candidate area
     * at the 2 km step and 1.9x at 5 km (under 1.4x from 25 km). The extra ring is dropped by the exact
     * membership test before any ranking; a geometry index that knew show_distance would need a
     * denormalised column, not worth it at this cost.
     */
    const val PREFILTER_PAD_METERS: Double = HIDDEN_DISTANCE_PAD_METERS

    /**
     * SEC-5 review #7: SQL for radius membership from an already computed cell-to-cell [distance], so a rank
     * pays the spheroid distance once per candidate: the hidden-distance block distance only for members who
     * hide distance, else [distance] itself. Exactly `pynapli_membership_distance_m(show, viewer, target)`
     * (V187) when [distance] is `pynapli_coarse_distance_m(viewer, target)`: `IS FALSE`, so NULL settings keep
     * the cell distance.
     */
    fun membershipFromDistanceSql(
        showDistance: String,
        viewer: String,
        target: String,
        distance: String,
    ): String =
        "CASE WHEN $showDistance IS FALSE " +
            "THEN ST_Distance(pynapli_location_cell($viewer), pynapli_hidden_distance_point($target)) " +
            "ELSE $distance END"

    /**
     * SEC-5 (#33): the smallest order-bucket edge, in whole km, at or above [km]. Order buckets are the
     * distance label's buckets (`pynapli_order_bucket_m`, V187 = [toPublicDistanceMeters]), so "bucket
     * below E km" means "cell distance below E km" only when E is an edge: 2..10, then 5 km steps to 50,
     * 10 km steps to 100, 25 km steps to 250, then 50 km steps.
     */
    fun orderBucketEdgeKmAtOrAbove(km: Int): Int =
        when {
            km <= 2 -> 2
            km <= 10 -> km
            km <= 50 -> ceilTo(km, 5)
            km <= 100 -> ceilTo(km, 10)
            km <= 250 -> ceilTo(km, 25)
            else -> ceilTo(km, 50)
        }

    private fun ceilTo(
        value: Int,
        step: Int,
    ): Int = ((value + step - 1) / step) * step

    /**
     * Discovery radius steps (L-09). A requested radius is rounded UP to the next step, so moving a
     * radius slider metre by metre can never be used to binary-search someone's distance: the only
     * membership tests an attacker can run are these eight circles, and membership itself is a
     * cell-to-cell test. One list with the clients (DiscoveryRadiusSteps in :shared), whose sliders
     * offer and label exactly these steps.
     */
    val RADIUS_STEPS_METERS: List<Int> = DiscoveryRadiusSteps.METERS

    fun snapRadiusMeters(requestedMeters: Int): Int = DiscoveryRadiusSteps.snapUp(requestedMeters)

    /** The largest radius step (500 km since G3-G): the farthest a home Grid or Swipe deck searches. */
    val MAX_RADIUS_METERS: Int = DiscoveryRadiusSteps.MAX_METERS

    /**
     * G3-G: radius steps above this (250 and 500 km) take everyone within this radius (exactly the
     * 100 km pre-filter) plus a BOUNDED pool beyond it, the [WIDE_POOL_CAP] nearest homes and the
     * [WIDE_POOL_CAP] nearest Travel points, instead of every member inside the circle. Wide steps exist
     * for sparse rural areas, where the pool never fills and nothing changes; in a dense metro a 500 km
     * circle would otherwise rank millions of rows on each request. Like Grindr, the far edge of a dense
     * grid is a head count, not a distance. Because the 100 km set is always included, a wide step is
     * always a superset of the 100 km step (and 500 km of 250 km).
     */
    const val WIDE_RADIUS_ABOVE_METERS: Int = 100_000

    /** See [WIDE_RADIUS_ABOVE_METERS]. A wide-step rank costs a dense 100 km rank plus at most 10,000 ids. */
    const val WIDE_POOL_CAP: Int = 5_000

    /**
     * SQL: the candidate-id pre-filter every discovery rank uses (Grid, Swipe): anyone whose home or
     * active Travel point is within the padded radius of [viewer]'s cell, from the GiST indexes. Binds
     * TWO parameters, both the padded radius (radius + [PREFILTER_PAD_METERS]); the exact membership test
     * runs after it.
     *
     * Up to 100 km this is every member in the circle, exactly as before G3-G. Above it (250 and 500
     * km) it is everyone within 100 km (inlined literal radius) plus two index-ordered nearest-first
     * scans out to the radius, each cut at [WIDE_POOL_CAP]. That cut leaks
     * nothing finer than the Grid already shows: user_locations holds only cells (V116) and a Travel
     * point is the public point the Grid ranks from, so "among the nearest N" is a function of cell
     * distances, the same order the Grid's own nearest-first cards reveal.
     */
    fun nearbyIdsSql(
        radiusMeters: Int,
        viewer: String = "v",
    ): String =
        if (radiusMeters <= WIDE_RADIUS_ABOVE_METERS) {
            """
            SELECT near_home.user_id
            FROM viewer_location $viewer
            JOIN user_locations near_home ON ST_DWithin($viewer.geom, near_home.geom, ?)
            UNION
            SELECT near_travel.user_id
            FROM viewer_location $viewer
            JOIN travel_locations near_travel
              ON near_travel.status = 'active'
             AND near_travel.active_until IS NULL
             AND pynapli_travel_held(near_travel.user_id)
             AND ST_DWithin($viewer.geom, near_travel.geom, ?)
            """.trimIndent()
        } else {
            // Everyone within 100 km first (uncapped, exactly the 100 km pre-filter), so a wide step is
            // always a superset of the 100 km step; then the capped nearest-first pools out to the radius.
            val innerPadded = WIDE_RADIUS_ABOVE_METERS + PREFILTER_PAD_METERS
            """
            SELECT inner_home.user_id
            FROM viewer_location $viewer
            JOIN user_locations inner_home ON ST_DWithin($viewer.geom, inner_home.geom, $innerPadded)
            UNION
            SELECT inner_travel.user_id
            FROM viewer_location $viewer
            JOIN travel_locations inner_travel
              ON inner_travel.status = 'active'
             AND inner_travel.active_until IS NULL
             AND pynapli_travel_held(inner_travel.user_id)
             AND ST_DWithin($viewer.geom, inner_travel.geom, $innerPadded)
            UNION
            """.trimIndent() + "\n" + widePoolIdsSql(viewer)
        }

    /**
     * SQL: the bounded part of a wide step's pre-filter (G3-G): the [WIDE_POOL_CAP] nearest homes and the
     * [WIDE_POOL_CAP] nearest active Travel points within the padded radius. Binds TWO parameters, both
     * the padded radius. [nearbyIdsSql] unions it after the uncapped 100 km set; the Grid's dense pre-cut
     * (JdbcGridRankSql) reuses it to test whether a boosted or hidden-distance member is in that set.
     */
    fun widePoolIdsSql(viewer: String = "v"): String =
        """
        SELECT near_home.user_id
        FROM viewer_location $viewer
        CROSS JOIN LATERAL (
            SELECT pool_home.user_id
            FROM user_locations pool_home
            WHERE ST_DWithin($viewer.geom, pool_home.geom, ?)
            ORDER BY pool_home.geom <-> $viewer.geom
            LIMIT $WIDE_POOL_CAP
        ) near_home
        UNION
        SELECT near_travel.user_id
        FROM viewer_location $viewer
        CROSS JOIN LATERAL (
            SELECT pool_travel.user_id
            FROM travel_locations pool_travel
            WHERE pool_travel.status = 'active'
              AND pool_travel.active_until IS NULL
              AND pynapli_travel_held(pool_travel.user_id)
              AND ST_DWithin($viewer.geom, pool_travel.geom, ?)
            ORDER BY pool_travel.geom <-> $viewer.geom
            LIMIT $WIDE_POOL_CAP
        ) near_travel
        """.trimIndent()

    /**
     * Cache / ordering key of a viewer cell: the snapped cell centre in hundredths of a degree. Built
     * from the SQL-snapped coordinates (already multiples of [CELL_DEGREES]) so it is exact.
     */
    fun cellKey(
        snappedLongitude: Double,
        snappedLatitude: Double,
    ): Pair<Int, Int> = Math.round(snappedLongitude / CELL_DEGREES).toInt() to Math.round(snappedLatitude / CELL_DEGREES).toInt()

    /** SQL: the cell of a geography expression. */
    fun cellSql(geography: String): String = "pynapli_location_cell($geography)"

    /** SQL: cell-to-cell distance in metres between two geography expressions. */
    fun coarseDistanceSql(
        a: String,
        b: String,
    ): String = "pynapli_coarse_distance_m($a, $b)"
}
