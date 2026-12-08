package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import java.sql.Connection
import java.sql.Timestamp
import java.util.UUID

/**
 * RT-1 (red team R1, founder decision D2): which messages the viewer may read, correlated on [message] (a
 * `messages` alias). Only an active participant reads any: an invited one reads none, not even a notice,
 * until they are in. Someone who joined by invite (a partner brought in, or anyone re-invited after
 * leaving: only an invite sets `invited_at`) reads only what was posted from when they became active
 * (`joined_at`, set at activation), so a rejoin never brings back the gap. The people a conversation was
 * made with (a Grid open, a match, a Psync together match: no invite) read all of it. One placeholder: the
 * viewer.
 */
internal fun viewerHistoryWindowSql(message: String): String =
    "EXISTS (SELECT 1 FROM conversation_participants hw_cp " +
        "WHERE hw_cp.conversation_id = $message.conversation_id " +
        "AND hw_cp.user_id = ? " +
        "AND hw_cp.left_at IS NULL " +
        "AND hw_cp.invitation_status = 'active' " +
        "AND (hw_cp.invited_at IS NULL OR $message.created_at >= hw_cp.joined_at))"

internal fun Connection.loadLastMessage(
    userId: UUID,
    conversationId: UUID,
    effectiveExpirySeconds: Int?,
    // "Hide from people you know": the viewer's token; never a message from anyone hiding from them.
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): MessageRecord? =
    prepareStatement(
        """
        SELECT id,
               conversation_id,
               sender_user_id,
               CASE WHEN deleted_at IS NULL THEN body ELSE '' END AS body,
               created_at,
               moderation_status,
               deleted_at,
               message_type,
               $MESSAGE_MEDIA_SELECT_COLUMNS
               CASE
                   WHEN deleted_at IS NOT NULL THEN 'deleted'
                   WHEN moderation_status = 'held' THEN 'held_for_review'
                   WHEN sender_user_id <> ? THEN 'received'
                   WHEN NOT EXISTS (
                       SELECT 1
                       FROM conversation_participants cp
                       WHERE cp.conversation_id = messages.conversation_id
                         AND cp.user_id <> messages.sender_user_id
                         AND cp.left_at IS NULL
                         AND cp.invitation_status = 'active'
                         AND cp.last_read_at < messages.created_at
                         -- "Hide from people you know": someone hiding from the viewer never decides their "read".
                         AND ${ContactBlockSql.notHiddenFromViewer("cp.user_id")}
                   ) THEN 'read'
                   ELSE 'sent'
               END AS delivery_status
        FROM messages
        WHERE conversation_id = ?
          AND (
              (
                  deleted_at IS NOT NULL
                  AND (
                      moderation_status = 'visible'
                      OR (moderation_status = 'held' AND sender_user_id = ?)
                  )
              )
              OR (
                  deleted_at IS NULL
                  AND (
                      moderation_status = 'visible'
                      OR (moderation_status = 'held' AND sender_user_id = ?)
                  )
              )
          )
          AND $MESSAGE_EXPIRY_FILTER
          AND (messages.message_type = 'system' OR ${ContactBlockSql.actNotHiddenFromViewer("messages.sender_user_id", "messages.created_at")})
          -- RT-1: never a message from before the viewer joined, nothing for an invited viewer.
          AND ${viewerHistoryWindowSql("messages")}
        ORDER BY created_at DESC, id DESC
        LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId) // MESSAGE_MEDIA_SELECT_COLUMNS media_revealed (viewer)
        statement.setObject(2, userId) // delivery_status CASE (viewer)
        statement.setString(3, viewerContactToken) // delivery_status: read state of visible participants only
        statement.setObject(4, conversationId)
        statement.setObject(5, userId)
        statement.setObject(6, userId)
        statement.setObject(7, effectiveExpirySeconds, java.sql.Types.INTEGER)
        statement.setObject(8, effectiveExpirySeconds, java.sql.Types.INTEGER)
        statement.setString(9, viewerContactToken) // hidden-from rule
        statement.setObject(10, userId) // RT-1 history window (viewer)
        statement.executeQuery().use { rs ->
            if (rs.next()) rs.enrichMessageMedia(rs.toMessageRecord(deliveryStatus = rs.getString("delivery_status"))) else null
        }
    }

/** Loads a single message enriched with media facts for [userId], gated to an active participant. */
internal fun Connection.loadMessageForViewer(
    userId: UUID,
    messageId: UUID,
): MessageRecord? =
    prepareStatement(
        """
        SELECT id,
               conversation_id,
               sender_user_id,
               CASE WHEN deleted_at IS NULL THEN body ELSE '' END AS body,
               created_at,
               moderation_status,
               deleted_at,
               message_type,
               $MESSAGE_MEDIA_SELECT_COLUMNS
               CASE
                   WHEN deleted_at IS NOT NULL THEN 'deleted'
                   WHEN moderation_status = 'held' THEN 'held_for_review'
                   WHEN sender_user_id <> ? THEN 'received'
                   ELSE 'sent'
               END AS delivery_status
        FROM messages
        WHERE id = ?
          AND deleted_at IS NULL
          -- An active participant, and (RT-1) never a message from before they joined.
          AND ${viewerHistoryWindowSql("messages")}
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId) // MESSAGE_MEDIA_SELECT_COLUMNS media_revealed (viewer)
        statement.setObject(2, userId) // delivery_status CASE (viewer)
        statement.setObject(3, messageId)
        statement.setObject(4, userId) // participant gate
        statement.executeQuery().use { rs ->
            if (rs.next()) rs.enrichMessageMedia(rs.toMessageRecord(deliveryStatus = rs.getString("delivery_status"))) else null
        }
    }

internal fun Connection.loadMessages(
    userId: UUID,
    conversationId: UUID,
    limit: Int,
    before: MessagePageCursor?,
    effectiveExpirySeconds: Int?,
    // "Hide from people you know": the viewer's token; messages from anyone hiding from them are left out.
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): MessagePageRecord {
    val pageSize = limit.coerceIn(1, 100)
    val query = buildMessagePageQuery(before)

    val newestFirst =
        prepareStatement(query).use { statement ->
            var index = 1
            statement.setObject(index++, userId) // MESSAGE_MEDIA_SELECT_COLUMNS media_revealed (viewer)
            statement.setObject(index++, userId) // delivery_status CASE (viewer)
            statement.setString(index++, viewerContactToken) // delivery_status: read state of visible participants only
            statement.setObject(index++, conversationId)
            statement.setObject(index++, userId)
            statement.setObject(index++, userId)
            statement.setObject(index++, effectiveExpirySeconds, java.sql.Types.INTEGER)
            statement.setObject(index++, effectiveExpirySeconds, java.sql.Types.INTEGER)
            statement.setString(index++, viewerContactToken) // hidden-from rule
            statement.setObject(index++, userId) // RT-1 history window (viewer)
            if (before != null) {
                val beforeTimestamp = Timestamp.from(before.createdAt)
                statement.setTimestamp(index++, beforeTimestamp)
                statement.setTimestamp(index++, beforeTimestamp)
                statement.setObject(index++, before.messageId)
            }
            statement.setInt(index, pageSize + 1)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.enrichMessageMedia(rs.toMessageRecord(deliveryStatus = rs.getString("delivery_status"))))
                    }
                }
            }
        }

    val pageMessages = newestFirst.take(pageSize)
    return MessagePageRecord(
        messages = pageMessages.asReversed(),
        nextCursor =
            if (newestFirst.size > pageSize) {
                pageMessages.lastOrNull()?.toCursor()
            } else {
                null
            },
    )
}

private fun buildMessagePageQuery(before: MessagePageCursor?): String =
    buildString {
        append(
            """
            SELECT id,
                   conversation_id,
                   sender_user_id,
                   CASE WHEN deleted_at IS NULL THEN body ELSE '' END AS body,
                   created_at,
                   moderation_status,
                   deleted_at,
                   message_type,
                   $MESSAGE_MEDIA_SELECT_COLUMNS
                   CASE
                       WHEN deleted_at IS NOT NULL THEN 'deleted'
                       WHEN moderation_status = 'held' THEN 'held_for_review'
                       WHEN sender_user_id <> ? THEN 'received'
                       WHEN NOT EXISTS (
                           SELECT 1
                           FROM conversation_participants cp
                           WHERE cp.conversation_id = messages.conversation_id
                             AND cp.user_id <> messages.sender_user_id
                             AND cp.left_at IS NULL
                             AND cp.invitation_status = 'active'
                             AND cp.last_read_at < messages.created_at
                             -- "Hide from people you know": someone hiding from the viewer never decides their "read".
                             AND ${ContactBlockSql.notHiddenFromViewer("cp.user_id")}
                       ) THEN 'read'
                       ELSE 'sent'
                   END AS delivery_status
            FROM messages
            WHERE conversation_id = ?
              AND (
                  (
                      deleted_at IS NOT NULL
                      AND (
                          moderation_status = 'visible'
                          OR (moderation_status = 'held' AND sender_user_id = ?)
                      )
                  )
                  OR (
                      deleted_at IS NULL
                      AND (
                          moderation_status = 'visible'
                          OR (moderation_status = 'held' AND sender_user_id = ?)
                      )
                  )
              )
              AND $MESSAGE_EXPIRY_FILTER
              AND (messages.message_type = 'system' OR ${ContactBlockSql.actNotHiddenFromViewer("messages.sender_user_id", "messages.created_at")})
              -- RT-1: never a message from before the viewer joined, nothing for an invited viewer.
              AND ${viewerHistoryWindowSql("messages")}
            """.trimIndent(),
        )
        append('\n')
        if (before != null) {
            append(
                """
                AND (
                    created_at < ?
                    OR (created_at = ? AND id < ?)
                )
                """.trimIndent(),
            )
            append('\n')
        }
        append(
            """
            ORDER BY created_at DESC, id DESC
            LIMIT ?
            """.trimIndent(),
        )
    }
