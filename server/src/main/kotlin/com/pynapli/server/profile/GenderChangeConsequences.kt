package com.pynapli.server.profile

import com.pynapli.server.psync.cancelLivePsyncSessionsOf
import com.pynapli.server.tonight.checkin.deleteTonightCheckInsOnLiveSessionsOf
import java.sql.Connection
import java.util.UUID

/**
 * What a real gender CHANGE (S2-4c review, "bank likes, then flip") does, inside the transaction that
 * writes it. Called by the editor change ([JdbcProfileMutationActions.updateProfile]) and the support
 * change ([JdbcProfileMutationActions.adminSetGender]) only when the row-locked stored gender was one of
 * the five and the new one differs; never for a free first set, a restore or a same-gender save.
 *
 * - The member's unanswered outgoing likes and Pineapple Likes (live, no match with the target, and no
 *   live like back from the target) are retired: `rewound_at` set, `retired_reason = 'gender_changed'`
 *   (V152). Pineapple inventory is NOT refunded. A retired like can never make a match (matching reads
 *   live likes only), drops out of the target's deck boost, and leaves the target's Likes You: its
 *   Activity row is hidden here, and an undelivered side effect that would write it is deleted (the
 *   delivery liveness check also skips one already claimed: JdbcMatchSideEffectLiveness).
 * - Every Psync session the member takes part in that has not ended is cancelled, exactly as account
 *   deletion does (cancelLivePsyncSessionsOf), FIRST: a cancelled session never resolves, so likes the
 *   member swiped in it are never delivered (they would otherwise escape this retirement by landing
 *   after it). Cancelling takes the session row lock, so a completion already delivering likes
 *   finishes first and the retirement below then sees them. Unlike a retired like, a Pineapple Like
 *   spent in a cancelled session is refunded by the usual sweep (claimUndeliveredPsyncPineappleRefunds):
 *   it was never delivered. The linked partner's session ends too (it is one shared session).
 * - Every Playing Tonight session the member takes part in that is proposed, scheduled or active ends
 *   (the account-deletion statement). Only the venue check-in on a session ending now is deleted
 *   (V141's trigger would drop it with the status change; deleting first does not rely on that); a
 *   check-in on any other session, anyone's, is untouched.
 *
 * Kind-based state elsewhere is read live from the profile (Grid, Swipe, Tonight feed), so nothing else
 * needs rewriting. Shared rank / candidate-pool caches are TTL-bounded and have no per-member
 * invalidation; HTTP is canonical (CLAUDE.md), so a cached page may still order the member by their
 * old kind until it expires.
 *
 * Deliberately set-based and WITHOUT the per-pair swipe lock (a member may have thousands of likes).
 * Accepted narrow race: a target's like-back committed concurrently with the change can still match a
 * like this retires (the like-back's transaction read it as live first).
 */
internal data class GenderChangeConsequences(
    val retiredLikeTargets: List<UUID>,
    val endedTonightSessions: Int,
    val cancelledPsyncSessions: Int,
)

internal fun Connection.applyGenderChangeConsequences(userId: UUID): GenderChangeConsequences {
    val cancelledPsync = cancelLivePsyncSessionsOf(userId)
    val targets =
        prepareStatement(
            """
            WITH retired AS (
                UPDATE swipe_actions sa
                SET rewound_at = now(), retired_reason = 'gender_changed'
                WHERE sa.actor_user_id = ?
                  AND sa.rewound_at IS NULL
                  AND sa.action IN ('like', 'pineapple_like')
                  AND NOT EXISTS (
                      SELECT 1 FROM matches m
                      WHERE (m.user_a = sa.actor_user_id AND m.user_b = sa.target_user_id)
                         OR (m.user_a = sa.target_user_id AND m.user_b = sa.actor_user_id)
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM swipe_actions back
                      WHERE back.actor_user_id = sa.target_user_id
                        AND back.target_user_id = sa.actor_user_id
                        AND back.rewound_at IS NULL
                        AND back.action IN ('like', 'pineapple_like')
                  )
                RETURNING sa.target_user_id
            )
            SELECT DISTINCT target_user_id FROM retired
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }

    if (targets.isNotEmpty()) {
        val targetArray = createArrayOf("uuid", targets.toTypedArray())
        // Out of the targets' Likes You (and its counts and signals): the same hide as an unmatch.
        prepareStatement(
            """
            UPDATE activity_events
            SET visibility_status = 'hidden',
                deleted_at = COALESCE(deleted_at, now()),
                updated_at = now()
            WHERE event_type IN ('swipe_like', 'pineapple_like', 'intro_note')
              AND deleted_at IS NULL
              AND actor_user_id = ?
              AND recipient_user_id = ANY(?::uuid[])
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setArray(2, targetArray)
            statement.executeUpdate()
        }
        // A like whose Activity row is not written yet must not write it later.
        prepareStatement(
            """
            DELETE FROM match_side_effect_outbox
            WHERE delivered_at IS NULL
              AND kind = 'swipe_interest'
              AND actor_user_id = ?
              AND target_user_id = ANY(?::uuid[])
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setArray(2, targetArray)
            statement.executeUpdate()
        }
    }

    deleteTonightCheckInsOnLiveSessionsOf(userId)
    val endedTonight =
        prepareStatement(
            """
            UPDATE tonight_sessions
            SET status = 'ended', ended_at = COALESCE(ended_at, now())
            WHERE status IN ('proposed', 'scheduled', 'active')
              AND id IN (SELECT session_id FROM tonight_session_participants WHERE user_id = ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    return GenderChangeConsequences(
        retiredLikeTargets = targets,
        endedTonightSessions = endedTonight,
        cancelledPsyncSessions = cancelledPsync,
    )
}
