package com.pynapli.server.location

import com.pynapli.server.db.withConnection
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.grid.SparseGridLadder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * G3-G: a member's HOME sparse radius, the radius the Grid's sparse ladder would reach from the cell of
 * their effective point (their own Travel pin while in Travel mode, else home), with no filters. It is
 * 100 km where at least [SparseGridLadder.SPARSE_FIRST_PAGE] other discoverable people live within
 * 100 km, else 250 km where they live within 250 km, else 500 km (the cap). DestinationReachPolicy uses
 * it so a rural Free or Social member may contact anyone their own widened Grid shows them.
 *
 * It depends only on the CELL, never on who asks: the count uses exactly the Grid's discoverability
 * rule and ignores every per-viewer exclusion (blocks, hides, filters), and the answer is cached per
 * cell for a few minutes. So it says nothing about the actor, and a hidden member (incognito, off the
 * Grid, quarantined) never moves anyone's radius. It is always a radius step, judged cell to cell.
 * Because it ignores per-viewer exclusions it can count people the actor's own Grid does not show them
 * (blocks, hides): the step is a coarse count signal about the cell, never an identity or a distance.
 */
fun interface HomeSparseRadius {
    /** 100_000, 250_000 or 500_000; 100_000 for an actor with no location. */
    suspend fun reachMetersFor(actorUserId: UUID): Int
}

class JdbcHomeSparseRadius(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofMinutes(5),
    private val maxEntries: Int = 50_000,
) : HomeSparseRadius {
    private val byCell = ConcurrentHashMap<Pair<Int, Int>, CachedSparseRadius>()

    override suspend fun reachMetersFor(actorUserId: UUID): Int =
        dataSource.withConnection { connection ->
            val cell = connection.actorCell(actorUserId) ?: return@withConnection SparseGridLadder.STEPS_METERS.first()
            val key = CoarseLocation.cellKey(snappedLongitude = cell.first, snappedLatitude = cell.second)
            val now = clock.instant()
            byCell[key]?.takeIf { it.expiresAt.isAfter(now) }?.let { return@withConnection it.radiusMeters }
            val radius =
                SparseGridLadder.STEPS_METERS.dropLast(1).firstOrNull { step ->
                    connection.discoverableWithin(cell.first, cell.second, step) >= NEIGHBOURS_FOR_STEP
                } ?: SparseGridLadder.STEPS_METERS.last()
            if (byCell.size >= maxEntries) byCell.clear()
            byCell[key] = CachedSparseRadius(radius, now.plus(ttl))
            radius
        }

    /** The actor's effective cell (lon, lat), as the reach rule and the Grid centre it; null without one. */
    private fun java.sql.Connection.actorCell(actorUserId: UUID): Pair<Double, Double>? =
        prepareStatement(
            """
            SELECT ST_X(pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom))::geometry) AS longitude,
                   ST_Y(pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom))::geometry) AS latitude
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
            WHERE ul.user_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, actorUserId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getDouble("longitude") to rs.getDouble("latitude") else null
            }
        }

    /**
     * How many people the Grid could show inside [radiusMeters] of the cell, counting no further than
     * [NEIGHBOURS_FOR_STEP] (a city stops after a handful of index rows). Index pre-filter padded by the
     * cell slack, then the Grid's exact cell-to-cell test on each person's EFFECTIVE point.
     */
    private fun java.sql.Connection.discoverableWithin(
        cellLongitude: Double,
        cellLatitude: Double,
        radiusMeters: Int,
    ): Int =
        prepareStatement(
            """
            WITH center AS (
                SELECT ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography AS geom
            ),
            near_ids AS (
                SELECT near_home.user_id
                FROM center c
                JOIN user_locations near_home ON ST_DWithin(c.geom, near_home.geom, ?)
                UNION
                SELECT near_travel.user_id
                FROM center c
                JOIN travel_locations near_travel
                  ON near_travel.status = 'active'
                 AND near_travel.active_until IS NULL
                 AND ST_DWithin(c.geom, near_travel.geom, ?)
            )
            SELECT count(*)
            FROM (
                SELECT 1
                FROM center c
                JOIN near_ids n ON true
                JOIN user_locations ul ON ul.user_id = n.user_id
                JOIN users u ON u.id = ul.user_id
                JOIN profiles p ON p.user_id = u.id
                JOIN discovery_settings ds ON ds.user_id = u.id
                LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                LEFT JOIN travel_locations target_travel
                  ON target_travel.user_id = u.id
                 AND target_travel.status = 'active'
                 AND target_travel.active_until IS NULL
                WHERE u.status = 'active'
                  AND u.deleted_at IS NULL
                  AND p.visibility_status = 'visible'
                  AND ds.grid_visible = true
                  AND ds.incognito = false
                  AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
                  AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
                  AND pynapli_coarse_distance_m(c.geom, COALESCE(target_travel.geom, ul.geom)) <= ?
                LIMIT ?
            ) counted
            """.trimIndent(),
        ).use { statement ->
            val padded = radiusMeters + CoarseLocation.CELL_PAD_METERS
            statement.setDouble(1, cellLongitude)
            statement.setDouble(2, cellLatitude)
            statement.setDouble(3, padded)
            statement.setDouble(4, padded)
            statement.setDouble(5, radiusMeters.toDouble())
            statement.setInt(6, NEIGHBOURS_FOR_STEP)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private companion object {
        // Twelve OTHER people (the Grid never shows a member to themselves): the actor, when
        // discoverable, is one of the people counted, so a step holds enough at twelve plus one. Kept a
        // cell-only count (never "minus this actor") so the answer stays the same for everyone there.
        const val NEIGHBOURS_FOR_STEP: Int = SparseGridLadder.SPARSE_FIRST_PAGE + 1
    }
}

private data class CachedSparseRadius(
    val radiusMeters: Int,
    val expiresAt: Instant,
)
