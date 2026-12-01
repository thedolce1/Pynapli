package com.pynapli.server.tonight

import com.pynapli.server.media.MediaImageSet
import com.pynapli.shared.network.dto.TonightBubbleThumbnailDto
import com.pynapli.shared.network.dto.TonightMapBubbleDto
import kotlin.math.roundToInt

/**
 * Where one feed row sits on the Tonight map (T1): its bubble, the bubble's point, and the coarse
 * `zoneKey` the row carries. Never finer than the zone centre or the city point.
 */
internal data class TonightPlacement(
    val bubbleKey: String,
    val latitude: Double,
    val longitude: Double,
    val zoneKey: String,
    val placeLabel: String?,
)

/**
 * Tonight T1 map placement and bubbles (PLAYING_TONIGHT_SPEC "Map"). Pure functions over rows that
 * already passed every feed rule, so a bubble can only ever summarise what the list shows.
 */
internal object TonightMapBubbles {
    /** At most this many thumbnails per bubble (founder 2026-11-30). */
    const val MAX_THUMBNAILS = 3

    /**
     * The row's placement, or null when it has none: an owner who hides distance is list-only (the
     * zone is location too, L-11), so is a together session whose partner hides distance or is
     * incognito, and a city session whose city point could not be computed fails closed rather than
     * falling back to the finer zone.
     */
    fun placementFor(row: TonightFeedRow): TonightPlacement? {
        // T2: a session planned for later tonight is a list-only "Later" row until it goes live.
        if (row.startsLaterAt != null) return null
        if (!row.ownerShowDistance) return null
        // A couple is on the map only if BOTH partners would be: either one hiding distance or
        // browsing incognito keeps the together session in the list only.
        if (row.partnerHidesLocation) return null
        if (row.locationPrecision == TONIGHT_PRECISION_CITY) {
            val city = row.cityPoint ?: return null
            // The directory point (or the 0.05-degree fallback) in whole hundredths: one key per place.
            val latE2 = (city.latitude * 100).roundToInt()
            val lonE2 = (city.longitude * 100).roundToInt()
            return TonightPlacement(
                bubbleKey = "c:${latE2}_$lonE2",
                latitude = latE2 / 100.0,
                longitude = lonE2 / 100.0,
                zoneKey = "${Math.floorDiv(lonE2, 2)}_${Math.floorDiv(latE2, 2)}",
                placeLabel = city.name,
            )
        }
        return TonightPlacement(
            bubbleKey = "z:${row.ownerZoneX}_${row.ownerZoneY}",
            latitude = zoneCentreDegrees(row.ownerZoneY),
            longitude = zoneCentreDegrees(row.ownerZoneX),
            zoneKey = "${row.ownerZoneX}_${row.ownerZoneY}",
            placeLabel = null,
        )
    }

    /**
     * Centre of zone [index] on one axis. Zone n holds the cells centred at 2n and 2n+1 hundredths
     * (V116: floor(k / 2)); each cell spans half a hundredth either side, so the zone spans
     * [2n - 0.5, 2n + 1.5] hundredths and its centre is (2n + 0.5) hundredths of a degree.
     */
    fun zoneCentreDegrees(index: Int): Double = (2 * index + 0.5) / 100.0

    /**
     * One bubble per placement key, in feed order (the feed's coarse order, never exact distance).
     * Thumbnails are the first [MAX_THUMBNAILS] owner photos the feed rows already carry.
     */
    fun bubblesFor(
        placed: List<Pair<TonightFeedRow, TonightPlacement>>,
        images: MediaImageSet,
    ): List<TonightMapBubbleDto> =
        placed
            .groupBy { (_, placement) -> placement.bubbleKey }
            .map { (bubbleKey, group) ->
                val placement = group.first().second
                TonightMapBubbleDto(
                    bubbleKey = bubbleKey,
                    latitude = placement.latitude,
                    longitude = placement.longitude,
                    count = group.size,
                    thumbnails =
                        group
                            .mapNotNull { (row, _) -> images.tile(row.ownerThumbnailMediaAssetId) }
                            .take(MAX_THUMBNAILS)
                            .map { TonightBubbleThumbnailDto(url = it.url, cacheKey = it.cacheKey) },
                    sessionIds = group.map { (row, _) -> row.sessionId.toString() },
                    placeLabel = placement.placeLabel,
                )
            }
}
