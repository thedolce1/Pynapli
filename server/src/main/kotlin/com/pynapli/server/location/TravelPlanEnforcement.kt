package com.pynapli.server.location

import com.pynapli.server.db.withConnection
import com.pynapli.shared.network.dto.TravelLocationStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.sql.DataSource

/**
 * RT-2 (R2): Travel never outlives the plan. Every reader of an active Travel row, the owner's own
 * view included, already ignores one whose owner can no longer hold Travel (`pynapli_travel_held`:
 * V166, with V167's one-hour renewal buffer); this ends such rows for good (status 'cleared',
 * active_until = now). It runs right after the events that can take a plan away (a store refund or
 * revocation, an admin revoke, an unlink) for the people they touch, and on a sweep for plans that
 * simply ran out, which waits until the owner has held no plan for three days so a late-stored
 * renewal never costs a paying member their Travel or trip.
 *
 * Idempotent and conditional, so replicas may overlap. Nothing about who or where is logged.
 */
class TravelPlanEnforcement(
    private val dataSource: DataSource,
) {
    /** Ends the active Travel rows of [userIds] whose owner can no longer hold Travel. */
    suspend fun endUnheldFor(userIds: Collection<UUID>): Int {
        if (userIds.isEmpty()) return 0
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(endUnheldSql("AND user_id = ANY(?::uuid[])", EVENT_UNHELD))
                .use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", userIds.distinct().toTypedArray()))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        }
    }

    /**
     * Ends every active Travel row whose owner has held no plan that includes Travel at any time in the
     * last [SWEEP_BUFFER] (`pynapli_plan_tier_rank_at`, V167); returns how many. Time alone never ends
     * Travel quickly: a renewal Play has charged but we have not stored yet (or a member in account
     * hold) keeps the row, and readers already ignore it in the meantime (`pynapli_travel_held`).
     */
    suspend fun endAllUnheld(): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(endUnheldSql("", SWEEP_UNHELD))
                .use { statement -> statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
        }

    /**
     * Ends the matching unheld rows and returns how many. A running planned trip whose row this ends is
     * cancelled with it, so it no longer lists as running (its Travel is gone; planned trips that have
     * not started are left to the read gate and to the start check, which cancels them if still unheld).
     */
    private fun endUnheldSql(
        extraFilter: String,
        unheld: String,
    ): String =
        """
        WITH ended AS (
            UPDATE travel_locations
            SET status = '${TravelLocationStatus.CLEARED}',
                active_until = now()
            WHERE status = '${TravelLocationStatus.ACTIVE}'
              AND active_until IS NULL
              $extraFilter
              AND $unheld
            RETURNING id
        ),
        cancelled_trips AS (
            UPDATE travel_trips
            SET status = 'cancelled',
                updated_at = now()
            WHERE status = 'active'
              AND travel_location_id IN (SELECT id FROM ended)
            RETURNING id
        )
        SELECT count(*)::integer FROM ended
        """.trimIndent()

    private companion object {
        /** After an event (refund/revocation, admin revoke, unlink): the read gate, so it ends at once. */
        const val EVENT_UNHELD = "NOT pynapli_travel_held(user_id)"

        /** How long a member must have held no Travel plan before the sweep ends their row. */
        const val SWEEP_BUFFER = "interval '3 days'"

        /** The sweep: no Travel plan at any time within [SWEEP_BUFFER] (any non-revoked status). */
        const val SWEEP_UNHELD = "pynapli_plan_tier_rank_at(user_id, now() - $SWEEP_BUFFER) < 1"
    }
}

/** Ends Travel rows whose plan ran out by time (no event), once the owner has held no plan for the sweep buffer (3 days). */
class TravelPlanEnforcementWorker(
    private val enforcement: TravelPlanEnforcement,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(TravelPlanEnforcementWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        val ended = enforcement.endAllUnheld()
                        if (ended > 0) logger.info("Travel rows ended after the plan lapsed: {}", ended)
                    }.onFailure { error -> logger.warn("Travel plan sweep failed", error) }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }

    companion object {
        const val DEFAULT_INTERVAL_MILLIS: Long = 60_000L
    }
}
