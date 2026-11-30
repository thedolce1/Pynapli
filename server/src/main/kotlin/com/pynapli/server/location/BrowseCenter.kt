package com.pynapli.server.location

import com.pynapli.server.distance.CoarseLocation
import java.util.Locale
import kotlin.math.roundToLong

/**
 * G3-C "Browse a city": the viewer-only search centre a browse token carries. Always the centre of a
 * 0.01-degree location cell (the same cell every stored location is read through), so it is never
 * more precise than a resident's own cell and two browsers of one place share a rank origin.
 *
 * It only ever replaces the VIEWER's centre in the discovery SQL. Nobody else's query reads it, so a
 * browser never appears at the destination, and nothing about it is stored.
 */
data class BrowseCenter(
    val latitude: Double,
    val longitude: Double,
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "Browse latitude out of range." }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Browse longitude out of range." }
    }

    /**
     * SQL geography literal of this centre. Inlined rather than bound so every viewer-centre CTE can
     * take it without shifting the positional binds after it; both values are range-checked finite
     * doubles formatted with a fixed locale, never client text.
     */
    fun sqlPoint(): String = "ST_SetSRID(ST_MakePoint(${format(longitude)}, ${format(latitude)}), 4326)::geography"

    /** Stable key of the cell, for cursor scopes ("lat:lng" in hundredths of a degree). */
    fun cellKey(): String {
        val (longitudeE2, latitudeE2) = CoarseLocation.cellKey(snappedLongitude = longitude, snappedLatitude = latitude)
        return "$latitudeE2:$longitudeE2"
    }

    companion object {
        /** The centre of the cell holding ([latitude], [longitude]), as `pynapli_location_cell` snaps it. */
        fun cellOf(
            latitude: Double,
            longitude: Double,
        ): BrowseCenter =
            BrowseCenter(
                latitude = snap(latitude).coerceIn(-90.0, 90.0),
                longitude = snap(longitude).coerceIn(-180.0, 180.0),
            )

        private fun snap(value: Double): Double = (value / CoarseLocation.CELL_DEGREES).roundToLong() * CoarseLocation.CELL_DEGREES

        private fun format(value: Double): String = String.format(Locale.ROOT, "%.6f", value)
    }
}

/**
 * SQL for the viewer's discovery centre: the browse centre when browsing, else the active Travel
 * point, else home. [travelGeom] and [homeGeom] are the calling query's column expressions. Callers
 * keep reading `user_locations` in FROM, so a viewer with no location of their own still gets
 * LOCATION_REQUIRED while browsing.
 */
internal fun viewerCenterGeomSql(
    browseCenter: BrowseCenter?,
    travelGeom: String = "COALESCE(tl.own_geom, tl.geom)",
    homeGeom: String = "ul.own_geom",
): String =
    if (browseCenter == null) {
        "COALESCE($travelGeom, $homeGeom)"
    } else {
        "COALESCE(${browseCenter.sqlPoint()}, $travelGeom, $homeGeom)"
    }
