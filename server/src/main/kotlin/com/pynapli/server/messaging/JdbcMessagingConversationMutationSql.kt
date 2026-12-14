package com.pynapli.server.messaging

import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Moves the conversation up, recording [causedByUserId]: who (or whom the change is about) caused it,
 * so a viewer someone hides from never sees the thread move for that person ("Hide from people you
 * know", V121 `updated_by_user_id`). Null when nobody in particular did (a match).
 */
internal fun Connection.touchConversationAt(
    conversationId: UUID,
    updatedAt: Instant,
    causedByUserId: UUID?,
) {
    prepareStatement(
        """
        UPDATE conversations
        SET updated_at = ?,
            updated_by_user_id = ?
        WHERE id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(updatedAt))
        statement.setObject(2, causedByUserId)
        statement.setObject(3, conversationId)
        statement.executeUpdate()
    }
}

internal fun Connection.markSenderReadAt(
    userId: UUID,
    conversationId: UUID,
    readAt: Instant,
) {
    prepareStatement(
        """
        UPDATE conversation_participants
        SET last_read_at = ?
        WHERE conversation_id = ?
          AND user_id = ?
          AND left_at IS NULL
          AND invitation_status = 'active'
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(readAt))
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.executeUpdate()
    }
}

/**
 * SEC-7 review: locks the conversation row for the rest of the transaction, so user-message sends, leave/unmatch,
 * deleting your own message, moderation release and (MC-VO) view-once open claims in one conversation run one
 * at a time. `NO KEY UPDATE` is the lock the later `touchConversation` UPDATE takes anyway, and it doesn't block
 * the foreign-key checks of other inserts. Lock order: every path that writes a seat or a message of the
 * conversation takes this lock first. (It was introduced for the retired disappearing-message timers.)
 */
internal fun Connection.lockConversationRow(conversationId: UUID) {
    prepareStatement("SELECT 1 FROM conversations WHERE id = ? FOR NO KEY UPDATE").use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { }
    }
}

/** The conversation [messageId] belongs to (no lock), so a caller can take [lockConversationRow] first. */
internal fun Connection.conversationIdOfMessage(messageId: UUID): UUID? =
    prepareStatement("SELECT conversation_id FROM messages WHERE id = ?").use { statement ->
        statement.setObject(1, messageId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
    }

internal fun Connection.leaveConversationParticipant(
    userId: UUID,
    conversationId: UUID,
): Int =
    prepareStatement(
        """
        UPDATE conversation_participants
        SET invitation_status = 'left',
            invitation_responded_at = COALESCE(invitation_responded_at, now()),
            left_at = now()
        WHERE conversation_id = ?
          AND user_id = ?
          AND left_at IS NULL
          AND invitation_status IN ('active', 'invited')
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.executeUpdate()
    }

internal fun Connection.markConversationGroup(
    conversationId: UUID,
    causedByUserId: UUID?,
) {
    prepareStatement(
        """
        UPDATE conversations
        SET kind = 'group',
            updated_at = now(),
            updated_by_user_id = ?
        WHERE id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, causedByUserId)
        statement.setObject(2, conversationId)
        statement.executeUpdate()
    }
}

/** See [touchConversationAt]: [causedByUserId] is who, or whom the change is about, moved it. */
internal fun Connection.touchConversation(
    conversationId: UUID,
    causedByUserId: UUID?,
) {
    prepareStatement(
        """
        UPDATE conversations
        SET updated_at = now(),
            updated_by_user_id = ?
        WHERE id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, causedByUserId)
        statement.setObject(2, conversationId)
        statement.executeUpdate()
    }
}
