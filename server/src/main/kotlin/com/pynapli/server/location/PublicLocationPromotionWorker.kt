package com.pynapli.server.location

import com.pynapli.server.db.withConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import javax.sql.DataSource

/**
 * Others see a new cell only after ~5 minutes in it (V134, GRID_IMPLEMENTATION_SPEC "Location
 * privacy"). The trigger promotes a pending cell on the member's next location write; this sweep
 * promotes it for a member who stopped sending (the app closed in the new cell). Idempotent, so
 * every replica may run it; the partial index on `public_pending_since` keeps it to pending rows.
 * Nothing is logged about who moved or where.
 */
class PublicLocationPromotionWorker(
    private val dataSource: DataSource,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(PublicLocationPromotionWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: kotlinx.coroutines.Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching { promoteDue() }.onFailure { error ->
                        logger.warn("Public location promotion sweep failed", error)
                    }
                    delay(intervalMillis)
                }
            }
    }

    /** Makes every own cell pending for 5 minutes or more public; returns how many rows moved. */
    suspend fun promoteDue(): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE user_locations
                    SET geom = own_geom,
                        public_pending_since = NULL
                    WHERE public_pending_since IS NOT NULL
                      AND public_pending_since <= now() - interval '5 minutes'
                    """.trimIndent(),
                ).use { statement -> statement.executeUpdate() }
        }

    override fun close() {
        scope.cancel()
    }

    companion object {
        /** A pending cell becomes public within about a minute of its 5 minutes ending. */
        const val DEFAULT_INTERVAL_MILLIS: Long = 60_000L
    }
}
