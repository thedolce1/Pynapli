package com.pynapli.server.psync

import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.random.Random

/**
 * Periodic Psync maintenance (PSYNC_SPEC "Session idle > expiration", "Scale (P-6)"). Each tick closes out
 * every session past its deadline: a started one is resolved (shared likes made so far are delivered,
 * matches resolve), one that never started becomes `expired`. It also refunds Pineapple Likes that were never
 * delivered, including those of sessions cancelled elsewhere (an unlink, a ban, a gender change).
 *
 * P-6 M9: this is the only global sweep. A request closes out only the caller's own sessions
 * (PsyncLifecycleActions.expireStaleFor), so polls never sweep everyone's. Each session's side effects fire
 * once whichever of the two gets there first: only the transaction that flips or completes it announces it.
 *
 * One replica per tick ([JobLock]); the wait between ticks is [intervalMillis] plus a random jitter of up to
 * [maxJitterMillis] (default: as much again), so replicas don't tick in step. Mirrors
 * `TonightSessionExpiryWorker`.
 */
class PsyncSessionExpiryWorker(
    private val service: PsyncSessionService,
    private val intervalMillis: Long,
    private val jobLock: JobLock = UnlockedJobs,
    private val maxJitterMillis: Long = intervalMillis,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(PsyncSessionExpiryWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** One sweep, now (tests, and each tick). Null when another replica holds this tick. */
    suspend fun runOnce(): Int? = jobLock.runExclusive(JOB_NAME) { service.expireStale() }

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        val closed = runOnce()
                        if (closed != null && closed > 0) logger.info("Psync expiry closed out {} session(s)", closed)
                    }.onFailure { error ->
                        logger.warn("Psync expiry sweep failed", error)
                    }
                    delay(intervalMillis + nextJitter())
                }
            }
    }

    private fun nextJitter(): Long = if (maxJitterMillis <= 0) 0 else Random.nextLong(maxJitterMillis + 1)

    override fun close() {
        scope.cancel()
    }

    private companion object {
        const val JOB_NAME = "psync-session-expiry"
    }
}
