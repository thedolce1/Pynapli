package com.pynapli.server.media

import com.pynapli.server.db.withConnection
import java.sql.Types
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** SEC-3: the storage side of [MediaContentVerifier]. Kept apart from [MediaRepository] on purpose. */
interface MediaContentCheckRepository {
    suspend fun findContentCheck(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ): MediaContentCheckRow?

    /** Records the clean copy (type, size, dimensions). False when the row was already verified or is gone. */
    suspend fun recordContentVerified(
        ownerUserId: UUID,
        mediaAssetId: UUID,
        contentType: String,
        byteSize: Long,
        pixelWidth: Int?,
        pixelHeight: Int?,
    ): Boolean

    /** Not an image/video we accept: failed + removed, so it is never served and the purge takes it. */
    suspend fun markContentRejected(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ): Boolean

    /** The staged upload was deleted. */
    suspend fun clearUploadObjectKey(mediaAssetId: UUID): Boolean

    /**
     * Claims the row for one content check (V181). True only for the caller that set
     * content_check_started_at on an unverified row with no claim, or a claim older than five minutes.
     */
    suspend fun claimContentCheck(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ): Boolean

    /** Drops the claim, so a check that failed for a retryable reason can run again at once. */
    suspend fun releaseContentCheck(mediaAssetId: UUID): Boolean

    /**
     * Slice 3: both private renditions ([MediaPrivateRenditions]) were written. False when the row is
     * gone, deleted or not verified (the purge deletes the objects with the row either way).
     */
    suspend fun markPrivateRenditionsReady(mediaAssetId: UUID): Boolean
}

data class MediaContentCheckRow(
    val mediaAssetId: UUID,
    val ownerUserId: UUID,
    val mediaType: String,
    val storageProvider: String,
    val storageBucket: String,
    val storageObjectKey: String,
    val uploadObjectKey: String?,
    val contentType: String,
    val byteSize: Long,
    val pixelWidth: Int?,
    val pixelHeight: Int?,
    val checkRequired: Boolean,
    val verifiedAt: Instant?,
    val processingStatus: String,
    val moderationStatus: String,
    val deletedAt: Instant?,
    // Slice 3: 'private' and 'message' assets get private renditions next to their clean copy.
    val intendedAlbumKind: String? = null,
)

internal suspend fun DataSource.findMediaContentCheck(
    ownerUserId: UUID,
    mediaAssetId: UUID,
): MediaContentCheckRow? =
    withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT id, owner_user_id, media_type, storage_provider, storage_bucket, storage_object_key,
                       upload_object_key, content_type, byte_size, pixel_width, pixel_height,
                       content_check_required, content_verified_at, processing_status, moderation_status, deleted_at,
                       intended_album_kind
                FROM media_assets
                WHERE id = ? AND owner_user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.setObject(2, ownerUserId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) return@withConnection null
                    MediaContentCheckRow(
                        mediaAssetId = rs.getObject("id", UUID::class.java),
                        ownerUserId = rs.getObject("owner_user_id", UUID::class.java),
                        mediaType = rs.getString("media_type"),
                        storageProvider = rs.getString("storage_provider"),
                        storageBucket = rs.getString("storage_bucket"),
                        storageObjectKey = rs.getString("storage_object_key"),
                        uploadObjectKey = rs.getString("upload_object_key"),
                        contentType = rs.getString("content_type"),
                        byteSize = rs.getLong("byte_size"),
                        pixelWidth = rs.getInt("pixel_width").takeUnless { rs.wasNull() },
                        pixelHeight = rs.getInt("pixel_height").takeUnless { rs.wasNull() },
                        checkRequired = rs.getBoolean("content_check_required"),
                        verifiedAt = rs.getTimestamp("content_verified_at")?.toInstant(),
                        processingStatus = rs.getString("processing_status"),
                        moderationStatus = rs.getString("moderation_status"),
                        deletedAt = rs.getTimestamp("deleted_at")?.toInstant(),
                        intendedAlbumKind = rs.getString("intended_album_kind"),
                    )
                }
            }
    }

internal suspend fun DataSource.recordMediaContentVerified(
    ownerUserId: UUID,
    mediaAssetId: UUID,
    contentType: String,
    byteSize: Long,
    pixelWidth: Int?,
    pixelHeight: Int?,
): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET content_type = ?,
                    byte_size = ?,
                    pixel_width = ?,
                    pixel_height = ?,
                    content_verified_at = now(),
                    updated_at = now()
                WHERE id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                  AND content_verified_at IS NULL
                  AND moderation_status <> 'removed'
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, contentType)
                statement.setLong(2, byteSize)
                pixelWidth?.let { statement.setInt(3, it) } ?: statement.setNull(3, Types.INTEGER)
                pixelHeight?.let { statement.setInt(4, it) } ?: statement.setNull(4, Types.INTEGER)
                statement.setObject(5, mediaAssetId)
                statement.setObject(6, ownerUserId)
                statement.executeUpdate() == 1
            }
    }

internal suspend fun DataSource.markMediaContentRejected(
    ownerUserId: UUID,
    mediaAssetId: UUID,
): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET processing_status = 'failed',
                    moderation_status = 'removed',
                    updated_at = now()
                WHERE id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                  AND content_verified_at IS NULL
                  AND processing_status IN ('pending_upload', 'uploaded')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.setObject(2, ownerUserId)
                statement.executeUpdate() == 1
            }
    }

internal suspend fun DataSource.clearMediaUploadObjectKey(mediaAssetId: UUID): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement("UPDATE media_assets SET upload_object_key = NULL WHERE id = ? AND upload_object_key IS NOT NULL")
            .use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.executeUpdate() == 1
            }
    }

internal suspend fun DataSource.claimMediaContentCheck(
    ownerUserId: UUID,
    mediaAssetId: UUID,
): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET content_check_started_at = now()
                WHERE id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                  AND content_verified_at IS NULL
                  AND (content_check_started_at IS NULL OR content_check_started_at < now() - interval '5 minutes')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.setObject(2, ownerUserId)
                statement.executeUpdate() == 1
            }
    }

internal suspend fun DataSource.releaseMediaContentCheck(mediaAssetId: UUID): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement("UPDATE media_assets SET content_check_started_at = NULL WHERE id = ? AND content_check_started_at IS NOT NULL")
            .use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.executeUpdate() == 1
            }
    }

/** Slice 3: see [MediaContentCheckRepository.markPrivateRenditionsReady]. */
internal suspend fun DataSource.markMediaPrivateRenditionsReady(mediaAssetId: UUID): Boolean =
    withConnection { connection ->
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET private_renditions_ready_at = now()
                WHERE id = ?
                  AND deleted_at IS NULL
                  AND content_verified_at IS NOT NULL
                  AND private_renditions_ready_at IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, mediaAssetId)
                statement.executeUpdate() == 1
            }
    }
