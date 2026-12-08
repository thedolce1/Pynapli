package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.swipe.SWIPE_PAIR_LOCK_NAMESPACE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/*
 * Psync couple group (P-8, founder decision F2; MESSAGING_SPEC "Psync couple group", PSYNC_SPEC "Chat
 * Rules"). A Psync together match (a `psync_session_matches` together row: both partners liked the target
 * in a session together and the target answered as together-open, or answered the couple's card) opens ONE
 * group conversation holding the two partners and the target, instead of two 1:1 swipe conversations. The
 * together match is the consent, so this is the one place people start in a group without an invite.
 *
 *  - `conversations`: kind 'group', origin 'psync', created_by the target; three `conversation_participants`
 *    rows (active, nobody invited); no `direct_conversations` row. `psync_match_conversations` (V164) names
 *    the trio, unique per (couple, target): the same trio matching together again reuses the group.
 *  - Visible and usable for a viewer only while the target AND at least one partner are still active
 *    participants ([PSYNC_GROUP_ALIVE_CLAUSE]): a target who unmatched both partners, or a target left
 *    alone, leaves no dead group behind for anyone.
 *  - Listed for each of the three while empty, as a matched direct pair's conversation is
 *    ([PSYNC_GROUP_FOR_VIEWER_CLAUSE]), and ONE new-matches rail item per person
 *    (`psync_group_rail_acknowledgements`, V164), cleared for all three by the first visible message.
 */

/**
 * The psync-group visibility rule, correlated on `c` (no binds): any conversation that is not a Psync couple
 * group, or one whose target and at least one partner are still active participants.
 */
internal const val PSYNC_GROUP_ALIVE_CLAUSE =
    """
    (
        c.origin <> 'psync'
        OR EXISTS (
            SELECT 1
            FROM psync_match_conversations pga
            JOIN conversation_participants pga_t
              ON pga_t.conversation_id = pga.conversation_id
             AND pga_t.user_id = pga.target_user_id
             AND pga_t.left_at IS NULL
             AND pga_t.invitation_status = 'active'
            WHERE pga.conversation_id = c.id
              AND EXISTS (
                  SELECT 1
                  FROM conversation_participants pga_p
                  WHERE pga_p.conversation_id = pga.conversation_id
                    AND pga_p.user_id IN (pga.partner_low_user_id, pga.partner_high_user_id)
                    AND pga_p.left_at IS NULL
                    AND pga_p.invitation_status = 'active'
              )
        )
    )
    """

/**
 * Inbox listing clause for one viewer (`v.viewer`, `v.token`; correlated on `c`): a Psync couple group is
 * listed for each of its people even while it has no messages, while the viewer still has a match with a
 * counterpart in it (a partner with the target; the target with either partner) who is an active
 * participant. Like [MATCHED_DIRECT_CONVERSATION_FOR_VIEWER_CLAUSE], a match with someone hiding from the
 * viewer ("Hide from people you know"), or made while they were hiding, never lists it on its own.
 */
internal const val PSYNC_GROUP_FOR_VIEWER_CLAUSE =
    """
    EXISTS (
        SELECT 1
        FROM psync_match_conversations pgl
        CROSS JOIN LATERAL (
            VALUES (pgl.target_user_id), (pgl.partner_low_user_id), (pgl.partner_high_user_id)
        ) AS pgl_other(user_id)
        JOIN conversation_participants pgl_cp
          ON pgl_cp.conversation_id = pgl.conversation_id
         AND pgl_cp.user_id = pgl_other.user_id
         AND pgl_cp.left_at IS NULL
         AND pgl_cp.invitation_status = 'active'
        JOIN matches pgl_mt
          ON pgl_mt.user_a = LEAST(v.viewer, pgl_other.user_id)
         AND pgl_mt.user_b = GREATEST(v.viewer, pgl_other.user_id)
        WHERE pgl.conversation_id = c.id
          AND pgl_other.user_id <> v.viewer
          AND (v.viewer = pgl.target_user_id OR pgl_other.user_id = pgl.target_user_id)
          AND NOT EXISTS (
              SELECT 1 FROM contact_blocks cb_pgl
              WHERE cb_pgl.target_token = v.token
                AND cb_pgl.blocker_user_id = pgl_other.user_id
                AND (cb_pgl.released_at IS NULL OR pgl_mt.created_at < cb_pgl.released_at)
          )
    )
    """

/** The trio of a together match: the couple (low/high by uuid order) and the target, and the session. */
internal data class PsyncGroupTrio(
    val sessionId: UUID,
    val partnerLowUserId: UUID,
    val partnerHighUserId: UUID,
    val targetUserId: UUID,
) {
    val partners: List<UUID> get() = listOf(partnerLowUserId, partnerHighUserId)
    val people: List<UUID> get() = listOf(partnerLowUserId, partnerHighUserId, targetUserId)
}

/** What [openPsyncGroupConversation] did for one match side effect. */
sealed interface PsyncGroupOpening {
    /** The pair is not part of a recorded together match: open the ordinary 1:1. */
    data object NotTogether : PsyncGroupOpening

    /** The group exists (made now or earlier) and holds both people of the pair as active participants. */
    data class Opened(
        val conversationId: UUID,
        val created: Boolean,
        val participantUserIds: List<UUID>,
    ) : PsyncGroupOpening

    /**
     * The group could not be made (a block, unmatch, contact hide, a missing match or an account that is not
     * in good standing), or the existing group no longer holds this pair: each of [livePairs] (a pair of the
     * trio whose match still exists) gets the ordinary 1:1 through MatchConversationOpener instead.
     */
    data class Refused(
        val livePairs: List<Pair<UUID, UUID>>,
    ) : PsyncGroupOpening
}

/**
 * The together match [userA] and [userB] (one of them the target, the other a partner, in either order: on a
 * like-back the target is the actor) belong to, from `psync_session_matches` and the session's two
 * participants as recorded at match time. Null for any other match, including an ordinary Psync match (not
 * together-open, or the pair not shown: no together row). Never keyed on a side effect's `pairSessionId`,
 * which also marks ordinary Psync matches (it is the push-dedupe key). The earliest together row wins.
 */
internal fun Connection.findPsyncTogetherTrio(
    userA: UUID,
    userB: UUID,
): PsyncGroupTrio? =
    prepareStatement(
        """
        SELECT pm.session_id,
               pm.target_user_id,
               LEAST(me.user_id, other.user_id) AS partner_low,
               GREATEST(me.user_id, other.user_id) AS partner_high
        FROM psync_session_matches pm
        JOIN psync_session_participants me
          ON me.session_id = pm.session_id
         AND me.user_id = CASE WHEN pm.target_user_id = ?::uuid THEN ?::uuid ELSE ?::uuid END
        JOIN psync_session_participants other
          ON other.session_id = pm.session_id
         AND other.user_id <> me.user_id
        WHERE pm.kind = 'together'
          AND pm.target_user_id IN (?::uuid, ?::uuid)
          AND me.user_id <> pm.target_user_id
          AND other.user_id <> pm.target_user_id
        ORDER BY pm.created_at ASC, pm.id ASC
        LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userA)
        statement.setObject(2, userB)
        statement.setObject(3, userA)
        statement.setObject(4, userA)
        statement.setObject(5, userB)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                PsyncGroupTrio(
                    sessionId = rs.getObject("session_id", UUID::class.java),
                    partnerLowUserId = rs.getObject("partner_low", UUID::class.java),
                    partnerHighUserId = rs.getObject("partner_high", UUID::class.java),
                    targetUserId = rs.getObject("target_user_id", UUID::class.java),
                )
            }
        }
    }

/** The trio's group, if one was made. */
internal fun Connection.findPsyncGroupConversationId(trio: PsyncGroupTrio): UUID? =
    prepareStatement(
        """
        SELECT conversation_id FROM psync_match_conversations
        WHERE partner_low_user_id = ? AND partner_high_user_id = ? AND target_user_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, trio.partnerLowUserId)
        statement.setObject(2, trio.partnerHighUserId)
        statement.setObject(3, trio.targetUserId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
    }

/** The psync group row of [conversationId], if it is one. */
internal fun Connection.findPsyncGroupTrioOf(conversationId: UUID): PsyncGroupTrio? =
    prepareStatement(
        """
        SELECT session_id, partner_low_user_id, partner_high_user_id, target_user_id
        FROM psync_match_conversations
        WHERE conversation_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                PsyncGroupTrio(
                    // Null only if the session row was ever deleted; nothing reads it then.
                    sessionId = rs.getObject("session_id", UUID::class.java) ?: conversationId,
                    partnerLowUserId = rs.getObject("partner_low_user_id", UUID::class.java),
                    partnerHighUserId = rs.getObject("partner_high_user_id", UUID::class.java),
                    targetUserId = rs.getObject("target_user_id", UUID::class.java),
                )
            }
        }
    }

/** Whether [conversationId] passes [PSYNC_GROUP_ALIVE_CLAUSE] (true for anything that is not a psync group). */
internal fun Connection.psyncGroupAlive(conversationId: UUID): Boolean =
    prepareStatement(
        "SELECT $PSYNC_GROUP_ALIVE_CLAUSE FROM conversations c WHERE c.id = ?",
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

private fun Connection.activeParticipantIds(conversationId: UUID): Set<UUID> =
    prepareStatement(
        """
        SELECT user_id FROM conversation_participants
        WHERE conversation_id = ? AND left_at IS NULL AND invitation_status = 'active'
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/** The trio's (partner, target) pairs whose `matches` row still exists. */
private fun Connection.liveTrioPairs(trio: PsyncGroupTrio): List<Pair<UUID, UUID>> =
    trio.partners
        .filter { partner -> matchExists(partner, trio.targetUserId) }
        .map { partner -> partner to trio.targetUserId }

private fun Connection.matchExists(
    a: UUID,
    b: UUID,
): Boolean =
    prepareStatement(
        "SELECT EXISTS (SELECT 1 FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid))",
    ).use { statement ->
        statement.setObject(1, a)
        statement.setObject(2, b)
        statement.setObject(3, a)
        statement.setObject(4, b)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * The creation gates, read inside the creating transaction under both Swipe pair locks (partner-target): both
 * matches still exist; no block either way between any two of the three; no unmatch between the target and
 * either partner; no "Hide from people you know" between the target and either partner, either way (active
 * rows); all three accounts active, not deleted, with a visible profile (the swipe-origin conversation rule)
 * and outside the quarantine / terminate risk tiers.
 */
private fun Connection.psyncGroupGatesHold(
    trio: PsyncGroupTrio,
    tokens: ContactBlockTokens,
): Boolean {
    if (trio.partners.any { partner -> !matchExists(partner, trio.targetUserId) }) return false
    val people = trio.people
    val target = trio.targetUserId
    // Each pair (hider, viewer token): the target hiding from a partner, and a partner hiding from the target.
    val hides = trio.partners.flatMap { partner -> listOf(target to tokens.targetToken(partner), partner to tokens.targetToken(target)) }
    return prepareStatement(
        """
        SELECT
            NOT EXISTS (
                SELECT 1 FROM user_blocks ub
                WHERE ub.blocker_user_id = ANY(?::uuid[])
                  AND ub.blocked_user_id = ANY(?::uuid[])
                  AND ub.blocker_user_id <> ub.blocked_user_id
            )
            AND NOT EXISTS (
                SELECT 1 FROM swipe_unmatches su
                WHERE (su.user_a = LEAST(?::uuid, ?::uuid) AND su.user_b = GREATEST(?::uuid, ?::uuid))
                   OR (su.user_a = LEAST(?::uuid, ?::uuid) AND su.user_b = GREATEST(?::uuid, ?::uuid))
            )
            AND NOT EXISTS (
                SELECT 1 FROM contact_blocks cb
                WHERE cb.released_at IS NULL
                  AND (
                      (cb.blocker_user_id = ? AND cb.target_token = ?)
                      OR (cb.blocker_user_id = ? AND cb.target_token = ?)
                      OR (cb.blocker_user_id = ? AND cb.target_token = ?)
                      OR (cb.blocker_user_id = ? AND cb.target_token = ?)
                  )
            )
            AND (
                SELECT COUNT(*)
                FROM users u
                JOIN profiles p ON p.user_id = u.id
                LEFT JOIN account_risk_states r ON r.user_id = u.id
                WHERE u.id = ANY(?::uuid[])
                  AND u.status = 'active'
                  AND u.deleted_at IS NULL
                  AND p.visibility_status = 'visible'
                  AND COALESCE(r.tier, 'clean') NOT IN ('quarantine', 'terminate')
            ) = 3
        """.trimIndent(),
    ).use { statement ->
        val peopleArray = createArrayOf("uuid", people.toTypedArray())
        statement.setArray(1, peopleArray)
        statement.setArray(2, peopleArray)
        statement.setObject(3, trio.partnerLowUserId)
        statement.setObject(4, target)
        statement.setObject(5, trio.partnerLowUserId)
        statement.setObject(6, target)
        statement.setObject(7, trio.partnerHighUserId)
        statement.setObject(8, target)
        statement.setObject(9, trio.partnerHighUserId)
        statement.setObject(10, target)
        var index = 11
        for ((hider, token) in hides) {
            statement.setObject(index++, hider)
            statement.setString(index++, token)
        }
        statement.setArray(index, peopleArray)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
}

private fun Connection.insertPsyncGroup(
    conversationId: UUID,
    trio: PsyncGroupTrio,
) {
    prepareStatement(
        """
        INSERT INTO conversations (id, kind, origin, created_by_user_id)
        VALUES (?, 'group', 'psync', ?)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, trio.targetUserId)
        statement.executeUpdate()
    }
    prepareStatement(
        """
        INSERT INTO psync_match_conversations
            (conversation_id, partner_low_user_id, partner_high_user_id, target_user_id, session_id)
        VALUES (?, ?, ?, ?, ?)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, trio.partnerLowUserId)
        statement.setObject(3, trio.partnerHighUserId)
        statement.setObject(4, trio.targetUserId)
        statement.setObject(5, trio.sessionId)
        statement.executeUpdate()
    }
    // Nobody was invited: all three are active members from the start (the together match is the consent).
    prepareStatement(
        """
        INSERT INTO conversation_participants (conversation_id, user_id)
        VALUES (?, ?), (?, ?), (?, ?)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, trio.targetUserId)
        statement.setObject(3, conversationId)
        statement.setObject(4, trio.partnerLowUserId)
        statement.setObject(5, conversationId)
        statement.setObject(6, trio.partnerHighUserId)
        statement.executeUpdate()
    }
}

/**
 * Get-or-create the Psync couple group for the match between [userA] and [userB]. Idempotent, and the same
 * whichever of a together match's two MATCH side effects arrives first, or if only one ever does (a
 * like-back or the R2 mirror announces only a partner newly matched). Runs under both Swipe pair locks of
 * the trio (sorted, as every like, match and unmatch takes them), so the two effects and an unmatch of either
 * pair are serialised, and the gates read here can't change before the commit.
 *
 * An existing group is reused as it is: a participant who left is never brought back. When it no longer
 * holds this pair as active participants, the pair falls back to its 1:1 ([PsyncGroupOpening.Refused]).
 */
internal suspend fun DataSource.openPsyncGroupConversation(
    userA: UUID,
    userB: UUID,
    tokens: ContactBlockTokens,
    conversationIdFactory: () -> UUID = UUID::randomUUID,
): PsyncGroupOpening =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction<PsyncGroupOpening> {
                val trio = findPsyncTogetherTrio(userA, userB) ?: return@inTransaction PsyncGroupOpening.NotTogether
                lockPairsForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, trio.partners.map { it to trio.targetUserId })
                val existing = findPsyncGroupConversationId(trio)
                if (existing != null) {
                    val active = activeParticipantIds(existing)
                    return@inTransaction if (userA in active && userB in active) {
                        PsyncGroupOpening.Opened(existing, created = false, participantUserIds = trio.people)
                    } else {
                        PsyncGroupOpening.Refused(listOf(userA to userB).filter { (a, b) -> matchExists(a, b) })
                    }
                }
                if (!psyncGroupGatesHold(trio, tokens)) {
                    return@inTransaction PsyncGroupOpening.Refused(liveTrioPairs(trio))
                }
                val conversationId = conversationIdFactory()
                insertPsyncGroup(conversationId, trio)
                PsyncGroupOpening.Opened(conversationId, created = true, participantUserIds = trio.people)
            }
        }
    }

/**
 * The viewer's new-matches rail item for a Psync couple group: the viewer still has a match with an active
 * counterpart in it, has no `rail_cleared` acknowledgement for the group, and nothing the viewer can see has
 * been posted in it. One item per person (the target has two matches in it, one item). Hidden-from rule as
 * for a direct match: never with a counterpart hiding from the viewer, nor a match made while they hid.
 */
internal fun Connection.loadPsyncGroupNewMatch(
    userId: UUID,
    conversationId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): Boolean =
    prepareStatement(
        """
        WITH v AS (SELECT ?::uuid AS viewer, ?::text AS token)
        SELECT EXISTS (
            SELECT 1
            FROM conversations c
            CROSS JOIN v
            WHERE c.id = ?
              AND $PSYNC_GROUP_FOR_VIEWER_CLAUSE
              AND NOT EXISTS (
                  SELECT 1 FROM psync_group_rail_acknowledgements ack
                  WHERE ack.conversation_id = c.id
                    AND ack.user_id = v.viewer
                    AND ack.rail_cleared
              )
              AND NOT EXISTS (
                  SELECT 1 FROM messages msg
                  WHERE msg.conversation_id = c.id
                    AND (
                        (msg.deleted_at IS NOT NULL AND msg.moderation_status = 'visible')
                        OR (
                            msg.deleted_at IS NULL
                            AND (
                                msg.moderation_status = 'visible'
                                OR (msg.moderation_status = 'held' AND msg.sender_user_id = v.viewer)
                            )
                        )
                    )
              )
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, viewerContactToken)
        statement.setObject(3, conversationId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * Who the conversation's Unmatch names for the viewer in a Psync couple group: a partner viewer's match
 * counterpart is the target; the target's is one of the partners still matched with them (the Unmatch
 * call with the conversation's id ends both). Null when the viewer has no match left in the group.
 */
internal fun Connection.loadPsyncGroupMatchedUserId(
    userId: UUID,
    trio: PsyncGroupTrio,
): UUID? {
    val counterparts = if (userId == trio.targetUserId) trio.partners else listOf(trio.targetUserId).takeIf { userId in trio.partners }.orEmpty()
    return counterparts.firstOrNull { other -> matchExists(userId, other) }
}

/**
 * Opening a Psync couple group (the read mark): as for a direct match, a group that already has messages the
 * viewer can see leaves the viewer's rail for good; an empty one is recorded but stays. No-op for anything
 * that is not a psync group or a viewer outside the trio.
 */
internal fun Connection.acknowledgePsyncGroupInInbox(
    userId: UUID,
    conversationId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO psync_group_rail_acknowledgements (conversation_id, user_id, rail_cleared)
        SELECT pg.conversation_id,
               ?,
               EXISTS (
                   SELECT 1 FROM messages msg
                   WHERE msg.conversation_id = pg.conversation_id
                     AND (
                         (msg.deleted_at IS NOT NULL AND msg.moderation_status = 'visible')
                         OR (
                             msg.deleted_at IS NULL
                             AND (
                                 msg.moderation_status = 'visible'
                                 OR (msg.moderation_status = 'held' AND msg.sender_user_id = ?)
                             )
                         )
                     )
               )
        FROM psync_match_conversations pg
        WHERE pg.conversation_id = ?
          AND ?::uuid IN (pg.partner_low_user_id, pg.partner_high_user_id, pg.target_user_id)
        ON CONFLICT (conversation_id, user_id) DO UPDATE
        SET rail_cleared = psync_group_rail_acknowledgements.rail_cleared OR EXCLUDED.rail_cleared
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.setObject(3, conversationId)
        statement.setObject(4, userId)
        statement.executeUpdate()
    }
}

/**
 * A message became visible in [conversationId]: if it is a Psync couple group, its rail item leaves all three
 * people's rails for good, in the message's own transaction (stored, so a purge never brings it back).
 */
internal fun Connection.consumePsyncGroupInInbox(conversationId: UUID) {
    prepareStatement(
        """
        INSERT INTO psync_group_rail_acknowledgements (conversation_id, user_id, rail_cleared)
        SELECT pg.conversation_id, person.user_id, true
        FROM psync_match_conversations pg
        CROSS JOIN LATERAL (
            VALUES (pg.partner_low_user_id), (pg.partner_high_user_id), (pg.target_user_id)
        ) AS person(user_id)
        WHERE pg.conversation_id = ?
        ON CONFLICT (conversation_id, user_id) DO UPDATE
        SET rail_cleared = true
        WHERE NOT psync_group_rail_acknowledgements.rail_cleared
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeUpdate()
    }
}

/**
 * The live Psync couple group of the together match between [viewerUserId] and [otherUserId], when the viewer
 * is an active participant of it: what the match moment, the recap and Activity open instead of a 1:1.
 */
internal fun Connection.findPsyncGroupFor(
    viewerUserId: UUID,
    otherUserId: UUID,
): UUID? {
    val trio = findPsyncTogetherTrio(viewerUserId, otherUserId) ?: return null
    val conversationId = findPsyncGroupConversationId(trio) ?: return null
    if (viewerUserId !in activeParticipantIds(conversationId)) return null
    return conversationId.takeIf { psyncGroupAlive(it) }
}
