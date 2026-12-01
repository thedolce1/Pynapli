package com.pynapli.app.location

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/**
 * Web Mercator in MapLibre's logical units (a 512-unit world at zoom 0; dp on Android, points on
 * iOS), so common code can place Compose markers over a north-up, untilted native map from its
 * reported camera alone. Rotation and tilt are off in every renderer, which is what makes this exact.
 */
internal object MapProjection {
    private const val TILE_SIZE = 512.0
    private const val MAX_LATITUDE = 85.05112878

    fun worldSize(zoom: Double): Double = TILE_SIZE * 2.0.pow(zoom)

    fun worldX(
        longitude: Double,
        zoom: Double,
    ): Double = (longitude + 180.0) / 360.0 * worldSize(zoom)

    fun worldY(
        latitude: Double,
        zoom: Double,
    ): Double {
        val clamped = latitude.coerceIn(-MAX_LATITUDE, MAX_LATITUDE) * PI / 180.0
        return (1.0 - ln(tan(PI / 4.0 + clamped / 2.0)) / PI) / 2.0 * worldSize(zoom)
    }

    fun longitudeAt(
        worldX: Double,
        zoom: Double,
    ): Double = worldX / worldSize(zoom) * 360.0 - 180.0

    fun latitudeAt(
        worldY: Double,
        zoom: Double,
    ): Double {
        val n = PI * (1.0 - 2.0 * worldY / worldSize(zoom))
        return (2.0 * atan(exp(n)) - PI / 2.0) * 180.0 / PI
    }

    /**
     * Where [point] is drawn on a [widthDp] x [heightDp] map showing [camera], in logical units from
     * the map's top-left corner. Takes the short way round the antimeridian.
     */
    fun toScreen(
        camera: MapCamera,
        point: MapPoint,
        widthDp: Double,
        heightDp: Double,
    ): Pair<Double, Double> {
        val size = worldSize(camera.zoom)
        var dx = worldX(point.longitude, camera.zoom) - worldX(camera.center.longitude, camera.zoom)
        if (dx > size / 2) dx -= size
        if (dx < -size / 2) dx += size
        val dy = worldY(point.latitude, camera.zoom) - worldY(camera.center.latitude, camera.zoom)
        return (widthDp / 2.0 + dx) to (heightDp / 2.0 + dy)
    }

    /**
     * The camera centre that puts [focus] [offsetDownDp] logical units below the middle of the map,
     * e.g. in the middle of the strip a top floater and a bottom sheet leave uncovered.
     */
    fun centreShowingAbove(
        focus: MapPoint,
        zoom: Double,
        offsetDownDp: Double,
    ): MapPoint {
        val y = worldY(focus.latitude, zoom) - offsetDownDp
        return MapPoint(latitudeAt(y, zoom), focus.longitude)
    }
}
