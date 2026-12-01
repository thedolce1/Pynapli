package com.pynapli.app.tonight

import androidx.compose.runtime.Immutable
import com.pynapli.app.location.MapBubbleMarker
import com.pynapli.app.location.MapPoint
import com.pynapli.app.location.MapProjection
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * One Tonight map bubble (T1), mapped from [com.pynapli.shared.network.dto.TonightMapBubbleDto]: a
 * ~2 km zone centre or a city point (never finer), how many feed sessions it holds, and up to three
 * of their thumbnails. Its sessions are the feed rows whose `bubbleKey` is [key].
 */
@Immutable
data class TonightBubbleUi(
    val key: String,
    val latitude: Double,
    val longitude: Double,
    val count: Int,
    val thumbnailUrls: List<String> = emptyList(),
    val sessionIds: List<String> = emptyList(),
    val placeLabel: String? = null,
)

/** List or map: the toggle at the top of the Tonight feed (remembered for the app session). */
enum class TonightViewMode {
    Map,
    List,
}

/**
 * Bubbles that would overlap at the current zoom, merged into one marker. Clustering is done in world
 * coordinates at a quantised zoom, so panning never regroups markers (only zooming does), and a merged
 * marker sits on its biggest member's point: a real zone centre or city point, never an average.
 */
@Immutable
data class TonightMapCluster(
    val key: String,
    val memberKeys: Set<String>,
    val point: MapPoint,
    val count: Int,
    val thumbnailUrls: List<String>,
    val placeLabel: String?,
)

internal object TonightMapClustering {
    /** Bubbles closer than this many logical units (dp) merge. Roughly one marker's width. */
    const val MERGE_DISTANCE_DP = 56.0

    /** Zoom is quantised to half levels before clustering, so a pinch doesn't regroup every frame. */
    fun quantisedZoom(zoom: Double): Double = floor(zoom * 2.0) / 2.0

    fun clusters(
        bubbles: List<TonightBubbleUi>,
        zoom: Double,
    ): List<TonightMapCluster> {
        val z = quantisedZoom(zoom)
        val remaining = bubbles.sortedWith(compareByDescending<TonightBubbleUi> { it.count }.thenBy { it.key }).toMutableList()
        val result = mutableListOf<TonightMapCluster>()
        while (remaining.isNotEmpty()) {
            val anchor = remaining.removeAt(0)
            val ax = MapProjection.worldX(anchor.longitude, z)
            val ay = MapProjection.worldY(anchor.latitude, z)
            val members = mutableListOf(anchor)
            val iterator = remaining.iterator()
            while (iterator.hasNext()) {
                val other = iterator.next()
                val dx = MapProjection.worldX(other.longitude, z) - ax
                val dy = MapProjection.worldY(other.latitude, z) - ay
                if (sqrt(dx * dx + dy * dy) < MERGE_DISTANCE_DP) {
                    members += other
                    iterator.remove()
                }
            }
            result +=
                TonightMapCluster(
                    key = members.map { it.key }.sorted().joinToString("|"),
                    memberKeys = members.mapTo(mutableSetOf()) { it.key },
                    point = MapPoint(anchor.latitude, anchor.longitude),
                    count = members.sumOf { it.count },
                    thumbnailUrls = members.flatMap { it.thumbnailUrls }.take(MAX_MARKER_THUMBNAILS),
                    placeLabel = if (members.size == 1) anchor.placeLabel else null,
                )
        }
        return result
    }

    /** The markers a renderer shows: clusters (gold, tappable) plus the viewer's own dot. */
    fun markers(
        clusters: List<TonightMapCluster>,
        selectedKeys: Set<String>,
        viewer: MapPoint?,
    ): List<MapBubbleMarker> =
        clusters.map { cluster ->
            MapBubbleMarker(
                key = cluster.key,
                point = cluster.point,
                count = cluster.count,
                label = bubbleLabel(cluster.count),
                thumbnailUrls = cluster.thumbnailUrls,
                selected = cluster.memberKeys.isNotEmpty() && selectedKeys.containsAll(cluster.memberKeys),
            )
        } +
            listOfNotNull(
                viewer?.let { MapBubbleMarker(key = VIEWER_MARKER_KEY, point = it, count = 0, label = "You", isViewer = true) },
            )

    const val VIEWER_MARKER_KEY = "viewer"
    const val MAX_MARKER_THUMBNAILS = 3
}

/** "3 tonight": the marker's count (shown even at 1, founder 2026-11-30). */
internal fun bubbleLabel(count: Int): String = "$count tonight"
