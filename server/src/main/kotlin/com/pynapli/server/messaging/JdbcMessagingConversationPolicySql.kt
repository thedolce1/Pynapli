package com.pynapli.server.messaging

import java.sql.Connection
import java.util.UUID

internal fun Connection.targetAllowsConversation(
    viewerUserId: UUID,
    targetUserId: UUID,
    origin: String,
): Boolean =
    when (origin) {
        "grid" -> targetAllowsGridConversation(viewerUserId, targetUserId)
        "swipe" -> targetAllowsSwipeConversation(viewerUserId, targetUserId)
        else -> false
    }

/**
 * MC-4 (M19): [conversationId], the direct thread of [viewerUserId] and [targetUserId], is under way: it holds a
 * visible user message that was not unsent (from either of them), or the pair has matched. Such a thread reopens past the Grid
 * "who can message me" gate. The profile's Message button mirrors this (JdbcProfileSql allow_grid_messages).
 */
internal fun Connection.directThreadAlreadyStarted(
    conversationId: UUID,
    viewerUserId: UUID,
    targetUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
                   SELECT 1 FROM messages m
                   WHERE m.conversation_id = ?
                     AND m.message_type = 'user'
                     AND m.moderation_status = 'visible'
                     AND m.deleted_at IS NULL
               )
            OR EXISTS (
                   SELECT 1 FROM matches mt
                   WHERE LEAST(mt.user_a, mt.user_b) = LEAST(?::uuid, ?::uuid)
                     AND GREATEST(mt.user_a, mt.user_b) = GREATEST(?::uuid, ?::uuid)
               )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, viewerUserId)
        statement.setObject(3, targetUserId)
        statement.setObject(4, viewerUserId)
        statement.setObject(5, targetUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/**
 * RT-1 (red team R10): opening a Grid thread checks the recipient's "who can message me" once, and an
 * empty thread is invisible to them until the first message. So the first user message re-reads it: in a
 * direct Grid thread with no user message yet, [userId] may post only if the other person still allows a
 * Grid conversation from them now, or the pair has matched since (a match always lets them talk). MC-4: an
 * unsent message does not count as started for the thread's opener (who sent it), but the other person
 * received that approach, so they may still reply without the re-read. A non-opener in a thread the other
 * person never wrote in (one they reopened from the Grid) is still re-read. True for any other thread (a
 * match or Psync thread, a group, or one already started).
 */
internal fun Connection.firstGridMessageAllowed(
    userId: UUID,
    conversationId: UUID,
): Boolean {
    val recipient =
        prepareStatement(
            """
            SELECT CASE WHEN dc.user_a_id = ? THEN dc.user_b_id ELSE dc.user_a_id END AS recipient_user_id
            FROM conversations c
            JOIN direct_conversations dc ON dc.conversation_id = c.id
            WHERE c.id = ?
              AND c.origin = 'grid'
              AND ?::uuid IN (dc.user_a_id, dc.user_b_id)
              AND NOT EXISTS (
                  SELECT 1 FROM messages m
                  WHERE m.conversation_id = c.id
                    AND m.message_type = 'user'
                    AND m.moderation_status = 'visible'
                    AND m.deleted_at IS NULL
              )
              AND (
                  c.created_by_user_id = ?::uuid
                  OR NOT EXISTS (
                      SELECT 1 FROM messages om
                      WHERE om.conversation_id = c.id
                        AND om.message_type = 'user'
                        AND om.moderation_status = 'visible'
                        AND om.sender_user_id <> ?::uuid
                  )
              )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, conversationId)
            statement.setObject(3, userId)
            statement.setObject(4, userId)
            statement.setObject(5, userId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("recipient_user_id", UUID::class.java) else null
            }
        } ?: return true
    return targetAllowsGridConversation(userId, recipient) || targetAllowsSwipeConversation(userId, recipient)
}

private fun Connection.targetAllowsGridConversation(
    viewerUserId: UUID,
    targetUserId: UUID,
): Boolean {
    val policy =
        prepareStatement(
            """
            SELECT ds.allow_grid_messages, ds.grid_message_policy
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            JOIN discovery_settings ds ON ds.user_id = u.id
            WHERE u.id = ?
              AND u.status = 'active'
              AND u.deleted_at IS NULL
              AND p.visibility_status = 'visible'
              AND ds.grid_visible = true
              AND ds.incognito = false
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, targetUserId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return false
                GridMessagePolicy(
                    allowGridMessages = rs.getBoolean("allow_grid_messages"),
                    gridMessagePolicy = rs.getString("grid_message_policy"),
                )
            }
        }

    return when {
        !policy.allowGridMessages -> false
        policy.gridMessagePolicy == "everyone" -> true
        policy.gridMessagePolicy == "verified_only" -> senderIsPhotoVerified(viewerUserId)
        policy.gridMessagePolicy == "matches_only" -> targetAllowsSwipeConversation(viewerUserId, targetUserId)
        else -> false
    }
}

// Verified means photo-verified: profiles.verified_at, the same column behind the verified badge,
// the "Verified only" discovery filters and partner_visibility = 'verified_only'.
private fun Connection.senderIsPhotoVerified(viewerUserId: UUID): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM profiles vp
            WHERE vp.user_id = ?
              AND vp.verified_at IS NOT NULL
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

private fun Connection.targetAllowsSwipeConversation(
    viewerUserId: UUID,
    targetUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM matches m
            JOIN users target
              ON target.id = ?
             AND target.status = 'active'
             AND target.deleted_at IS NULL
            JOIN profiles target_profile
              ON target_profile.user_id = target.id
             AND target_profile.visibility_status = 'visible'
            WHERE LEAST(m.user_a, m.user_b) = LEAST(?::uuid, ?::uuid)
              AND GREATEST(m.user_a, m.user_b) = GREATEST(?::uuid, ?::uuid)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, targetUserId)
        statement.setObject(2, viewerUserId)
        statement.setObject(3, targetUserId)
        statement.setObject(4, viewerUserId)
        statement.setObject(5, targetUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }
