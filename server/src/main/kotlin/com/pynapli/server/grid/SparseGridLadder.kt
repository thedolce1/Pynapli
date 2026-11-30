package com.pynapli.server.grid

import com.pynapli.server.distance.CoarseLocation

/**
 * G3-G "rural and sparse areas, Grindr-style". Grindr's grid is the people closest to you, nearest
 * first, whatever the distance: it fills up in the countryside as in a city, and its plans limit how
 * many profiles you see, not how far away they are. Pynapli keeps a radius slider (a swinger picking
 * "within 25 km" means it), but a first page that would show fewer than [SPARSE_FIRST_PAGE] people
 * climbs this ladder one radius step at a time until a step holds enough people or the cap is reached.
 *
 * [SPARSE_FIRST_PAGE] is 12, the smallest page (GridService.MIN_PAGE_SIZE), not a whole plan page (60):
 * - a member's chosen radius is overridden only when their Grid is close to empty, not when it merely
 *   holds fewer than a page (a 2 km Grid with 40 people stays a 2 km Grid);
 * - the rank tier sorts before distance (boosted first, dormant or photo-less last), so every widening
 *   lets farther people outrank demoted locals; widening less keeps locals first;
 * - the same count decides a member's home sparse radius, and so who a Free or Social member may contact
 *   beyond 100 km (DestinationReachPolicy): at 60 most suburbs would get 250 km reach and the Select
 *   gate on reaching other cities would mean little. Rural members can always pick 250 or 500 km too.
 *
 * Every step is a DiscoveryRadiusSteps step, ranked cell to cell like any other request, so widening
 * adds no new membership test. Steps above 100 km rank a bounded nearest-first candidate pool
 * (CoarseLocation.nearbyIdsSql), so the ladder stays cheap even when filters make a metro look sparse.
 */
object SparseGridLadder {
    /** The ladder's steps; a request climbs only the steps above the radius it asked for. */
    val STEPS_METERS: List<Int> = listOf(100_000, 250_000, 500_000)

    /** A first page with fewer visible people than this climbs the ladder. */
    const val SPARSE_FIRST_PAGE: Int = 12

    /** The home Grid never widens past 500 km; Explore ("Browse a city") is for farther. */
    const val HOME_CAP_METERS: Int = 500_000

    /** A G3-C browse widens no farther than 100 km, as before G3-G: the wider steps are the home grid's. */
    const val BROWSE_CAP_METERS: Int = 100_000

    /** The steps a first page at [radiusMeters] may climb, nearest first, none above [capMeters]. */
    fun stepsAbove(
        radiusMeters: Int,
        capMeters: Int,
    ): List<Int> = STEPS_METERS.filter { it > radiusMeters && it <= capMeters }

    init {
        // The ladder only ever tests radius steps the server already tests (L-09).
        check(STEPS_METERS.all { it in CoarseLocation.RADIUS_STEPS_METERS })
        check(HOME_CAP_METERS == CoarseLocation.MAX_RADIUS_METERS)
    }
}
