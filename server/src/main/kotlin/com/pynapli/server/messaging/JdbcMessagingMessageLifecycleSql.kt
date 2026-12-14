package com.pynapli.server.messaging

import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

internal fun Connection.deleteOwnVisibleMessage(
    userId: UUID,
    messageId: UUID,
): MessageRecord? =
    prepareStatement(
        """
        UPDATE messages
        SET deleted_at = now()
        WHERE id = ?
          AND sender_user_id = ?
          AND deleted_at IS NULL
          AND moderation_status = 'visible'
          AND EXISTS (
              SELECT 1
              FROM conversation_participants cp
              WHERE cp.conversation_id = messages.conversation_id
                AND cp.user_id = ?
                AND cp.left_at IS NULL
                AND cp.invitation_status IN ('active', 'invited')
          )
        RETURNING id,
                  conversation_id,
                  sender_user_id,
                  '' AS body,
                  created_at,
                  moderation_status,
                  deleted_at,
                  message_type,
                  media_asset_id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, userId)
        statement.setObject(3, userId)
        statement.executeQuery().use { rs ->
            if (rs.next()) rs.toMessageRecord(deliveryStatus = MESSAGE_DELIVERY_DELETED) else null
        }
    }

/**
 * MC-1 (M2): soft-deletes the media asset of a photo message its sender just deleted for everyone, so the
 * media cleanup sweep (JdbcMediaCleanupRepository, soft-deleted branch) deletes its storage objects after the
 * soft-delete retention and stamps `storage_purged_at` (the row stays while the message references it).
 * Nothing happens while the asset is still shown somewhere: a live album placement, or another message that
 * still shows it (pre-V171 rows could share an asset). Evidence holds (an open review in
 * `message_review_queue`, an open report on the message or the media) are not checked here: the sweep checks
 * them at purge time, so a reported photo is soft-deleted now and its bytes are kept until the hold ends, then
 * purged. Returns rows updated.
 */
internal fun Connection.softDeleteDeletedMessageMediaAsset(mediaAssetId: UUID): Int =
    prepareStatement(
        """
        UPDATE media_assets a
        SET deleted_at = now(),
            updated_at = now()
        WHERE a.id = ?
          AND a.deleted_at IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM media_album_items i
              WHERE i.media_asset_id = a.id
                AND i.removed_at IS NULL
          )
          AND NOT EXISTS (
              SELECT 1 FROM messages live
              WHERE live.media_asset_id = a.id
                AND live.deleted_at IS NULL
          )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.executeUpdate()
    }

/**
 * MC-VO: soft-deletes the asset of a view-once photo [messageId] that every eligible recipient has now opened
 * (the caller checked it, in the claim transaction). It is [softDeleteDeletedMessageMediaAsset] without that
 * function's live-message clause, since the view-once message itself stays live: only another live message
 * (none since V171) or a live album placement keeps the asset. MC-1's purge then deletes the bytes after the
 * soft-delete retention unless an evidence hold (an open review or report on the message) applies. Returns
 * rows updated.
 */
internal fun Connection.softDeleteSpentViewOnceMediaAsset(
    mediaAssetId: UUID,
    messageId: UUID,
): Int =
    prepareStatement(
        """
        UPDATE media_assets a
        SET deleted_at = now(),
            updated_at = now()
        WHERE a.id = ?
          AND a.deleted_at IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM media_album_items i
              WHERE i.media_asset_id = a.id
                AND i.removed_at IS NULL
          )
          AND NOT EXISTS (
              SELECT 1 FROM messages live
              WHERE live.media_asset_id = a.id
                AND live.deleted_at IS NULL
                AND live.id <> ?
          )
          AND EXISTS (SELECT 1 FROM messages vo WHERE vo.id = ? AND vo.media_asset_id = a.id AND vo.view_once)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.setObject(2, messageId)
        statement.setObject(3, messageId)
        statement.executeUpdate()
    }

/**
 * MC-VO: the guards on a view-once open, correlated on `m` (a `messages` alias) and the participant `cp` of
 * the viewer: a live, visible view-once photo someone else sent, to an active participant who joined at or
 * before it (RT-1), and not a disappeared legacy message.
 */
private const val VIEW_ONCE_OPEN_GUARDS =
    """
          m.view_once
          AND m.media_asset_id IS NOT NULL
          AND m.deleted_at IS NULL
          AND m.moderation_status = 'visible'
          AND m.sender_user_id <> cp.user_id
          -- LEGACY (MC-VO): drop with expires_at (MESSAGE_EXPIRY_FILTER's rule).
          AND (m.message_type <> 'user' OR m.expires_at IS NULL OR m.expires_at > now())
    """

private const val VIEW_ONCE_VIEWER_JOIN =
    """
        JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id = ?
         AND cp.left_at IS NULL
         AND cp.invitation_status = 'active'
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
    """

/** MC-VO: the grace window in which the same viewer may be served the same bytes again (a lost response). */
internal const val VIEW_ONCE_GRACE_SECONDS = 30

/** MC-VO: [userId]'s view-once photo [messageId] as they may open it (see [MessagingRepository.findViewOnceOpenTarget]). */
internal fun Connection.loadViewOnceOpenTarget(
    userId: UUID,
    messageId: UUID,
): ViewOnceOpenTarget? =
    prepareStatement(
        """
        SELECT m.id,
               m.conversation_id,
               m.sender_user_id,
               m.media_asset_id,
               r.revealed_at,
               (r.revealed_at IS NOT NULL AND r.revealed_at > now() - make_interval(secs => $VIEW_ONCE_GRACE_SECONDS))
                   AS within_grace,
               (a.id IS NULL OR a.deleted_at IS NOT NULL OR a.storage_purged_at IS NOT NULL) AS asset_unavailable,
               (a.id IS NULL OR a.storage_purged_at IS NOT NULL) AS asset_purged
        FROM messages m
        $VIEW_ONCE_VIEWER_JOIN
        LEFT JOIN media_assets a ON a.id = m.media_asset_id
        LEFT JOIN message_media_reveals r ON r.message_id = m.id AND r.user_id = cp.user_id
        WHERE m.id = ?
          AND $VIEW_ONCE_OPEN_GUARDS
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, messageId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                ViewOnceOpenTarget(
                    messageId = rs.getObject("id", UUID::class.java),
                    conversationId = rs.getObject("conversation_id", UUID::class.java),
                    senderUserId = rs.getObject("sender_user_id", UUID::class.java),
                    mediaAssetId = rs.getObject("media_asset_id", UUID::class.java),
                    openedAt = rs.getTimestamp("revealed_at")?.toInstant(),
                    withinGrace = rs.getBoolean("within_grace"),
                    assetUnavailable = rs.getBoolean("asset_unavailable"),
                    assetPurged = rs.getBoolean("asset_purged"),
                )
            }
        }
    }

/**
 * MC-VO: records [userId]'s single open of [messageId]. A first open also needs the asset live (not soft-deleted
 * or purged). True when this call wrote the ledger row.
 */
internal fun Connection.insertViewOnceOpen(
    userId: UUID,
    messageId: UUID,
): Boolean =
    prepareStatement(
        """
        INSERT INTO message_media_reveals (message_id, user_id)
        SELECT m.id, cp.user_id
        FROM messages m
        $VIEW_ONCE_VIEWER_JOIN
        WHERE m.id = ?
          AND $VIEW_ONCE_OPEN_GUARDS
          AND EXISTS (
              SELECT 1 FROM media_assets a
              WHERE a.id = m.media_asset_id
                AND a.deleted_at IS NULL
                AND a.storage_purged_at IS NULL
          )
        ON CONFLICT (message_id, user_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, messageId)
        statement.executeUpdate() == 1
    }

/** MC-VO: whether [userId]'s existing open of [messageId] is inside the grace window; null when they have none. */
internal fun Connection.viewOnceOpenWithinGrace(
    userId: UUID,
    messageId: UUID,
): Boolean? =
    prepareStatement(
        """
        SELECT revealed_at > now() - make_interval(secs => $VIEW_ONCE_GRACE_SECONDS) AS within_grace
        FROM message_media_reveals
        WHERE message_id = ? AND user_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getBoolean("within_grace") else null }
    }

/** MC-VO: the view-once photo [messageId]'s asset when every eligible recipient has opened it, else null. */
internal fun Connection.spentViewOnceAssetId(messageId: UUID): UUID? =
    prepareStatement(
        """
        SELECT messages.media_asset_id
        FROM messages
        WHERE messages.id = ?
          AND messages.view_once
          AND $VIEW_ONCE_ALL_OPENED
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
    }

/**
 * Records [userId]'s reveal of a media message, but only when the message carries media and the
 * viewer is an active participant (the INSERT...SELECT no-ops otherwise). Idempotent. MC-VO: never a
 * view-once photo (its only way in is the open route, which serves bytes once).
 */
internal fun Connection.insertMessageMediaReveal(
    userId: UUID,
    messageId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO message_media_reveals (message_id, user_id)
        SELECT m.id, ?
        FROM messages m
        JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id = ?
         AND cp.left_at IS NULL
         AND cp.invitation_status = 'active'
         -- RT-1 (D2): never a photo from before the viewer joined (viewerHistoryWindowSql's rule).
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
        WHERE m.id = ?
          AND m.media_asset_id IS NOT NULL
          AND m.deleted_at IS NULL
          AND NOT m.view_once
          -- SEC-7 review: no reveal of a disappeared photo (MESSAGE_EXPIRY_FILTER's rule).
          -- LEGACY (MC-VO): drop with expires_at.
          AND (m.message_type <> 'user' OR m.expires_at IS NULL OR m.expires_at > now())
        ON CONFLICT (message_id, user_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.setObject(3, messageId)
        statement.executeUpdate()
    }
}

internal fun Connection.countRecentMessagesByFingerprint(
    userId: UUID,
    bodyFingerprint: String,
    since: Instant,
): Int =
    prepareStatement(
        """
        SELECT COUNT(*) AS duplicate_count
        FROM messages
        WHERE sender_user_id = ?
          AND body_fingerprint = ?
          AND created_at >= ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, bodyFingerprint)
        statement.setTimestamp(3, Timestamp.from(since))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getInt("duplicate_count")
        }
    }

internal fun Connection.hasSentMessageInConversation(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM messages m
            JOIN conversation_participants cp
              ON cp.conversation_id = m.conversation_id
             AND cp.user_id = ?
             AND cp.left_at IS NULL
             AND cp.invitation_status = 'active'
            WHERE m.conversation_id = ?
              AND m.sender_user_id = ?
              AND m.message_type = 'user'
              AND m.moderation_status = 'visible'
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }
