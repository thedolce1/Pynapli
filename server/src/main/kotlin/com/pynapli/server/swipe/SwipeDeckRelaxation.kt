package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.profile.DiscoveryTagTaxonomies

/**
 * One rung of the relaxation ladder: the cumulative filters and radius to deal with, and which rung.
 * Cards dealt by any rung are outside the viewer's filters (`outsideYourFilters`).
 */
internal data class SwipeRelaxationStep(
    val key: String,
    val filters: DiscoveryFilters,
    val radiusMeters: Int,
)

/**
 * Never-empty deck (FILTERS_SPEC "Swipe relaxation", SWIPE_IMPLEMENTATION_SPEC "Default Deck /
 * Never-Empty"). When the strict first pass is below [lowWaterMark], SwipeDeckQueryAction walks a fixed
 * ladder of rungs, each relaxing a little more than the one before, and stops as soon as the page is
 * full (S2-3; it used to drop every soft filter at once). The rungs, in order, each cumulative and
 * skipped when it would change nothing:
 *
 *  1. [AGE_3]: the age range widened by 3 years each side (never below 18 or above 99);
 *  2. [AGE_6]: widened by 6 years each side (age never drops entirely);
 *  3. [LOOKING_FOR]: intents and solo / together / social styles dropped;
 *  4. [LIFESTYLE]: swap / room / experience groups and other lifestyle tags, boundaries, logistics
 *     and the legacy relationship contexts dropped;
 *  5. [VERIFIED_AND_WHO]: "Verified only" (and face / age verified) and Who (Linked / Singles) dropped;
 *  6. [RADIUS]: the radius doubled, rounded up to its step, capped (S2-2: at home a Free or Social
 *     viewer's cap is their contact reach; a browsed city's is 100 km).
 *
 * A filter whose dealbreaker lock is on never relaxes, at any rung. Never relaxed, locked or not:
 * gender, orientation, "Verified couples only" (founder decision 2026-11-18), the partner filters and
 * "No single men" (plan G2-3), "Has photos" and "Has private album".
 */
internal object SwipeDeckRelaxation {
    // Below this, the deck is considered "low" and relaxation is attempted on
    // non-dealbreaker filters (FILTERS_SPEC L373 + L403-409). Threshold is the
    // larger of limit/3 and MIN_RELAXATION_THRESHOLD so micro-relaxations on
    // very small page requests still fire when the deck is essentially empty.
    private const val MIN_RELAXATION_THRESHOLD = 3
    private const val MIN_FILTER_AGE = 18
    private const val MAX_FILTER_AGE = 99

    const val AGE_3 = "age+3"
    const val AGE_6 = "age+6"
    const val LOOKING_FOR = "lookingFor"
    const val LIFESTYLE = "lifestyle"
    const val VERIFIED_AND_WHO = "verifiedAndWho"
    const val RADIUS = "radius"

    fun lowWaterMark(limit: Int): Int = (limit / 3).coerceAtLeast(MIN_RELAXATION_THRESHOLD)

    /** The ladder for these filters (see the object doc); empty when nothing may relax. */
    fun steps(
        filters: DiscoveryFilters,
        radiusMeters: Int,
        maxRadiusMeters: Int,
        dealbreakers: Set<String>,
    ): List<SwipeRelaxationStep> {
        val steps = ArrayList<SwipeRelaxationStep>()
        var current = filters

        fun rung(
            key: String,
            next: DiscoveryFilters,
        ) {
            if (next != current) {
                current = next
                steps += SwipeRelaxationStep(key, next, radiusMeters)
            }
        }

        if (SwipeDealbreakerKey.AGE !in dealbreakers) {
            rung(AGE_3, widenAge(filters, years = 3))
            rung(AGE_6, widenAge(filters, years = 6))
        }
        rung(
            LOOKING_FOR,
            current.copy(
                intents = if (SwipeDealbreakerKey.INTENTS in dealbreakers) current.intents else emptySet(),
                discoveryStyles = if (SwipeDealbreakerKey.DISCOVERY_STYLES in dealbreakers) current.discoveryStyles else emptySet(),
            ),
        )
        rung(
            LIFESTYLE,
            current.copy(
                lifestyleTags = relaxLifestyleTags(current.lifestyleTags, dealbreakers),
                boundaryItems = if (SwipeDealbreakerKey.BOUNDARIES in dealbreakers) current.boundaryItems else emptySet(),
                logisticsTags = emptySet(),
                relationshipContexts = emptySet(),
            ),
        )
        val verifiedLocked = SwipeDealbreakerKey.VERIFIED in dealbreakers
        rung(
            VERIFIED_AND_WHO,
            // "Verified couples only" is carried unchanged by copy: it never relaxes.
            current.copy(
                verifiedOnly = verifiedLocked && current.verifiedOnly,
                facePhotoVerifiedOnly = verifiedLocked && current.facePhotoVerifiedOnly,
                ageVerifiedOnly = verifiedLocked && current.ageVerifiedOnly,
                linkedOnly = if (SwipeDealbreakerKey.LINKED_ONLY in dealbreakers) current.linkedOnly else null,
            ),
        )
        val widened = CoarseLocation.snapRadiusMeters(relaxRadius(radiusMeters, maxRadiusMeters, dealbreakers))
        if (widened > radiusMeters) {
            steps += SwipeRelaxationStep(RADIUS, current, widened)
        }
        return steps
    }

    fun hasRelaxableFilters(
        filters: DiscoveryFilters,
        radiusMeters: Int,
        maxRadiusMeters: Int,
        dealbreakers: Set<String>,
    ): Boolean = steps(filters, radiusMeters, maxRadiusMeters, dealbreakers).isNotEmpty()

    /**
     * The filters of the last filter rung: everything that may relax, relaxed (age widened by 6 years).
     * Founder rule (2026-11-18): "Verified couples only" is a trust filter and never relaxes, locked or
     * not, so `copy` carries it unchanged. The partner filters and "No single men" (plan G2-3) follow
     * the same rule: they describe who the viewer wants to meet as a couple (they keep implying Linked
     * even when a non-dealbreaker linkedOnly relaxes away).
     */
    fun relaxFilters(
        filters: DiscoveryFilters,
        dealbreakers: Set<String>,
    ): DiscoveryFilters =
        steps(filters, radiusMeters = 0, maxRadiusMeters = 0, dealbreakers = dealbreakers + SwipeDealbreakerKey.DISTANCE)
            .lastOrNull()
            ?.filters ?: filters

    private fun widenAge(
        filters: DiscoveryFilters,
        years: Int,
    ): DiscoveryFilters =
        filters.copy(
            minimumAge = filters.minimumAge?.let { (it - years).coerceAtLeast(MIN_FILTER_AGE) },
            maximumAge = filters.maximumAge?.let { (it + years).coerceAtMost(MAX_FILTER_AGE) },
        )

    /** Keeps only the lifestyle groups the viewer marked as dealbreakers. */
    private fun relaxLifestyleTags(
        tags: Set<String>,
        dealbreakers: Set<String>,
    ): Set<String> {
        val groups = DiscoveryTagTaxonomies.lifestyleFilterGroups(tags)
        return buildSet {
            if (SwipeDealbreakerKey.SWAP in dealbreakers) addAll(groups.swap)
            if (SwipeDealbreakerKey.ROOM in dealbreakers) addAll(groups.room)
            if (SwipeDealbreakerKey.EXPERIENCE in dealbreakers) addAll(groups.experience)
        }
    }

    fun relaxRadius(
        radiusMeters: Int,
        maxRadiusMeters: Int,
        dealbreakers: Set<String>,
    ): Int =
        if (SwipeDealbreakerKey.DISTANCE in dealbreakers) {
            radiusMeters
        } else {
            (radiusMeters * 2).coerceAtMost(maxRadiusMeters)
        }
}
