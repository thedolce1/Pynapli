package com.pynapli.server.swipe

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairForTransaction
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Unmatch (S2-1, SWIPE_IMPLEMENTATION_SPEC "Unmatch"). `swipe_unmatches` (V143) remembers the pair;
 * these helpers are shared by Swipe, like-back, rewind, Psync resolution and the messaging guard.
 */
internal object SwipeUnmatchSql {
    /**
     * `AND NOT EXISTS (...)` for two SQL expressions naming user ids, so a query can exclude an
     * unmatched pair without adding a positional bind.
     */
    fun notUnmatchedClause(
        userExpr: String,
        otherExpr: String,
    ): String =
        """
        AND NOT EXISTS (
            SELECT 1 FROM swipe_unmatches su
            WHERE su.user_a = LEAST($userExpr, $otherExpr)
              AND su.user_b = GREATEST($userExpr, $otherExpr)
        )
        """.trimIndent()
}

/** Whether [a] and [b] have unmatched (either of them, at any time). */
internal fun Connection.isPairUnmatched(
    a: UUID,
    b: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM swipe_unmatches
            WHERE user_a = LEAST(?::uuid, ?::uuid)
              AND user_b = GREATEST(?::uuid, ?::uuid)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, a)
        statement.setObject(2, b)
        statement.setObject(3, a)
        statement.setObject(4, b)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/** Everyone [userId] unmatched or was unmatched by. */
internal fun Connection.listUnmatchedUserIds(userId: UUID): Set<UUID> =
    prepareStatement(
        """
        SELECT user_b AS other_id FROM swipe_unmatches WHERE user_a = ?
        UNION
        SELECT user_a AS other_id FROM swipe_unmatches WHERE user_b = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject("other_id", UUID::class.java)) }
        }
    }

enum class UnmatchOutcome {
    /** The match was ended by this call. */
    UNMATCHED,

    /** The pair had already unmatched (a retry, or the other person got there first): nothing changed. */
    ALREADY_UNMATCHED,

    /** There is no match between the two to end. */
    NO_MATCH,
}

/**
 * Ends the match between [viewerUserId] and [targetUserId] in one transaction, under the same pair
 * lock every like and match takes (so a concurrent like-back or Psync resolve can't re-make it):
 *  - records the pair in `swipe_unmatches` (what keeps it ended);
 *  - deletes the match row; its inbox acknowledgements, celebrations and undelivered match side
 *    effects cascade with it, so no push or rail item can arrive afterwards;
 *  - keeps both people's live decisions on each other, writing a pass for a side that has none, so
 *    neither is dealt the other again in Swipe or Psync (rewind and like-back refuse the pair);
 *  - hides the pair's like and match Activity rows both ways (Likes You) and drops their undelivered
 *    Likes You side effects.
 * Messages are not touched: the conversation is hidden and closed by MessagingConversationGuard.
 * Nothing is written for the other person (no push, no system message, no Activity row).
 */
internal fun Connection.unmatchTransaction(
    viewerUserId: UUID,
    targetUserId: UUID,
    now: Instant,
    passIdFactory: () -> UUID = UUID::randomUUID,
): UnmatchOutcome =
    inTransaction {
        lockPairForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, viewerUserId, targetUserId)
        if (isPairUnmatched(viewerUserId, targetUserId)) return@inTransaction UnmatchOutcome.ALREADY_UNMATCHED
        val deleted =
            prepareStatement(
                """
                DELETE FROM matches
                WHERE user_a = LEAST(?::uuid, ?::uuid)
                  AND user_b = GREATEST(?::uuid, ?::uuid)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, viewerUserId)
                statement.setObject(2, targetUserId)
                statement.setObject(3, viewerUserId)
                statement.setObject(4, targetUserId)
                statement.executeUpdate()
            }
        if (deleted == 0) return@inTransaction UnmatchOutcome.NO_MATCH

        prepareStatement(
            """
            INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id, created_at)
            VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?, ?)
            ON CONFLICT DO NOTHING
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, viewerUserId)
            statement.setObject(2, targetUserId)
            statement.setObject(3, viewerUserId)
            statement.setObject(4, targetUserId)
            statement.setObject(5, viewerUserId)
            statement.setTimestamp(6, Timestamp.from(now))
            statement.executeUpdate()
        }

        // A matched pair always has live likes both ways; this only covers a side that somehow has no
        // live decision, so the pair can never be dealt to each other again.
        for ((actor, target) in listOf(viewerUserId to targetUserId, targetUserId to viewerUserId)) {
            prepareStatement(
                """
                INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action)
                VALUES (?, ?, ?, 'pass')
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, passIdFactory())
                statement.setObject(2, actor)
                statement.setObject(3, target)
                statement.executeUpdate()
            }
        }

        prepareStatement(
            """
            UPDATE activity_events
            SET visibility_status = 'hidden',
                deleted_at = COALESCE(deleted_at, ?),
                updated_at = ?
            WHERE event_type IN ('swipe_like', 'pineapple_like', 'intro_note', 'match')
              AND deleted_at IS NULL
              AND (
                  (actor_user_id = ? AND recipient_user_id = ?)
                  OR (actor_user_id = ? AND recipient_user_id = ?)
              )
            """.trimIndent(),
        ).use { statement ->
            statement.setTimestamp(1, Timestamp.from(now))
            statement.setTimestamp(2, Timestamp.from(now))
            statement.setObject(3, viewerUserId)
            statement.setObject(4, targetUserId)
            statement.setObject(5, targetUserId)
            statement.setObject(6, viewerUserId)
            statement.executeUpdate()
        }

        prepareStatement(
            """
            DELETE FROM match_side_effect_outbox
            WHERE delivered_at IS NULL
              AND (
                  (actor_user_id = ? AND target_user_id = ?)
                  OR (actor_user_id = ? AND target_user_id = ?)
              )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, viewerUserId)
            statement.setObject(2, targetUserId)
            statement.setObject(3, targetUserId)
            statement.setObject(4, viewerUserId)
            statement.executeUpdate()
        }
        UnmatchOutcome.UNMATCHED
    }
