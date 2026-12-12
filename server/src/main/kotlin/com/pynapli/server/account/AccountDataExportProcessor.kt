package com.pynapli.server.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Turns `requested` data-export rows into downloadable archives: claim → build archive → store →
 * mark `ready` (or `failed`). Claiming is atomic (`FOR UPDATE SKIP LOCKED`), so multiple instances
 * are safe. A claim older than [staleAfter] is presumed dead (worker crash or redeploy) and can be
 * re-claimed; after [maxAttempts] claims the request is failed instead of retried forever.
 */
class AccountDataExportProcessor(
    private val repository: AccountLifecycleRepository,
    private val archiver: AccountDataExportArchiver,
    private val storage: AccountExportStorage,
    private val clock: Clock = Clock.systemUTC(),
    private val staleAfter: Duration = Duration.ofMinutes(15),
    private val maxAttempts: Int = 3,
) {
    private val logger = LoggerFactory.getLogger(AccountDataExportProcessor::class.java)

    /** Processes one pending export. Returns false when none are pending. */
    suspend fun processNextPending(): Boolean {
        val claimed = repository.claimNextPendingExport(staleAfter, maxAttempts) ?: return false
        runCatching {
            val archive = archiver.buildArchive(claimed.userId)
            val stored = storage.store(claimed.userId, claimed.id, archive)
            val ready = repository.markExportReady(claimed.id, stored.downloadUrl, clock.instant(), stored.expiresAt)
            if (ready == null) {
                discardIfDead(claimed)
            } else {
                logger.info("Data export ready request={}", claimed.id)
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            // The exception goes to the log only: error_message is shown to the user, and exception
            // text can carry SQL, file paths, or storage URLs.
            logger.warn("Data export failed request={}", claimed.id, error)
            repository.markExportFailed(claimed.id, EXPORT_FAILED_MESSAGE)
        }
        return true
    }

    /**
     * SEC-3 finding 53: this run could not mark its request ready. The archive key is per request
     * (account-exports/{user}/{request}.json on GCS), so it is deleted only when no run can still serve
     * it: the account was deleted (status 'expired') or the request failed or is gone. When another run
     * re-claimed the request after this one went stale and is still building it or already marked it
     * ready, that run's archive lives at the same key, so it is left alone.
     */
    private suspend fun discardIfDead(claimed: AccountDataExportRecord) {
        val current = repository.exportRequestById(claimed.id)
        if (current != null && current.status in LIVE_STATUSES) {
            logger.info("Data export superseded by another run request={}", claimed.id)
            return
        }
        val expired = current?.status == "expired"
        // The deletion purge may already have recorded this request as clean before this archive was
        // written: put it back in the queue first, so a failed delete below is retried by the worker.
        if (expired) repository.requeueExportArchivePurge(claimed.id)
        val gone =
            try {
                storage.delete(claimed.userId, claimed.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                false
            }
        if (gone && expired) repository.markExportArchiveDeleted(claimed.id)
        if (gone) {
            logger.info("Data export discarded request={}", claimed.id)
        } else {
            logger.warn("Data export discard failed request={}; retried by the archive purge", claimed.id)
        }
    }

    /** Fails exports whose worker died on their last allowed attempt. */
    suspend fun failAbandoned() {
        val failed = repository.failAbandonedExports(staleAfter, maxAttempts, EXPORT_FAILED_MESSAGE)
        if (failed > 0) logger.warn("Failed {} abandoned data export(s) after {} attempts", failed, maxAttempts)
    }

    /** SEC-3 finding 53: deletes the archives of deleted accounts (retries the failed ones). */
    suspend fun purgeDeletedAccountArchives(): Int = AccountExportArchivePurger(repository, storage).purge()

    companion object {
        /** User-facing; shown as the export status message when an export fails. */
        const val EXPORT_FAILED_MESSAGE = "We couldn't prepare your data export. Please request a new one."

        private val LIVE_STATUSES = setOf("processing", "ready")
    }
}

class AccountDataExportWorker(
    private val processor: AccountDataExportProcessor,
    private val intervalMillis: Long,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: kotlinx.coroutines.Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    // Drain all currently-pending exports, then idle until the next tick.
                    runCatching {
                        processor.failAbandoned()
                        processor.purgeDeletedAccountArchives()
                        while (isActive && processor.processNextPending()) {
                            // keep draining
                        }
                    }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }
}

/**
 * SEC-3 finding 53: deletes the stored archive of every export of a deleted account (the deletion
 * transaction expired them and nulled their links), then records it, so a failed delete is retried on
 * the next export-worker tick. Logs counts only: the object key holds the user id.
 */
class AccountExportArchivePurger(
    private val repository: AccountLifecycleRepository,
    private val storage: AccountExportStorage,
    private val batchSize: Int = 50,
) {
    private val logger = LoggerFactory.getLogger(AccountExportArchivePurger::class.java)

    /** Returns how many archives were deleted. With [userId], only that account's (account deletion). */
    suspend fun purge(userId: UUID? = null): Int {
        var deleted = 0
        var failed = 0
        for (ref in repository.exportArchivesToPurge(batchSize, userId)) {
            val gone =
                try {
                    storage.delete(ref.userId, ref.requestId)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    false
                }
            if (gone) {
                if (repository.markExportArchiveDeleted(ref.requestId)) deleted++
            } else {
                failed++
            }
        }
        if (failed > 0) logger.warn("Export archive purge: {} delete(s) failed; retried next tick", failed)
        return deleted
    }
}
