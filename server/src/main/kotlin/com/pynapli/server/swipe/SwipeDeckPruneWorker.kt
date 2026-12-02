package com.pynapli.server.swipe

import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import com.pynapli.server.db.withConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/**
 * Deletes Swipe deck sessions (and, by cascade, their cards) nobody can use any more (audit #16).
 * A session is kept for [SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW] after it was dealt (a queued
 * swipe on one of its cards is still accepted until then) plus [retentionAfterWindow], so pruning
 * never invalidates a token the server would still accept, and the Viewed Me "recently dealt" check
 * (24 hours) still finds its cards. Batched, so one tick never holds a long lock; logs counts only.
 */
class SwipeDeckPruner(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
    private val retentionAfterWindow: Duration = Duration.ofDays(2),
    private val batchSize: Int = 1_000,
    private val maxBatchesPerRun: Int = 50,
) {
    /** The newest `generated_at` a prunable session can have at [now]. */
    fun cutoff(now: Instant): Instant = now.minus(SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW).minus(retentionAfterWindow)

    /** Deletes prunable sessions in batches; returns how many sessions went (their cards with them). */
    suspend fun prune(): Int {
        val cutoff = cutoff(clock.instant())
        var total = 0
        repeat(maxBatchesPerRun) {
            val deleted =
                dataSource.withConnection { connection ->
                    connection
                        .prepareStatement(
                            """
                            DELETE FROM swipe_deck_sessions
                            WHERE id IN (
                                SELECT id
                                FROM swipe_deck_sessions
                                WHERE generated_at < ?
                                ORDER BY generated_at
                                LIMIT ?
                            )
                            """.trimIndent(),
                        ).use { statement ->
                            statement.setTimestamp(1, Timestamp.from(cutoff))
                            statement.setInt(2, batchSize)
                            statement.executeUpdate()
                        }
                }
            total += deleted
            if (deleted < batchSize) return total
        }
        return total
    }
}

class SwipeDeckPruneWorker(
    private val pruner: SwipeDeckPruner,
    private val intervalMillis: Long,
    private val jobLock: JobLock = UnlockedJobs,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(SwipeDeckPruneWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: kotlinx.coroutines.Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        // One replica per tick; the others skip it (see JobLock).
                        jobLock.runExclusive("swipe-deck-prune") {
                            val deleted = pruner.prune()
                            if (deleted > 0) logger.info("Swipe deck prune deleted sessions={}", deleted)
                        }
                    }.onFailure { error ->
                        logger.warn("Swipe deck prune failed", error)
                    }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }
}
