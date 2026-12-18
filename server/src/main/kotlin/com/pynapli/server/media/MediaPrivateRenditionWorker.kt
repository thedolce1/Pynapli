package com.pynapli.server.media

import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import com.pynapli.server.db.withConnection
import com.pynapli.shared.network.dto.MEDIA_IMAGE_MAX_BYTES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.sql.DataSource

/**
 * Slice 3 backfill: makes the private renditions ([MediaPrivateRenditions]) for private album and chat
 * photos that don't have them yet: verified before slice 3, or whose verify-time render/write failed.
 * Resumable from the row alone: a done row has `private_renditions_ready_at`. A failed row is skipped
 * for [RETRY_AFTER_MINUTES] (`private_renditions_attempted_at`), so failing rows can't starve a batch.
 * Only a terminal failure (unrenderable, stored copy missing or too large) retires the row, straight to
 * [MAX_ATTEMPTS]; a transient storage error never counts, so an outage can't leave viewers on the
 * original for good. Reads the stored clean copy with the bounded read.
 *
 * The objects need no marker for deletion: the purge deletes both keys for every private/chat asset.
 * Logs carry the asset id and an outcome word only, never a URL, object key or byte.
 */
class MediaPrivateRenditionBackfill(
    private val repository: JdbcMediaPrivateRenditionRepository,
    private val store: MediaObjectStore,
    private val renderer: ThumbnailRenderer = ThumbnailRenderer(),
) {
    private val logger = LoggerFactory.getLogger(MediaPrivateRenditionBackfill::class.java)

    /** Up to [limit] rows, one after another. */
    suspend fun runBatch(limit: Int): PrivateRenditionSummary {
        var ready = 0
        var failed = 0
        for (row in repository.listMissing(limit)) {
            if (render(row)) ready++ else failed++
        }
        return PrivateRenditionSummary(ready = ready, failed = failed)
    }

    private suspend fun render(row: PrivateRenditionSource): Boolean {
        if (!store.supports(row.storageProvider)) {
            // Nothing to read with: terminal, viewers keep getting the clean original.
            repository.markFailed(row.mediaAssetId, terminal = true)
            return false
        }
        try {
            val clean = store.read(row.storageBucket, row.storageObjectKey, row.mediaAssetId, MEDIA_IMAGE_MAX_BYTES)
            val renditions = withContext(Dispatchers.Default) { renderer.renderPrivate(clean) }
            store.writeDerived(row.storageBucket, mediaPrivateThumbnailObjectKey(row.mediaAssetId), row.mediaAssetId, renditions.thumbnail.bytes)
            store.writeDerived(row.storageBucket, mediaPrivateViewObjectKey(row.mediaAssetId), row.mediaAssetId, renditions.view.bytes)
            return repository.markReady(row.mediaAssetId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val terminal = error is ThumbnailRenderException || error is MediaObjectTooLargeException || error is MediaObjectMissingException
            logger.info("Media private renditions backfill failed for asset {} ({})", row.mediaAssetId, if (terminal) "terminal" else "retry")
            repository.markFailed(row.mediaAssetId, terminal)
            return false
        }
    }

    companion object {
        /** Matches the V198 backfill index predicate (`private_renditions_attempts < 3`). */
        const val MAX_ATTEMPTS: Int = 3

        /** A failed row waits this long before the backfill tries it again. */
        const val RETRY_AFTER_MINUTES: Int = 15
    }
}

data class PrivateRenditionSummary(
    val ready: Int,
    val failed: Int,
)

/** What the backfill reads: from the row, never from a client. */
data class PrivateRenditionSource(
    val mediaAssetId: UUID,
    val storageProvider: String,
    val storageBucket: String,
    val storageObjectKey: String,
)

class JdbcMediaPrivateRenditionRepository(
    private val dataSource: DataSource,
) {
    /**
     * Verified, live, approved private/chat images without both renditions, under the attempt cap and not
     * failed in the last [MediaPrivateRenditionBackfill.RETRY_AFTER_MINUTES]. Same static predicate as the
     * V198 partial index.
     */
    suspend fun listMissing(limit: Int): List<PrivateRenditionSource> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id, storage_provider, storage_bucket, storage_object_key
                    FROM media_assets
                    WHERE private_renditions_ready_at IS NULL
                      AND private_renditions_attempts < ${MediaPrivateRenditionBackfill.MAX_ATTEMPTS}
                      AND content_verified_at IS NOT NULL
                      AND deleted_at IS NULL
                      AND storage_purged_at IS NULL
                      AND media_type = 'image'
                      AND intended_album_kind IN ('private', 'message')
                      AND processing_status = 'ready'
                      AND moderation_status = 'approved'
                      AND (private_renditions_attempted_at IS NULL
                           OR private_renditions_attempted_at < now() - interval '${MediaPrivateRenditionBackfill.RETRY_AFTER_MINUTES} minutes')
                    ORDER BY id
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setInt(1, limit)
                    statement.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    PrivateRenditionSource(
                                        mediaAssetId = rs.getObject("id", UUID::class.java),
                                        storageProvider = rs.getString("storage_provider"),
                                        storageBucket = rs.getString("storage_bucket"),
                                        storageObjectKey = rs.getString("storage_object_key"),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    suspend fun markReady(mediaAssetId: UUID): Boolean = dataSource.markMediaPrivateRenditionsReady(mediaAssetId)

    /** Stamps the failure (retry spacing); a [terminal] one also goes straight to the cap. */
    suspend fun markFailed(
        mediaAssetId: UUID,
        terminal: Boolean,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets
                    SET private_renditions_attempted_at = now(),
                        private_renditions_attempts =
                            CASE WHEN ? THEN ${MediaPrivateRenditionBackfill.MAX_ATTEMPTS} ELSE private_renditions_attempts END
                    WHERE id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setBoolean(1, terminal)
                    statement.setObject(2, mediaAssetId)
                    statement.executeUpdate()
                }
        }
    }
}

/**
 * Every [intervalMillis], one replica (JobLock "media-private-renditions") runs one batch of [perTick].
 * Idempotent: once the backlog is drained a tick finds nothing (and the V198 partial index keeps that cheap).
 */
class MediaPrivateRenditionWorker(
    private val backfill: MediaPrivateRenditionBackfill,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
    private val perTick: Int = DEFAULT_PER_TICK,
    private val jobLock: JobLock = UnlockedJobs,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(MediaPrivateRenditionWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: kotlinx.coroutines.Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        jobLock.runExclusive("media-private-renditions") {
                            val summary = backfill.runBatch(perTick)
                            if (summary.ready + summary.failed > 0) {
                                logger.info("Media private renditions ready={} failed={}", summary.ready, summary.failed)
                            }
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        logger.warn("Media private renditions tick failed ({})", error.javaClass.simpleName)
                    }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }

    companion object {
        // Same pace as the public thumbnail backfill's defaults: 20 per 30 s drains 10k photos in about four hours.
        const val DEFAULT_INTERVAL_MILLIS: Long = 30_000L
        const val DEFAULT_PER_TICK: Int = 20
    }
}
