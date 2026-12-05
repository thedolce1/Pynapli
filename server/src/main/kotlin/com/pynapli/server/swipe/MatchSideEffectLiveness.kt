package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
import com.pynapli.shared.network.dto.SwipeAction
import java.util.UUID
import javax.sql.DataSource

/**
 * Whether a [MatchSideEffect] still describes something true when it is delivered (S2-1). A side effect
 * claimed before an unmatch and delivered after it must not bring the match back (an Activity row, the
 * match conversation, the push), so [MatchSideEffectDelivery] skips an effect that is no longer live
 * and lets it be marked delivered. Likewise a like retired by its sender's gender change (S2-4c review,
 * GenderChangeConsequences) must not write the target's Likes You row after the change hid it.
 */
fun interface MatchSideEffectLiveness {
    suspend fun isLive(effect: MatchSideEffect): Boolean

    /**
     * S2-6a: whether a [MatchSideEffectKind.SWIPE_INTEREST] effect still owes its like push at delivery:
     * the like is still live (not rewound or retired), the pair has no match (the MATCH push covers that)
     * and never unmatched, neither blocks the other, and both the recipient and the liker are active
     * members outside the quarantine / terminate risk tiers (likePushStillOwed, also re-checked when the
     * push is sent). Defaults to true (nothing to check against).
     */
    suspend fun isLikePushLive(effect: MatchSideEffect): Boolean = true
}

class JdbcMatchSideEffectLiveness(
    private val dataSource: DataSource,
) : MatchSideEffectLiveness {
    override suspend fun isLive(effect: MatchSideEffect): Boolean =
        dataSource.withConnection { connection ->
            if (connection.isPairUnmatched(effect.actorUserId, effect.targetUserId)) return@withConnection false
            // S2-4c review: a like its sender withdrew by changing gender never reaches Likes You.
            if (effect.kind == MatchSideEffectKind.SWIPE_INTEREST && connection.likeRetiredByGenderChange(effect.actorUserId, effect.targetUserId)) {
                return@withConnection false
            }
            val matchId = effect.matchId
            if (effect.kind != MatchSideEffectKind.MATCH || matchId == null) return@withConnection true
            connection.matchRowExists(matchId)
        }

    override suspend fun isLikePushLive(effect: MatchSideEffect): Boolean =
        dataSource.withConnection { connection ->
            val action = if (effect.eventType == "pineapple_like") "pineapple_like" else "like"
            connection.likePushStillOwed(effect.actorUserId, effect.targetUserId, action)
        }
}

/**
 * S2-6a: the like push still holds: the actor's like (or Pineapple Like) on the target is live (not
 * rewound or retired), the pair has no match (the MATCH push covers that) and never unmatched, neither
 * blocks the other, and both accounts are active, undeleted and outside the quarantine / terminate risk
 * tiers, with the actor's profile visible (the Likes You feed's own filters, JdbcActivityFeedSql).
 * Checked when the like's side effect is delivered and again when the push is sent.
 */
internal fun java.sql.Connection.likePushStillOwed(
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
): Boolean =
    prepareStatement(
        """
        WITH pair AS (SELECT ?::uuid AS actor_id, ?::uuid AS target_id, ?::text AS action)
        SELECT EXISTS (
                   SELECT 1 FROM swipe_actions sa, pair
                   WHERE sa.actor_user_id = pair.actor_id AND sa.target_user_id = pair.target_id
                     AND sa.action = pair.action AND sa.rewound_at IS NULL
               )
           AND NOT EXISTS (
                   SELECT 1 FROM matches m, pair
                   WHERE (m.user_a = pair.actor_id AND m.user_b = pair.target_id)
                      OR (m.user_a = pair.target_id AND m.user_b = pair.actor_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM swipe_unmatches u, pair
                   WHERE u.user_a = LEAST(pair.actor_id, pair.target_id)
                     AND u.user_b = GREATEST(pair.actor_id, pair.target_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM user_blocks b, pair
                   WHERE (b.blocker_user_id = pair.actor_id AND b.blocked_user_id = pair.target_id)
                      OR (b.blocker_user_id = pair.target_id AND b.blocked_user_id = pair.actor_id)
               )
           AND (
                   SELECT COUNT(*) FROM users u
                   LEFT JOIN account_risk_states r ON r.user_id = u.id
                   CROSS JOIN pair
                   WHERE u.id IN (pair.actor_id, pair.target_id)
                     AND u.status = 'active'
                     AND u.deleted_at IS NULL
                     AND COALESCE(r.tier, 'clean') NOT IN ('quarantine', 'terminate')
               ) = 2
           AND EXISTS (
                   SELECT 1 FROM profiles p, pair
                   WHERE p.user_id = pair.actor_id AND p.visibility_status = 'visible'
               )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setObject(2, targetUserId)
        statement.setString(3, action)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * S2-6a review: the dispatch-time re-check for LIKE and PINEAPPLE_LIKE pushes ([likePushStillOwed]).
 * Every other kind, and a like push without an actor, passes untouched.
 */
class JdbcLikePushDispatchLiveness(
    private val dataSource: DataSource,
) : com.pynapli.server.notifications.NotificationDispatchLiveness {
    override suspend fun stillOwed(notification: com.pynapli.server.notifications.NotificationDeliveryRecord): Boolean {
        val action =
            when (notification.kind) {
                com.pynapli.server.notifications.NotificationKind.LIKE -> SwipeAction.LIKE
                com.pynapli.server.notifications.NotificationKind.PINEAPPLE_LIKE -> SwipeAction.PINEAPPLE_LIKE
                else -> return true
            }
        val actorUserId = notification.actorUserId ?: return true
        return dataSource.withConnection { connection -> connection.likePushStillOwed(actorUserId, notification.recipientUserId, action) }
    }
}

private fun java.sql.Connection.matchRowExists(matchId: UUID): Boolean =
    prepareStatement("SELECT EXISTS (SELECT 1 FROM matches WHERE id = ?)").use { statement ->
        statement.setObject(1, matchId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * The actor has no live like or Pineapple Like toward the target, and one was retired by a gender
 * change (`retired_reason = 'gender_changed'`, V152). A later fresh like makes it live again.
 */
private fun java.sql.Connection.likeRetiredByGenderChange(
    actorUserId: UUID,
    targetUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT NOT EXISTS (
                   SELECT 1 FROM swipe_actions
                   WHERE actor_user_id = ? AND target_user_id = ?
                     AND rewound_at IS NULL AND action IN ('like', 'pineapple_like')
               )
           AND EXISTS (
                   SELECT 1 FROM swipe_actions
                   WHERE actor_user_id = ? AND target_user_id = ?
                     AND retired_reason = 'gender_changed'
               )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setObject(2, targetUserId)
        statement.setObject(3, actorUserId)
        statement.setObject(4, targetUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
