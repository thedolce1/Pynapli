package com.pynapli.server.messaging

import java.sql.Connection
import java.util.UUID

internal fun Connection.insertMessage(
    messageId: UUID,
    userId: UUID,
    conversationId: UUID,
    body: String,
    moderationStatus: String,
    bodyFingerprint: String?,
    safetyReason: String?,
    clientIdempotencyKey: String? = null,
): MessageRecord =
    prepareStatement(
        """
        INSERT INTO messages (
            id,
            conversation_id,
            sender_user_id,
            body,
            moderation_status,
            body_fingerprint,
            safety_reason,
            client_idempotency_key,
            expires_at
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, $MESSAGE_EXPIRES_AT_FOR_NEW_MESSAGE)
        RETURNING id, conversation_id, sender_user_id, body, created_at, moderation_status, deleted_at, message_type, media_asset_id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.setString(4, body)
        statement.setString(5, moderationStatus)
        statement.setString(6, bodyFingerprint)
        statement.setString(7, safetyReason)
        statement.setString(8, clientIdempotencyKey)
        statement.setObject(9, conversationId) // SEC-7 (#11): expires_at from the conversation's timer
        statement.executeQuery().use { rs ->
            rs.next()
            rs.toMessageRecord(
                deliveryStatus =
                    if (moderationStatus == MessageModerationStatus.HELD) {
                        MESSAGE_DELIVERY_HELD_FOR_REVIEW
                    } else {
                        MESSAGE_DELIVERY_SENT
                    },
            )
        }
    }

/**
 * Returns the existing message a sender already created in this conversation under
 * [clientIdempotencyKey], if any. Delivery status mirrors the stored moderation status so a replay
 * reflects whether the original was held for review. The record is marked [MessageRecord.replayed] and
 * carries the photo's content type and size, as a fresh send does (RT-4 review).
 */
internal fun Connection.findMessageByIdempotencyKey(
    userId: UUID,
    conversationId: UUID,
    clientIdempotencyKey: String,
): MessageRecord? =
    prepareStatement(
        """
        SELECT id, conversation_id, sender_user_id, body, created_at, moderation_status, deleted_at, message_type, media_asset_id,
               $MESSAGE_REPLAY_MEDIA_COLUMNS
        FROM messages
        WHERE conversation_id = ?
          AND sender_user_id = ?
          AND client_idempotency_key = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.setString(3, clientIdempotencyKey)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                rs.toMessageRecord(deliveryStatus = rs.replayDeliveryStatus()).withReplayMedia(rs)
            }
        }
    }

/**
 * RT-4 review: the media facts a replayed send answers with (no viewer reveal bind: the sender always
 * sees their own photo). Correlated on `messages.media_asset_id`; the query must name the table `messages`
 * (no alias).
 */
internal const val MESSAGE_REPLAY_MEDIA_COLUMNS =
    """
    (SELECT ma.content_type FROM media_assets ma WHERE ma.id = messages.media_asset_id) AS replay_media_content_type,
    (SELECT ma.pixel_width FROM media_assets ma WHERE ma.id = messages.media_asset_id) AS replay_media_width,
    (SELECT ma.pixel_height FROM media_assets ma WHERE ma.id = messages.media_asset_id) AS replay_media_height
    """

/**
 * The delivery status a replayed send answers with, mirroring the stored row: deleted (or removed by a
 * moderator) reads as deleted, held as held for review, visible as sent (RT-4 review).
 */
internal fun java.sql.ResultSet.replayDeliveryStatus(): String {
    val moderationStatus = getString("moderation_status")
    return when {
        getTimestamp("deleted_at") != null -> MESSAGE_DELIVERY_DELETED
        moderationStatus == MessageModerationStatus.HELD -> MESSAGE_DELIVERY_HELD_FOR_REVIEW
        moderationStatus == MessageModerationStatus.VISIBLE -> MESSAGE_DELIVERY_SENT
        else -> MESSAGE_DELIVERY_DELETED
    }
}

/** Marks [this] as a replay and fills its media facts from [MESSAGE_REPLAY_MEDIA_COLUMNS]. */
internal fun MessageRecord.withReplayMedia(rs: java.sql.ResultSet): MessageRecord =
    copy(
        replayed = true,
        mediaContentType = rs.getString("replay_media_content_type"),
        mediaWidth = rs.getInt("replay_media_width").takeUnless { rs.wasNull() },
        mediaHeight = rs.getInt("replay_media_height").takeUnless { rs.wasNull() },
        mediaRevealedByViewer = mediaAssetId != null,
    )

/** Records a centered system notice (authored by [userId], type='system') describing a change. */
internal fun Connection.insertSystemMessage(
    messageId: UUID,
    userId: UUID,
    conversationId: UUID,
    body: String,
): MessageRecord =
    prepareStatement(
        """
        INSERT INTO messages (id, conversation_id, sender_user_id, body, moderation_status, message_type)
        VALUES (?, ?, ?, ?, 'visible', 'system')
        RETURNING id, conversation_id, sender_user_id, body, created_at, moderation_status, deleted_at, message_type, media_asset_id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.setString(4, body)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.toMessageRecord(deliveryStatus = MESSAGE_DELIVERY_SENT)
        }
    }

/**
 * Inserts a media message (one chat photo + optional caption). Returns the record with media facts
 * + mediaRevealedByViewer=true, since the sender always sees their own photo.
 */
internal fun Connection.insertMediaMessage(
    messageId: UUID,
    userId: UUID,
    conversationId: UUID,
    mediaAssetId: UUID,
    contentType: String?,
    pixelWidth: Int?,
    pixelHeight: Int?,
    body: String,
    // RT-4 (R5): a first message's caption goes through the same hold as text (held / visible).
    moderationStatus: String = MessageModerationStatus.VISIBLE,
    bodyFingerprint: String? = null,
    safetyReason: String? = null,
    clientIdempotencyKey: String?,
): MessageRecord =
    prepareStatement(
        """
        INSERT INTO messages (
            id, conversation_id, sender_user_id, body, moderation_status, body_fingerprint, safety_reason,
            media_asset_id, client_idempotency_key, expires_at
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, $MESSAGE_EXPIRES_AT_FOR_NEW_MESSAGE)
        RETURNING id, conversation_id, sender_user_id, body, created_at, moderation_status, deleted_at, message_type, media_asset_id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.setString(4, body)
        statement.setString(5, moderationStatus)
        statement.setString(6, bodyFingerprint)
        statement.setString(7, safetyReason)
        statement.setObject(8, mediaAssetId)
        statement.setString(9, clientIdempotencyKey)
        statement.setObject(10, conversationId) // SEC-7 (#11): expires_at from the conversation's timer
        statement.executeQuery().use { rs ->
            rs.next()
            val deliveryStatus =
                if (moderationStatus == MessageModerationStatus.HELD) MESSAGE_DELIVERY_HELD_FOR_REVIEW else MESSAGE_DELIVERY_SENT
            rs.toMessageRecord(deliveryStatus = deliveryStatus).copy(
                mediaContentType = contentType,
                mediaWidth = pixelWidth,
                mediaHeight = pixelHeight,
                mediaRevealedByViewer = true,
            )
        }
    }
