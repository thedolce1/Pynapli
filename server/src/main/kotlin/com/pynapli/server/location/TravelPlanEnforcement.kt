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
 * RT-2 (R2): Travel never outlives the plan. Every reader of an active Travel row already ignores one
 * whose owner can no longer hold Travel (`pynapli_travel_held`, V166), from the moment the plan ends;
 * this ends such rows for good (status 'cleared', active_until = now), so the owner's own app shows
 * Travel off too. It runs right after the events that can take a plan away (a store refund or
 * revocation, an unlink) for the people they touch, and on a sweep for plans that simply ran out.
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
                .prepareStatement(endUnheldSql("AND user_id = ANY(?::uuid[])"))
                .use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", userIds.distinct().toTypedArray()))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        }
    }

    /** Ends every active Travel row whose owner can no longer hold Travel; returns how many. */
    suspend fun endAllUnheld(): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(endUnheldSql(""))
                .use { statement -> statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
        }

    /**
     * Ends the matching unheld rows and returns how many. A running planned trip whose row this ends is
     * cancelled with it, so it no longer lists as running (its Travel is gone; planned trips that have
     * not started are left to the read gate and to the start check, which cancels them if still unheld).
     */
    private fun endUnheldSql(extraFilter: String): String =
        """
        WITH ended AS (
            UPDATE travel_locations
            SET status = '${TravelLocationStatus.CLEARED}',
                active_until = now()
            WHERE status = '${TravelLocationStatus.ACTIVE}'
              AND active_until IS NULL
              $extraFilter
              AND NOT pynapli_travel_held(user_id)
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
}

/** Ends Travel rows whose plan ran out by time (no event): about a minute after the read gate already ignores them. */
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
