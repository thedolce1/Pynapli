package com.pynapli.shared.distance

/**
 * The only discovery radii the server ever tests (L-09, server CoarseLocation): any requested radius
 * snaps UP to the next step, so a slider moved metre by metre can't binary-search where someone is.
 * Shared so the client's slider offers exactly these steps and labels exactly the radius the server
 * uses (a continuous slider showing "26 km" while the server searched 50 km lied).
 *
 * G3-G (rural and sparse areas): 250 km and 500 km follow 100 km, so a member in the countryside can
 * pick a radius that holds people. They are also the steps of the Grid's sparse widening ladder.
 */
object DiscoveryRadiusSteps {
    val METERS: List<Int> = listOf(2_000, 5_000, 10_000, 25_000, 50_000, 100_000, 250_000, 500_000)

    /** The largest step: the farthest any home Grid or Swipe deck searches (Explore covers farther). */
    val MAX_METERS: Int = METERS.last()

    /** The step the server uses for [requestedMeters]: the first step at or above it, else the largest. */
    fun snapUp(requestedMeters: Int): Int = METERS.firstOrNull { it >= requestedMeters } ?: METERS.last()

    /** Index of [meters]'s step in [METERS] (after [snapUp]). */
    fun indexOf(meters: Int): Int = METERS.indexOf(snapUp(meters))

    /**
     * P-4 "Widen distance": the step after [currentMeters]'s (as the server snaps it) that is still within
     * [maxMeters] (null: up to [MAX_METERS]), or null when there is none.
     */
    fun nextWiderWithin(
        currentMeters: Int,
        maxMeters: Int?,
    ): Int? {
        val current = snapUp(currentMeters)
        val cap = maxMeters ?: MAX_METERS
        return METERS.firstOrNull { it > current && it <= cap }
    }
}
