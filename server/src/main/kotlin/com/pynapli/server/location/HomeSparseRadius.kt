package com.pynapli.server.location

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.db.withConnection
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.grid.SparseGridLadder
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * G3-G: a member's HOME sparse radius, the radius the Grid's sparse ladder would reach for them at home
 * with no filters. It is 100 km where at least [SparseGridLadder.SPARSE_FIRST_PAGE] people the member's
 * own Grid could show them live within 100 km of their home cell, else 250 km where they live within
 * 250 km, else 500 km (the cap). DestinationReachPolicy uses it so a rural Free or Social member may
 * contact anyone their own widened home Grid shows them.
 *
 * Privacy (review 2026-11-30, BLOCK fixed):
 * - **Per actor, exactly the Grid's visibility for that actor.** The count leaves out everyone the
 *   actor's Grid leaves out: blocks either way, the actor's hides, and people hiding from the actor
 *   (contact blocks), on top of the Grid's discoverability rule (live, visible, on the Grid, not
 *   incognito, visible while travelling when travelling, not quarantined). So the step flips only on
 *   people the actor can already see in their own Grid; someone who blocked or hid from the actor
 *   never moves it, and the step cannot be used to find them. Cached per (actor, cell) for 5 minutes.
 * - **Home only.** It is computed from the actor's own home cell (`user_locations.own_geom`), never a
 *   Travel pin or a browse centre: an actor with an active Travel row reaches 100 km, as before G3-G.
 * - **Aged accounts only.** Only accounts older than [MIN_ACCOUNT_AGE] count, so fresh sock accounts
 *   can't be placed to tune anyone's step. (A "held this home cell for 7 days" rule was asked for as
 *   well; there is no record of when a member arrived in their current cell, so it is not applied.)
 * - It is always a radius step, and each person's membership is the Grid's cell-to-cell test on their
 *   EFFECTIVE public point (Travel point while travelling, else the public home cell).
 */
fun interface HomeSparseRadius {
    /** 100_000, 250_000 or 500_000; 100_000 for an actor with no location or one in Travel mode. */
    suspend fun reachMetersFor(actorUserId: UUID): Int
}

class JdbcHomeSparseRadius(
    private val dataSource: DataSource,
    // The Grid's per-viewer exclusions (GridService): blocks either way, the viewer's hides, and people
    // hiding from the viewer. Null in tests that need none.
    private val blockRepository: BlockRepository? = null,
    private val hiddenProfileRepository: HiddenProfileRepository? = null,
    private val contactBlockVisibility: ContactBlockVisibility? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofMinutes(5),
    private val maxEntries: Int = 50_000,
) : HomeSparseRadius {
    private val byActorCell = ConcurrentHashMap<Pair<UUID, Pair<Int, Int>>, CachedSparseRadius>()

    override suspend fun reachMetersFor(actorUserId: UUID): Int {
        val floor = SparseGridLadder.STEPS_METERS.first()
        val cell = dataSource.withConnection { it.actorHomeCell(actorUserId) } ?: return floor
        val key = actorUserId to CoarseLocation.cellKey(snappedLongitude = cell.first, snappedLatitude = cell.second)
        val now = clock.instant()
        byActorCell[key]?.takeIf { it.expiresAt.isAfter(now) }?.let { return it.radiusMeters }
        val excluded =
            blockRepository?.listBlockedRelatedUserIds(actorUserId).orEmpty() +
                hiddenProfileRepository?.listHiddenProfileIds(actorUserId).orEmpty() +
                contactBlockVisibility?.hiddenFrom(actorUserId).orEmpty() +
                actorUserId
        val radius =
            dataSource.withConnection { connection ->
                SparseGridLadder.STEPS_METERS.dropLast(1).firstOrNull { step ->
                    connection.visibleWithin(cell.first, cell.second, step, excluded) >= SparseGridLadder.SPARSE_FIRST_PAGE
                } ?: SparseGridLadder.STEPS_METERS.last()
            }
        if (byActorCell.size >= maxEntries) byActorCell.clear()
        byActorCell[key] = CachedSparseRadius(radius, now.plus(ttl))
        return radius
    }

    /** The actor's own home cell (lon, lat); null without a location or while in Travel mode. */
    private fun Connection.actorHomeCell(actorUserId: UUID): Pair<Double, Double>? =
        prepareStatement(
            """
            SELECT ST_X(pynapli_location_cell(ul.own_geom)::geometry) AS longitude,
                   ST_Y(pynapli_location_cell(ul.own_geom)::geometry) AS latitude
            FROM user_locations ul
            WHERE ul.user_id = ?
              AND NOT EXISTS (
                  SELECT 1
                  FROM travel_locations tl
                  WHERE tl.user_id = ul.user_id
                    AND tl.status = 'active'
                    AND tl.active_until IS NULL
                    AND pynapli_travel_held(tl.user_id)
              )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, actorUserId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getDouble("longitude") to rs.getDouble("latitude") else null
            }
        }

    /**
     * How many people the actor's own unfiltered Grid could show inside [radiusMeters] of the cell,
     * counting no further than [SparseGridLadder.SPARSE_FIRST_PAGE]. Two branches (people at home,
     * people travelling, each matched at their effective point), each a GiST nearest-first scan that
     * stops at the first twelve qualifying people: a rural cell next to a metro reads a handful of
     * index rows, never everyone within 250 km.
     */
    private fun Connection.visibleWithin(
        cellLongitude: Double,
        cellLatitude: Double,
        radiusMeters: Int,
        excluded: Set<UUID>,
    ): Int {
        val center = "ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography"
        val padded = radiusMeters + CoarseLocation.PREFILTER_PAD_METERS
        val limit = SparseGridLadder.SPARSE_FIRST_PAGE
        val excludedArray = createArrayOf("uuid", excluded.toTypedArray())

        fun countBranch(sql: String): Int =
            prepareStatement(sql).use { statement ->
                var index = 1
                // ST_DWithin pre-filter.
                statement.setDouble(index++, cellLongitude)
                statement.setDouble(index++, cellLatitude)
                statement.setDouble(index++, padded)
                // The Grid's per-viewer exclusions (and the actor).
                statement.setArray(index++, excludedArray)
                // Exact cell-to-cell membership.
                statement.setDouble(index++, cellLongitude)
                statement.setDouble(index++, cellLatitude)
                statement.setDouble(index++, radiusMeters.toDouble())
                // Nearest first, so the scan stops early.
                statement.setDouble(index++, cellLongitude)
                statement.setDouble(index++, cellLatitude)
                statement.setInt(index, limit)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }

        val discoverable =
            """
            u.status = 'active'
              AND u.deleted_at IS NULL
              AND u.created_at <= now() - interval '$MIN_ACCOUNT_AGE_DAYS days'
              AND p.visibility_status = 'visible'
              AND ds.grid_visible = true
              AND ds.incognito = false
              AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
            """.trimIndent()
        // People at home: matched at their public home cell, as on the Grid.
        val atHome =
            countBranch(
                """
                SELECT count(*)
                FROM (
                    SELECT 1
                    FROM user_locations ul
                    JOIN users u ON u.id = ul.user_id
                    JOIN profiles p ON p.user_id = u.id
                    JOIN discovery_settings ds ON ds.user_id = u.id
                    LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                    WHERE ST_DWithin(ul.geom, $center, ?)
                      AND NOT EXISTS (
                          SELECT 1
                          FROM travel_locations away
                          WHERE away.user_id = u.id
                            AND away.status = 'active'
                            AND away.active_until IS NULL
                            AND pynapli_travel_held(away.user_id)
                      )
                      AND NOT (u.id = ANY(?::uuid[]))
                      AND $discoverable
                      AND pynapli_membership_distance_m(ds.show_distance, $center, ul.geom) <= ?
                    ORDER BY ul.geom <-> $center
                    LIMIT ?
                ) counted
                """.trimIndent(),
            )
        if (atHome >= limit) return atHome
        // People travelling: matched only where they travel, and only when visible while travelling.
        val travelling =
            countBranch(
                """
                SELECT count(*)
                FROM (
                    SELECT 1
                    FROM travel_locations tl
                    JOIN user_locations ul ON ul.user_id = tl.user_id
                    JOIN users u ON u.id = tl.user_id
                    JOIN profiles p ON p.user_id = u.id
                    JOIN discovery_settings ds ON ds.user_id = u.id
                    LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                    WHERE tl.status = 'active'
                      AND tl.active_until IS NULL
                      AND pynapli_travel_held(tl.user_id)
                      AND ST_DWithin(tl.geom, $center, ?)
                      AND ds.visible_while_traveling = true
                      AND NOT (u.id = ANY(?::uuid[]))
                      AND $discoverable
                      AND pynapli_membership_distance_m(ds.show_distance, $center, tl.geom) <= ?
                    ORDER BY tl.geom <-> $center
                    LIMIT ?
                ) counted
                """.trimIndent(),
            )
        return atHome + travelling
    }

    companion object {
        /** Accounts younger than this never count toward anyone's step (sock accounts can't tune it). */
        val MIN_ACCOUNT_AGE: Duration = Duration.ofDays(MIN_ACCOUNT_AGE_DAYS.toLong())

        private const val MIN_ACCOUNT_AGE_DAYS: Int = 7
    }
}

private data class CachedSparseRadius(
    val radiusMeters: Int,
    val expiresAt: Instant,
)
