package com.pynapli.server.swipe

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairForTransaction
import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.messaging.findPsyncGroupTrioOf
import com.pynapli.server.messaging.leaveConversationInTransaction
import com.pynapli.server.messaging.psyncGroupUnmatchCounterparts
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
 *  - keeps both people's real live decisions on each other as they are and writes none: every place
 *    the pair must not meet again in Swipe (decks, Psync decks, Likes You, like-back, rewind, Pineapple
 *    Like) excludes `swipe_unmatches` explicitly;
 *  - hides the pair's like and match Activity rows both ways (Likes You) and drops their undelivered
 *    Likes You side effects;
 *  - skips every push still queued between the two (both directions: the match, their messages, a
 *    flirt or album request), including one parked for quiet hours;
 *  - makes one of the pair leave every group conversation they share with a third person (the one who
 *    was brought in by a partner invite when only one of them was, otherwise the person unmatching),
 *    as leaving a group does, so the third person's chat with the other stays open.
 * The direct conversation between the two is not touched: MessagingConversationGuard hides and closes it
 * for both, since nobody else is left in it. Nothing is written for the other person (no push, no system
 * message, no Activity row).
 */
internal fun Connection.unmatchTransaction(
    viewerUserId: UUID,
    targetUserId: UUID,
    now: Instant,
    tokens: ContactBlockTokens? = null,
): UnmatchOutcome =
    inTransaction {
        lockPairForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, viewerUserId, targetUserId)
        unmatchPairLocked(viewerUserId, targetUserId, now, tokens)
    }

/**
 * P-8: Unmatch from a Psync couple group ([conversationId], MESSAGING_SPEC "Unmatch"). Null when the
 * conversation is not a psync group, the viewer is not an active participant of it, or [targetUserId] is not
 * the viewer's counterpart in it: the caller then unmatches the pair as usual.
 *  - A partner unmatches the target only (the same as a per-pair unmatch): they leave the group, so the other
 *    partner and the target keep talking.
 *  - The target unmatches every partner still an ACTIVE participant of the group and still matched (both, in
 *    the usual case) atomically, in this one transaction, under the pair locks taken in sorted order (as every
 *    like, match and resolution takes them). They leave, so the group is gone for everyone (the psync-group
 *    rule: it needs the target and a partner). A partner who already left the group keeps their match with
 *    the target, even when a stale request names them. Each pair's unmatch is exactly the per-pair one
 *    ([unmatchPairLocked]); silent for everyone.
 * Participation is read after the locks. UNMATCHED when any pair was unmatched by this call,
 * ALREADY_UNMATCHED when none was but one already had been, else NO_MATCH.
 */
internal fun Connection.unmatchInPsyncGroupTransaction(
    viewerUserId: UUID,
    targetUserId: UUID,
    conversationId: UUID,
    now: Instant,
    tokens: ContactBlockTokens? = null,
): UnmatchOutcome? =
    inTransaction<UnmatchOutcome?> {
        val trio = findPsyncGroupTrioOf(conversationId) ?: return@inTransaction null
        val candidates =
            when (viewerUserId) {
                trio.targetUserId -> trio.partners.takeIf { targetUserId in it }
                in trio.partners -> listOf(trio.targetUserId).takeIf { targetUserId == trio.targetUserId }
                else -> null
            } ?: return@inTransaction null
        // Locks first (sorted), then participation and matches are read under them.
        lockPairsForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, candidates.map { viewerUserId to it })
        if (!isActiveParticipant(conversationId, viewerUserId)) return@inTransaction null
        // Only counterparts still ACTIVE in the group: a partner who left it keeps their match with the target
        // (and any 1:1 of theirs), whichever partner the (possibly stale) request named.
        val counterparts = psyncGroupUnmatchCounterparts(viewerUserId, conversationId, trio)
        if (counterparts.isEmpty()) {
            // A partner whose target left: the group is gone, so the request is the ordinary per-pair one.
            // The target with no partner left in it: nothing in this group to end (a repeat of an unmatch
            // already done answers as one, idempotently).
            return@inTransaction when {
                viewerUserId != trio.targetUserId -> null
                candidates.any { isPairUnmatched(viewerUserId, it) } -> UnmatchOutcome.ALREADY_UNMATCHED
                else -> UnmatchOutcome.NO_MATCH
            }
        }
        val outcomes = counterparts.sortedBy { it.toString() }.map { other -> unmatchPairLocked(viewerUserId, other, now, tokens) }
        when {
            UnmatchOutcome.UNMATCHED in outcomes -> UnmatchOutcome.UNMATCHED
            UnmatchOutcome.ALREADY_UNMATCHED in outcomes -> UnmatchOutcome.ALREADY_UNMATCHED
            else -> UnmatchOutcome.NO_MATCH
        }
    }

private fun Connection.isActiveParticipant(
    conversationId: UUID,
    userId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM conversation_participants
            WHERE conversation_id = ? AND user_id = ? AND left_at IS NULL AND invitation_status = 'active'
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/** The per-pair unmatch ([unmatchTransaction]), inside the caller's transaction and under its pair lock. */
private fun Connection.unmatchPairLocked(
    viewerUserId: UUID,
    targetUserId: UUID,
    now: Instant,
    tokens: ContactBlockTokens?,
): UnmatchOutcome {
    if (isPairUnmatched(viewerUserId, targetUserId)) return UnmatchOutcome.ALREADY_UNMATCHED
    val deletedMatchIds =
        prepareStatement(
            """
            DELETE FROM matches
            WHERE user_a = LEAST(?::uuid, ?::uuid)
              AND user_b = GREATEST(?::uuid, ?::uuid)
            RETURNING id
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, viewerUserId)
            statement.setObject(2, targetUserId)
            statement.setObject(3, viewerUserId)
            statement.setObject(4, targetUserId)
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }
    if (deletedMatchIds.isEmpty()) return UnmatchOutcome.NO_MATCH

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

    leaveSharedGroupConversations(viewerUserId, targetUserId, tokens)
    skipQueuedPushesBetween(viewerUserId, targetUserId, deletedMatchIds, now)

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
    return UnmatchOutcome.UNMATCHED
}

/**
 * Unmatch (S2-1): one of the pair leaves every conversation they both still belong to that also holds
 * someone else (a group: a partner was brought in), as leaving a group does, so the guard's "nobody
 * left but unmatched people" rule never closes the third person's chat. Who leaves: the one of the two
 * who was brought in by a partner invite when only one of them was (A's match with T stays A's and T's
 * when B, A's partner, unmatches T or is unmatched by T); otherwise the person unmatching.
 *
 * P-8, a Psync couple group (nobody in it was invited): the PARTNER of the pair always leaves, whoever
 * unmatches, even when nobody else is left in it. A unmatching T leaves B and T talking; T unmatching A
 * (an older client's per-pair call) also leaves B and T talking, since B's match with T stands; T unmatching
 * both (one call naming the group) makes both partners leave, so the group is gone for everyone (it needs
 * the target and a partner, PSYNC_GROUP_ALIVE_CLAUSE).
 */
private fun Connection.leaveSharedGroupConversations(
    viewerUserId: UUID,
    targetUserId: UUID,
    tokens: ContactBlockTokens?,
) {
    data class Shared(
        val conversationId: UUID,
        val viewerWasInvited: Boolean,
        val targetWasInvited: Boolean,
        val psyncTargetUserId: UUID?,
    )
    val shared =
        prepareStatement(
            """
            SELECT viewer_cp.conversation_id,
                   viewer_cp.invited_by_user_id IS NOT NULL AS viewer_was_invited,
                   target_cp.invited_by_user_id IS NOT NULL AS target_was_invited,
                   psync_group.target_user_id AS psync_target_user_id
            FROM conversation_participants viewer_cp
            JOIN conversation_participants target_cp
              ON target_cp.conversation_id = viewer_cp.conversation_id
             AND target_cp.user_id = ?
             AND target_cp.left_at IS NULL
             AND target_cp.invitation_status IN ('active', 'invited')
            LEFT JOIN psync_match_conversations psync_group
              ON psync_group.conversation_id = viewer_cp.conversation_id
             AND psync_group.target_user_id IN (viewer_cp.user_id, target_cp.user_id)
            WHERE viewer_cp.user_id = ?
              AND viewer_cp.left_at IS NULL
              AND viewer_cp.invitation_status IN ('active', 'invited')
              AND (
                  psync_group.conversation_id IS NOT NULL
                  OR EXISTS (
                      SELECT 1
                      FROM conversation_participants third_cp
                      WHERE third_cp.conversation_id = viewer_cp.conversation_id
                        AND third_cp.user_id NOT IN (viewer_cp.user_id, target_cp.user_id)
                        AND third_cp.left_at IS NULL
                        AND third_cp.invitation_status IN ('active', 'invited')
                  )
              )
            ORDER BY viewer_cp.conversation_id
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, targetUserId)
            statement.setObject(2, viewerUserId)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            Shared(
                                conversationId = rs.getObject("conversation_id", UUID::class.java),
                                viewerWasInvited = rs.getBoolean("viewer_was_invited"),
                                targetWasInvited = rs.getBoolean("target_was_invited"),
                                psyncTargetUserId = rs.getObject("psync_target_user_id", UUID::class.java),
                            ),
                        )
                    }
                }
            }
        }
    for (conversation in shared) {
        val leaver =
            when {
                // P-8: in a Psync couple group the partner of the pair leaves (the target stays with the other partner).
                conversation.psyncTargetUserId == targetUserId -> viewerUserId
                conversation.psyncTargetUserId == viewerUserId -> targetUserId
                conversation.targetWasInvited && !conversation.viewerWasInvited -> targetUserId
                else -> viewerUserId
            }
        leaveConversationInTransaction(leaver, conversation.conversationId, tokens)
    }
}

/**
 * Unmatch (S2-1): every push still queued between the two, either way (their match, messages, a flirt
 * or album request, one parked for quiet hours), plus the match pushes of [matchIds], is skipped with
 * the outbox's own `skipped` status. A row already claimed by the dispatcher (`processing`) can still go
 * out: that race is a few seconds wide and is accepted.
 */
private fun Connection.skipQueuedPushesBetween(
    viewerUserId: UUID,
    targetUserId: UUID,
    matchIds: List<UUID>,
    now: Instant,
) {
    prepareStatement(
        """
        UPDATE notification_outbox
        SET status = 'skipped',
            failed_at = ?,
            last_error = 'UNMATCHED',
            updated_at = ?
        WHERE status = 'pending'
          AND (
              (actor_user_id = ? AND recipient_user_id = ?)
              OR (actor_user_id = ? AND recipient_user_id = ?)
              OR (kind = 'match' AND subject_id = ANY(?::uuid[]))
          )
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(now))
        statement.setTimestamp(2, Timestamp.from(now))
        statement.setObject(3, viewerUserId)
        statement.setObject(4, targetUserId)
        statement.setObject(5, targetUserId)
        statement.setObject(6, viewerUserId)
        statement.setArray(7, createArrayOf("uuid", matchIds.toTypedArray()))
        statement.executeUpdate()
    }
}
