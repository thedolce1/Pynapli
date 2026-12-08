package com.pynapli.server.presence

import com.pynapli.server.db.withConnection
import java.util.UUID
import javax.sql.DataSource

/**
 * The discovery surface a presence subscription watches (S2-7). Each surface has its own eligibility:
 * a member shows a live dot on a surface only where that surface could show them at all. The Grid
 * reads `grid_visible`, Swipe reads `swipe_visible`; every other rule is shared ([broadcastablePredicate]).
 */
enum class PresenceSurface(
    val wire: String,
) {
    GRID("grid"),
    SWIPE("swipe"),
    ;

    companion object {
        /** A subscribe frame's `surface`: missing means the Grid (clients before S2-7); unknown is null. */
        fun fromWire(value: String?): PresenceSurface? = if (value == null) GRID else entries.firstOrNull { it.wire == value }
    }
}

/**
 * Whether a member's presence may go out for one surface (or, for the emission gate, any surface). The
 * stream accepts any subscribed id, so this is the gate: a member is broadcastable only where the
 * surface itself could show them (the same eligibility as that surface's rank: active, not deleted,
 * profile visible, visible on that surface, not incognito, not hidden while travelling, not
 * quarantined). Per-viewer rules (blocks, contact blocks) are applied on top by the stream route and the
 * snapshot.
 */
fun interface PresenceVisibility {
    suspend fun broadcastable(userId: UUID): Boolean

    /**
     * The members of [userIds] that are [broadcastable], for the subscribe snapshot
     * ([PresenceSnapshotService]). The default asks one at a time; the JDBC gate answers in one query.
     */
    suspend fun broadcastableAmong(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { broadcastable(it) }
}

/**
 * [PresenceVisibility] for the members visible on at least one of [surfaces]: `{GRID}` is the Grid's
 * gate (the default, unchanged since G3-A), `{SWIPE}` the Swipe deck's (S2-7), and `{GRID, SWIPE}`
 * anyone some surface could show. These answer the snapshots and the deal-time dots; the live
 * transitions are gated once at emission by [PresenceSurfaceEligibility] and carry their surfaces.
 */
class JdbcPresenceVisibility(
    private val dataSource: DataSource,
    surfaces: Set<PresenceSurface> = setOf(PresenceSurface.GRID),
) : PresenceVisibility {
    init {
        require(surfaces.isNotEmpty()) { "A presence gate needs at least one surface." }
    }

    // One eligibility rule for the single and the batched read, so the two can never drift.
    private val predicate = broadcastablePredicate(surfaces)

    private val broadcastableQuery =
        """
        SELECT EXISTS (
            SELECT 1
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            JOIN discovery_settings ds ON ds.user_id = u.id
            LEFT JOIN account_risk_states ars ON ars.user_id = u.id
            WHERE u.id = ?
              AND $predicate
        )
        """.trimIndent()

    private val broadcastableAmongQuery =
        """
        SELECT u.id
        FROM users u
        JOIN profiles p ON p.user_id = u.id
        JOIN discovery_settings ds ON ds.user_id = u.id
        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
        WHERE u.id = ANY(?::uuid[])
          AND $predicate
        """.trimIndent()

    override suspend fun broadcastable(userId: UUID): Boolean =
        dataSource.withConnection { connection ->
            connection.prepareStatement(broadcastableQuery).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }

    override suspend fun broadcastableAmong(userIds: Collection<UUID>): Set<UUID> {
        if (userIds.isEmpty()) return emptySet()
        return dataSource.withConnection { connection ->
            connection.prepareStatement(broadcastableAmongQuery).use { statement ->
                statement.setArray(1, connection.createArrayOf("uuid", userIds.distinct().toTypedArray()))
                statement.executeQuery().use { rs ->
                    val ids = mutableSetOf<UUID>()
                    while (rs.next()) ids += rs.getObject(1, UUID::class.java)
                    ids
                }
            }
        }
    }
}

/**
 * The surfaces a member's presence may go out on right now: the emission gate (S2-7 review). Read once
 * per transition by [PresenceService] and [PresenceOfflineScanner] and carried with it
 * ([PresenceTransition]), so each socket filters on a flag instead of querying per delta. Empty means
 * no surface, and nothing is emitted.
 */
fun interface PresenceSurfaceEligibility {
    suspend fun surfacesOf(userId: UUID): Set<PresenceSurface>
}

/** [PresenceSurfaceEligibility] in one query: the shared rules, then which surface flags are on. */
class JdbcPresenceSurfaceEligibility(
    private val dataSource: DataSource,
) : PresenceSurfaceEligibility {
    private val surfacesQuery =
        """
        SELECT ds.grid_visible, ds.swipe_visible
        FROM users u
        JOIN profiles p ON p.user_id = u.id
        JOIN discovery_settings ds ON ds.user_id = u.id
        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
        WHERE u.id = ?
          AND ${broadcastablePredicate(setOf(PresenceSurface.GRID, PresenceSurface.SWIPE))}
        """.trimIndent()

    override suspend fun surfacesOf(userId: UUID): Set<PresenceSurface> =
        dataSource.withConnection { connection ->
            connection.prepareStatement(surfacesQuery).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    val surfaces = mutableSetOf<PresenceSurface>()
                    if (rs.next()) {
                        if (rs.getBoolean(1)) surfaces += PresenceSurface.GRID
                        if (rs.getBoolean(2)) surfaces += PresenceSurface.SWIPE
                    }
                    surfaces
                }
            }
        }
}

/** The surface clause: visible on at least one of [surfaces] (`grid_visible` / `swipe_visible`). */
internal fun presenceSurfaceVisibleSql(surfaces: Set<PresenceSurface>): String =
    surfaces.sortedBy { it.ordinal }.joinToString(separator = " OR ", prefix = "(", postfix = ")") { surface ->
        when (surface) {
            PresenceSurface.GRID -> "ds.grid_visible = true"
            PresenceSurface.SWIPE -> "ds.swipe_visible = true"
        }
    }

/**
 * Who may show presence on [surfaces], over `u` users, `p` profiles, `ds` discovery_settings and `ars`
 * account_risk_states. The same rules as the Grid rank and the Swipe deck's viewer-free eligibility
 * (deckCandidateEligibilitySql) for everything but the surface flag.
 */
internal fun broadcastablePredicate(surfaces: Set<PresenceSurface>): String =
    """
    u.status = 'active'
    AND u.deleted_at IS NULL
    AND p.visibility_status = 'visible'
    AND ${presenceSurfaceVisibleSql(surfaces)}
    AND ds.incognito = false
    AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
    AND (
        ds.visible_while_traveling = true
        OR NOT EXISTS (
            SELECT 1
            FROM travel_locations tl
            WHERE tl.user_id = u.id
              AND tl.status = 'active'
              AND tl.active_until IS NULL
              AND pynapli_travel_held(tl.user_id)
        )
    )
    """.trimIndent()
