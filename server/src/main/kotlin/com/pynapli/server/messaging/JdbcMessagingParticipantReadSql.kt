package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import java.sql.Connection
import java.util.UUID

internal fun Connection.isActiveParticipant(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM conversation_participants
            WHERE conversation_id = ?
              AND user_id = ?
              AND left_at IS NULL
              AND invitation_status = 'active'
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

internal fun Connection.hasReadableSeat(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM conversation_participants
            WHERE conversation_id = ?
              AND user_id = ?
              AND left_at IS NULL
              AND invitation_status IN ('active', 'invited')
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/**
 * Moves the viewer's read mark up to the newest visible message (never back), and returns whether it moved.
 * MC-4 (M1): a repeat mark changes no row, so the caller publishes no MESSAGE_READ and two open chats can't
 * ping-pong read marks. The mark is never empty (`last_read_at` is NOT NULL, set on joining), so a thread with
 * nothing newer than it does not move: it used to take a fresh now() on every call, and publish every time.
 */
internal fun Connection.markRead(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    prepareStatement(
        """
        WITH target AS (
            SELECT GREATEST(
                participant.last_read_at,
                (
                    SELECT MAX(created_at)
                    FROM messages
                    WHERE conversation_id = participant.conversation_id
                      AND deleted_at IS NULL
                      AND moderation_status = 'visible'
                )
            ) AS read_at
            FROM conversation_participants participant
            WHERE participant.conversation_id = ?
              AND participant.user_id = ?
        )
        UPDATE conversation_participants
        SET last_read_at = target.read_at
        FROM target
        WHERE conversation_id = ?
          AND user_id = ?
          AND left_at IS NULL
          AND invitation_status IN ('active', 'invited')
          AND last_read_at IS DISTINCT FROM target.read_at
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.setObject(3, conversationId)
        statement.setObject(4, userId)
        statement.executeUpdate() > 0
    }

/** The viewer's unread count in each of [conversationIds] that has any (absent = 0). MC-8 (M18): one GROUP BY query. */
internal fun Connection.loadUnreadCounts(
    userId: UUID,
    conversationIds: Collection<UUID>,
    // "Hide from people you know": the viewer's token; messages from anyone hiding from them don't count.
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): Map<UUID, Int> =
    prepareStatement(
        """
        SELECT m.conversation_id, COUNT(*) AS unread_count
        FROM messages m
        JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id = ?
         AND cp.left_at IS NULL
         -- RT-1 (R1, D2): an invited viewer has nothing unread, and a joiner counts only from when they joined
         -- (viewerHistoryWindowSql's rule).
         AND cp.invitation_status = 'active'
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
        WHERE m.conversation_id = ANY(?)
          AND m.sender_user_id <> ?
          AND m.deleted_at IS NULL
          AND m.moderation_status = 'visible'
          AND m.created_at > cp.last_read_at
          AND ${ContactBlockSql.actNotHiddenFromViewer("m.sender_user_id", "m.created_at")}
        GROUP BY m.conversation_id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setArray(2, uuidArray(conversationIds))
        statement.setObject(3, userId)
        statement.setString(4, viewerContactToken)
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) put(rs.getObject("conversation_id", UUID::class.java), rs.getInt("unread_count"))
            }
        }
    }

internal fun Connection.insertMessageReviewQueue(
    messageId: UUID,
    senderUserId: UUID,
    conversationId: UUID,
    reason: String,
) {
    prepareStatement(
        """
        INSERT INTO message_review_queue (
            id,
            message_id,
            sender_user_id,
            conversation_id,
            reason
        )
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT (message_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, messageId)
        statement.setObject(3, senderUserId)
        statement.setObject(4, conversationId)
        statement.setString(5, reason)
        statement.executeUpdate()
    }
}
