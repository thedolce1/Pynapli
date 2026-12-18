package com.pynapli.server.media

import com.pynapli.server.db.withConnection
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Purges stale media rows AND their storage objects (SEC-3 finding 50). Before this the row was
 * dropped and the original stayed in the bucket forever with nothing pointing at it.
 *
 * Delete-then-mark, one bounded batch per call:
 * 1. Select the rows due (abandoned upload slots, removed/rejected assets, soft-deleted assets past
 *    their retention, which includes every asset of a deleted account), least-recently-attempted first.
 * 2. Delete each row's objects (the served key and any staged upload) through [objectDeleter].
 *    Thumbnail/card objects are retired by the thumbnail reconciler first (the variant markers below).
 *    Slice 3: a private album or chat photo also loses both private renditions here, always attempted
 *    (whether or not they were marked ready: a verify-time write can fail after one object landed).
 * 3. Only when every object is gone: delete the row, or, while a message still references it
 *    (messages.media_asset_id has no ON DELETE action, V76), keep the row and stamp
 *    `storage_purged_at` so it is never attempted again. A failed delete stamps
 *    `storage_purge_attempted_at` and is retried on the next sweep.
 *
 * It also retries the delete of staged uploads whose clean copy exists ([MediaContentVerifier] does
 * it inline; this catches the ones that failed). Logs counts only, never a key or URL.
 *
 * [objectDeleter] is null only for a storage provider without an app-side deleter (none in
 * staging/prod, which require GCS); rows are then removed as before and the objects are left to
 * bucket lifecycle rules.
 */
class JdbcMediaCleanupRepository(
    private val dataSource: DataSource,
    private val objectDeleter: MediaObjectDeleter?,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
) : MediaCleanupRepository {
    private val logger = LoggerFactory.getLogger(JdbcMediaCleanupRepository::class.java)

    override suspend fun purgeStaleAssets(
        abandonedBefore: Instant,
        rejectedBefore: Instant,
        softDeletedBefore: Instant,
    ): MediaCleanupSummary {
        val candidates =
            dataSource.withConnection { connection ->
                connection.selectCandidates(abandonedBefore, rejectedBefore, softDeletedBefore)
            }
        var abandoned = 0
        var rejected = 0
        var softDeleted = 0
        var storageFailures = 0
        for (row in candidates) {
            val objectsGone = row.storagePurged || deleteObjects(row)
            if (!objectsGone) {
                storageFailures++
                dataSource.withConnection { it.execute(MARK_ATTEMPTED, row.id) }
                continue
            }
            val removed = dataSource.withConnection { it.execute(DELETE_UNREFERENCED_ROW, row.id) } == 1
            if (!removed) {
                // Still referenced by a message: the bytes are gone, the row stays for the message.
                dataSource.withConnection { it.execute(MARK_PURGED, row.id) }
                continue
            }
            // media_album_items cascade on asset delete (FK ON DELETE CASCADE).
            when (row.category) {
                CATEGORY_ABANDONED -> abandoned++
                CATEGORY_REJECTED -> rejected++
                else -> softDeleted++
            }
        }
        val leftovers = retryStagedLeftovers()
        if (storageFailures > 0) logger.warn("Media purge: {} row(s) kept, their storage delete failed; retried next sweep", storageFailures)
        return MediaCleanupSummary(
            abandonedUploads = abandoned,
            rejectedAssets = rejected,
            softDeletedAssets = softDeleted,
            stagedUploadsDeleted = leftovers,
        )
    }

    private suspend fun deleteObjects(row: PurgeCandidate): Boolean {
        val deleter = objectDeleter ?: return true
        if (!deleter.supports(row.storageProvider)) return true
        // A staged row always loses its staging key too, even after upload_object_key was cleared:
        // the signed PUT for uploads/{id} stays valid for its TTL, so a re-PUT can recreate the raw
        // original (EXIF/GPS) with nothing pointing at it. The uploads/ lifecycle rule is the backstop.
        val stagedKey = if (row.contentCheckRequired) mediaUploadObjectKey(row.id) else null
        val renditionKeys =
            if (row.intendedAlbumKind in MediaPrivateRenditions.ALBUM_KINDS) {
                listOf(mediaPrivateThumbnailObjectKey(row.id), mediaPrivateViewObjectKey(row.id))
            } else {
                emptyList()
            }
        val keys = (listOfNotNull(row.storageObjectKey, row.uploadObjectKey, stagedKey) + renditionKeys).distinct()
        // Every key attempted every time (a missing object deletes as "gone").
        var allGone = true
        for (key in keys) {
            val gone =
                try {
                    deleter.delete(row.storageProvider, row.storageBucket, key, row.id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    false
                }
            if (!gone) allGone = false
        }
        return allGone
    }

    private suspend fun retryStagedLeftovers(): Int {
        val deleter = objectDeleter ?: return 0
        val rows = dataSource.withConnection { it.selectStagedLeftovers() }
        var deleted = 0
        for (row in rows) {
            if (!deleter.supports(row.storageProvider)) continue
            val key = row.uploadObjectKey ?: continue
            val gone =
                try {
                    deleter.delete(row.storageProvider, row.storageBucket, key, row.id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    false
                }
            if (gone && dataSource.withConnection { it.execute(CLEAR_STAGED_KEY, row.id) } == 1) deleted++
        }
        return deleted
    }

    private fun Connection.selectCandidates(
        abandonedBefore: Instant,
        rejectedBefore: Instant,
        softDeletedBefore: Instant,
    ): List<PurgeCandidate> =
        prepareStatement(SELECT_CANDIDATES).use { statement ->
            statement.setTimestamp(1, Timestamp.from(abandonedBefore))
            statement.setTimestamp(2, Timestamp.from(rejectedBefore))
            statement.setTimestamp(3, Timestamp.from(abandonedBefore))
            statement.setTimestamp(4, Timestamp.from(rejectedBefore))
            statement.setTimestamp(5, Timestamp.from(softDeletedBefore))
            statement.setInt(6, batchSize)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            PurgeCandidate(
                                id = rs.getObject("id", UUID::class.java),
                                category = rs.getString("category"),
                                storageProvider = rs.getString("storage_provider"),
                                storageBucket = rs.getString("storage_bucket"),
                                storageObjectKey = rs.getString("storage_object_key"),
                                uploadObjectKey = rs.getString("upload_object_key"),
                                storagePurged = rs.getTimestamp("storage_purged_at") != null,
                                contentCheckRequired = rs.getBoolean("content_check_required"),
                                intendedAlbumKind = rs.getString("intended_album_kind"),
                            ),
                        )
                    }
                }
            }
        }

    private fun Connection.selectStagedLeftovers(): List<PurgeCandidate> =
        prepareStatement(SELECT_STAGED_LEFTOVERS).use { statement ->
            statement.setInt(1, batchSize)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            PurgeCandidate(
                                id = rs.getObject("id", UUID::class.java),
                                category = "staged",
                                storageProvider = rs.getString("storage_provider"),
                                storageBucket = rs.getString("storage_bucket"),
                                storageObjectKey = rs.getString("storage_object_key"),
                                uploadObjectKey = rs.getString("upload_object_key"),
                                storagePurged = false,
                                contentCheckRequired = false,
                            ),
                        )
                    }
                }
            }
        }

    private fun Connection.execute(
        sql: String,
        id: UUID,
    ): Int =
        prepareStatement(sql).use { statement ->
            statement.setObject(1, id)
            statement.executeUpdate()
        }

    private data class PurgeCandidate(
        val id: UUID,
        val category: String,
        val storageProvider: String,
        val storageBucket: String,
        val storageObjectKey: String,
        val uploadObjectKey: String?,
        val storagePurged: Boolean,
        val contentCheckRequired: Boolean,
        val intendedAlbumKind: String? = null,
    )

    companion object {
        const val DEFAULT_BATCH_SIZE = 200
        private const val CATEGORY_ABANDONED = "abandoned"
        private const val CATEGORY_REJECTED = "rejected"

        // Abandoned: an upload slot never completed. Rejected: removed by moderation or the content
        // check. Soft-deleted: past retention (owner delete, moderator removal, account deletion).
        // G2-2 / S2-5b: a row keeps its rendition markers until the thumbnail reconciler deleted both
        // objects, so a purge never orphans one (card_variant also holds through a rolling deploy).
        // A row whose objects are already gone but that a message still references is skipped.
        // Evidence hold: an asset shown by a message under an open review or report, or itself under an open
        // report (target_type 'media'), keeps its bytes (the same hold as DataRetentionService.PURGE_EXPIRED_MESSAGES);
        // it is purged once the hold ends. MC-1 (M2): every evidence hold is checked here, at purge time, so it
        // never depends on whether the report came before or after the delete.
        private val SELECT_CANDIDATES =
            """
            SELECT a.id,
                   CASE
                       WHEN a.processing_status = 'pending_upload' AND a.deleted_at IS NULL AND a.created_at < ? THEN 'abandoned'
                       WHEN a.moderation_status = 'removed' AND a.updated_at < ? THEN 'rejected'
                       ELSE 'soft_deleted'
                   END AS category,
                   a.storage_provider,
                   a.storage_bucket,
                   a.storage_object_key,
                   a.upload_object_key,
                   a.storage_purged_at,
                   a.content_check_required,
                   a.intended_album_kind
            FROM media_assets a
            WHERE (
                    (a.processing_status = 'pending_upload' AND a.deleted_at IS NULL AND a.created_at < ?)
                 OR (a.moderation_status = 'removed' AND a.updated_at < ?
                     AND a.thumbnail_variant IS NULL AND a.card_variant IS NULL)
                 OR (a.deleted_at IS NOT NULL AND a.deleted_at < ?
                     AND a.thumbnail_variant IS NULL AND a.card_variant IS NULL)
                  )
              AND NOT (
                    a.storage_purged_at IS NOT NULL
                    AND EXISTS (SELECT 1 FROM messages m WHERE m.media_asset_id = a.id)
                  )
              AND NOT EXISTS (
                    SELECT 1 FROM messages m
                    WHERE m.media_asset_id = a.id
                      AND (
                            EXISTS (
                                SELECT 1 FROM message_review_queue q
                                WHERE q.message_id = m.id AND q.status = 'open'
                            )
                         OR EXISTS (
                                SELECT 1 FROM safety_reports r
                                WHERE r.target_type = 'message'
                                  AND r.target_id = m.id::text
                                  AND r.status IN ('open', 'under_review')
                            )
                          )
                  )
              AND NOT EXISTS (
                    SELECT 1 FROM safety_reports r
                    WHERE r.target_type = 'media'
                      AND lower(r.target_id) = a.id::text
                      -- Only a report naming the photo's owner holds it: an arbitrary report can't pin a stranger's bytes.
                      AND r.reported_user_id = a.owner_user_id
                      AND r.status IN ('open', 'under_review')
                  )
            ORDER BY a.storage_purge_attempted_at NULLS FIRST, a.id
            LIMIT ?
            """.trimIndent()

        private val DELETE_UNREFERENCED_ROW =
            """
            DELETE FROM media_assets a
            WHERE a.id = ?
              AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.media_asset_id = a.id)
            """.trimIndent()

        private const val MARK_PURGED =
            "UPDATE media_assets SET storage_purged_at = now(), upload_object_key = NULL WHERE id = ?"

        private const val MARK_ATTEMPTED =
            "UPDATE media_assets SET storage_purge_attempted_at = now() WHERE id = ?"

        private val SELECT_STAGED_LEFTOVERS =
            """
            SELECT id, storage_provider, storage_bucket, storage_object_key, upload_object_key
            FROM media_assets
            WHERE upload_object_key IS NOT NULL
              AND content_verified_at IS NOT NULL
              AND content_verified_at < now() - interval '5 minutes'
            ORDER BY id
            LIMIT ?
            """.trimIndent()

        private const val CLEAR_STAGED_KEY =
            "UPDATE media_assets SET upload_object_key = NULL WHERE id = ? AND upload_object_key IS NOT NULL"
    }
}
