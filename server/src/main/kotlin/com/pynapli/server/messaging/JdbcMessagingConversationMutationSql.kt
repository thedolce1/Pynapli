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
 * SEC-7 review: locks the conversation row for the rest of the transaction, so timer changes and user-message
 * sends in one conversation run one at a time. A timer recompute then always sees the other members'
 * committed settings, and a send stamps `expires_at` from the timer as it stands once the lock is held (the
 * INSERT's own statement snapshot is taken after it). `NO KEY UPDATE` is the lock the later
 * `touchConversation` UPDATE takes anyway, and it doesn't block the foreign-key checks of other inserts.
 * Lock order: every path that writes a seat or a message of the conversation in the same transaction as a
 * timer change could (leave/unmatch, deleting your own message, moderation release) takes this lock first.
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

/** Sets the caller's own disappearing-messages timer; returns rows updated (0 = not active). */
internal fun Connection.setParticipantExpiry(
    userId: UUID,
    conversationId: UUID,
    expirySeconds: Int?,
): Int =
    prepareStatement(
        """
        UPDATE conversation_participants
        SET message_expiry_seconds = ?
        WHERE conversation_id = ?
          AND user_id = ?
          AND left_at IS NULL
          AND invitation_status = 'active'
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, expirySeconds, java.sql.Types.INTEGER)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.executeUpdate()
    }

/**
 * SEC-7 (#11): the conversation's timer, recomputed only when someone changes their setting (under
 * [lockConversationRow], taken before the setting is written): the strictest
 * setting among the people in the thread at that moment (so a member who turns it off isn't held to the
 * timer of someone who left). Leaving or unmatching runs no refresh, so it never relaxes the timer.
 * A timer that is on also applies to the history (as the read-time rule always did): every user message
 * gets the earlier of its stamped expiry and created_at + the timer. Nothing ever moves an expiry later,
 * so relaxing or turning the timer off never brings a hidden message back.
 */
internal fun Connection.refreshConversationExpiry(conversationId: UUID) {
    prepareStatement(
        """
        WITH timer AS (
            UPDATE conversations
            SET message_expiry_seconds = (
                SELECT MIN(message_expiry_seconds)
                FROM conversation_participants
                WHERE conversation_id = ?
                  AND left_at IS NULL
                  AND invitation_status = 'active'
            )
            WHERE id = ?
            RETURNING message_expiry_seconds AS seconds
        )
        UPDATE messages m
        SET expires_at = LEAST(COALESCE(m.expires_at, 'infinity'::timestamptz), m.created_at + make_interval(secs => t.seconds))
        FROM timer t
        WHERE t.seconds IS NOT NULL
          AND m.conversation_id = ?
          AND m.message_type = 'user'
          AND (m.expires_at IS NULL OR m.expires_at > m.created_at + make_interval(secs => t.seconds))
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, conversationId)
        statement.setObject(3, conversationId)
        statement.executeUpdate()
    }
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
            left_at = now(),
            message_expiry_seconds = NULL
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
