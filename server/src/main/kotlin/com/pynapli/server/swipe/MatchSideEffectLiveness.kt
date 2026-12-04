package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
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
