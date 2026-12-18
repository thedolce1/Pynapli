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
 *    (`psync_group_rail_acknowledgements`, V164), cleared for each person by the first message they can see
 *    (never by one from someone hiding from them; [consumePsyncGroupInInbox]).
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
 * which also marks ordinary Psync matches (it is the push-dedupe key).
 *
 * Several together rows can name the pair (the same couple again in a later session, or a partner who relinked
 * with someone else and matched the same target together again). The newest wins, so a match effect opens the
 * group of the together match that just happened. With [preferLiveGroupOf] (a viewer's lookup), a trio whose
 * live group that viewer is an active participant of comes first, newest first, so a viewer is never sent to
 * a stale trio's group while they are in a current one.
 */
internal fun Connection.findPsyncTogetherTrio(
    userA: UUID,
    userB: UUID,
    preferLiveGroupOf: UUID? = null,
): PsyncGroupTrio? {
    val preferLive =
        if (preferLiveGroupOf == null) {
            ""
        } else {
            """
            EXISTS (
                SELECT 1
                FROM psync_match_conversations pgx
                JOIN conversations c ON c.id = pgx.conversation_id
                JOIN conversation_participants pgx_me
                  ON pgx_me.conversation_id = pgx.conversation_id
                 AND pgx_me.user_id = ?::uuid
                 AND pgx_me.left_at IS NULL
                 AND pgx_me.invitation_status = 'active'
                WHERE pgx.partner_low_user_id = LEAST(me.user_id, other.user_id)
                  AND pgx.partner_high_user_id = GREATEST(me.user_id, other.user_id)
                  AND pgx.target_user_id = pm.target_user_id
                  AND $PSYNC_GROUP_ALIVE_CLAUSE
            ) DESC,
            """
        }
    return prepareStatement(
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
        ORDER BY $preferLive pm.created_at DESC, pm.id DESC
        LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userA)
        statement.setObject(2, userB)
        statement.setObject(3, userA)
        statement.setObject(4, userA)
        statement.setObject(5, userB)
        if (preferLiveGroupOf != null) statement.setObject(6, preferLiveGroupOf)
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

/** MC-8 (M18): the psync group rows of [conversationIds] (those that are one), in one query. */
internal fun Connection.findPsyncGroupTriosOf(conversationIds: Collection<UUID>): Map<UUID, PsyncGroupTrio> =
    prepareStatement(
        """
        SELECT conversation_id, session_id, partner_low_user_id, partner_high_user_id, target_user_id
        FROM psync_match_conversations
        WHERE conversation_id = ANY(?)
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, uuidArray(conversationIds))
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val conversationId = rs.getObject("conversation_id", UUID::class.java)
                    put(
                        conversationId,
                        PsyncGroupTrio(
                            // Null only if the session row was ever deleted; nothing reads it then.
                            sessionId = rs.getObject("session_id", UUID::class.java) ?: conversationId,
                            partnerLowUserId = rs.getObject("partner_low_user_id", UUID::class.java),
                            partnerHighUserId = rs.getObject("partner_high_user_id", UUID::class.java),
                            targetUserId = rs.getObject("target_user_id", UUID::class.java),
                        ),
                    )
                }
            }
        }
    }

/** MC-8 (M18): which of [conversationIds] pass [PSYNC_GROUP_ALIVE_CLAUSE], in one query. */
internal fun Connection.psyncGroupsAlive(conversationIds: Collection<UUID>): Set<UUID> =
    prepareStatement(
        "SELECT c.id FROM conversations c WHERE c.id = ANY(?) AND $PSYNC_GROUP_ALIVE_CLAUSE",
    ).use { statement ->
        statement.setArray(1, uuidArray(conversationIds))
        statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/** MC-8 (M18): the active participants (not left, not merely invited) of each of [conversationIds], in one query. */
private fun Connection.activeParticipantIdsOf(conversationIds: Collection<UUID>): Map<UUID, Set<UUID>> =
    prepareStatement(
        """
        SELECT conversation_id, user_id FROM conversation_participants
        WHERE conversation_id = ANY(?) AND left_at IS NULL AND invitation_status = 'active'
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, uuidArray(conversationIds))
        statement.executeQuery().use { rs ->
            val byConversation = mutableMapOf<UUID, MutableSet<UUID>>()
            while (rs.next()) {
                byConversation
                    .getOrPut(rs.getObject("conversation_id", UUID::class.java)) { mutableSetOf() }
                    .add(rs.getObject("user_id", UUID::class.java))
            }
            byConversation
        }
    }

/** MC-8 (M18): which of [others] [userId] has a match with, in one query. */
private fun Connection.matchedAmong(
    userId: UUID,
    others: Collection<UUID>,
): Set<UUID> =
    prepareStatement(
        """
        SELECT o.other_id
        FROM unnest(?::uuid[]) AS o(other_id)
        WHERE EXISTS (
            SELECT 1 FROM matches
            WHERE user_a = LEAST(?::uuid, o.other_id) AND user_b = GREATEST(?::uuid, o.other_id)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, uuidArray(others))
        statement.setObject(2, userId)
        statement.setObject(3, userId)
        statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/** The conversation's active participants (not left, not merely invited). */
internal fun Connection.activeParticipantIds(conversationId: UUID): Set<UUID> =
    prepareStatement(
        """
        SELECT user_id FROM conversation_participants
        WHERE conversation_id = ? AND left_at IS NULL AND invitation_status = 'active'
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/**
 * The couple are still actively linked to each other (either direction of `user_profile_links`), checked by
 * their user ids rather than the session's `partner_link_id`, so a couple who unlinked and relinked still
 * counts as linked. The same rule as the R2 mirror's `psyncSessionLinkActive`.
 */
private fun Connection.coupleActivelyLinked(trio: PsyncGroupTrio): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM user_profile_links upl
            WHERE upl.status = 'active'
              AND upl.unlinked_at IS NULL
              AND (
                  (upl.user_id = ? AND upl.linked_user_id = ?)
                  OR (upl.user_id = ? AND upl.linked_user_id = ?)
              )
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, trio.partnerLowUserId)
        statement.setObject(2, trio.partnerHighUserId)
        statement.setObject(3, trio.partnerHighUserId)
        statement.setObject(4, trio.partnerLowUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * The group's creation is still owed: a MATCH side effect of one of the trio's pairs is still undelivered
 * (`match_side_effect_outbox`), and no pair of the trio has a 1:1 yet. Once every such effect was delivered,
 * the delivery already decided between the group and the 1:1s, and a later lookup must never re-decide it (the
 * gates are not stable over time). The 1:1 check covers a fallback delivery that opened the 1:1s and then
 * failed a later step (the push write), leaving its row undelivered, and a row the drainer gave up on after
 * opening them; a Grid 1:1 the pair already had also makes the lookup wait for the delivery (the client's
 * fallback then reuses that 1:1, minting nothing).
 */
private fun Connection.psyncGroupDeliveryPending(trio: PsyncGroupTrio): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM match_side_effect_outbox o
            JOIN matches m ON m.id = o.match_id
            WHERE o.kind = 'match'
              AND o.delivered_at IS NULL
              AND (
                  (m.user_a = LEAST(?::uuid, ?::uuid) AND m.user_b = GREATEST(?::uuid, ?::uuid))
                  OR (m.user_a = LEAST(?::uuid, ?::uuid) AND m.user_b = GREATEST(?::uuid, ?::uuid))
              )
        )
        AND NOT EXISTS (
            SELECT 1
            FROM direct_conversations dc
            WHERE (LEAST(dc.user_a_id, dc.user_b_id) = LEAST(?::uuid, ?::uuid)
                   AND GREATEST(dc.user_a_id, dc.user_b_id) = GREATEST(?::uuid, ?::uuid))
               OR (LEAST(dc.user_a_id, dc.user_b_id) = LEAST(?::uuid, ?::uuid)
                   AND GREATEST(dc.user_a_id, dc.user_b_id) = GREATEST(?::uuid, ?::uuid))
        )
        """.trimIndent(),
    ).use { statement ->
        var index = 1
        repeat(2) {
            for (partner in trio.partners) {
                statement.setObject(index++, partner)
                statement.setObject(index++, trio.targetUserId)
                statement.setObject(index++, partner)
                statement.setObject(index++, trio.targetUserId)
            }
        }
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * Read-only pre-check for a viewer's lookup ([findPsyncGroupFor]): the newest together match of [userA] and
 * [userB] has no group yet while one of its MATCH effects is still undelivered, so the lookup should run the
 * (idempotent, locked) opener before it reads. The opener checks the same again under the pair locks.
 */
internal fun Connection.psyncGroupCreationPending(
    userA: UUID,
    userB: UUID,
): Boolean {
    val trio = findPsyncTogetherTrio(userA, userB) ?: return false
    if (findPsyncGroupConversationId(trio) != null) return false
    return psyncGroupDeliveryPending(trio)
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
 * rows); the couple still actively linked to each other (a couple who unlinked before delivery gets the
 * 1:1s; a group made earlier stays after a later unlink); all three accounts active, not deleted, with a
 * visible profile (the swipe-origin conversation rule) and outside the quarantine / terminate risk tiers.
 */
private fun Connection.psyncGroupGatesHold(
    trio: PsyncGroupTrio,
    tokens: ContactBlockTokens,
): Boolean {
    if (trio.partners.any { partner -> !matchExists(partner, trio.targetUserId) }) return false
    if (!coupleActivelyLinked(trio)) return false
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
 *
 * [onlyIfDeliveryPending] (a viewer's lookup, not a delivery): create only while one of the trio's MATCH
 * effects is still undelivered, read under the locks. Once delivery decided (group or 1:1s), a lookup never
 * makes a group beside 1:1s the delivery already opened; it answers `Refused(emptyList())` and opens nothing.
 */
internal suspend fun DataSource.openPsyncGroupConversation(
    userA: UUID,
    userB: UUID,
    tokens: ContactBlockTokens,
    conversationIdFactory: () -> UUID = UUID::randomUUID,
    onlyIfDeliveryPending: Boolean = false,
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
                if (onlyIfDeliveryPending && !psyncGroupDeliveryPending(trio)) {
                    return@inTransaction PsyncGroupOpening.Refused(emptyList())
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
 * "Hide from people you know" for messages of `msg` and one viewer (`v.token`): sent by someone hiding from the
 * viewer (or sent while they hid). The inbox listing's rule (JdbcMessagingConversationLookupSql
 * HIDDEN_SENDER_OF_HM): such a message is not shown to the viewer, so it never counts as "posted" for them.
 */
private const val PSYNC_GROUP_HIDDEN_SENDER_OF_MSG =
    "EXISTS (SELECT 1 FROM contact_blocks cb_msg WHERE cb_msg.target_token = v.token " +
        "AND cb_msg.blocker_user_id = msg.sender_user_id " +
        "AND (cb_msg.released_at IS NULL OR msg.created_at < cb_msg.released_at))"

/**
 * The viewer's new-matches rail item for a Psync couple group: the viewer still has a match with an active
 * counterpart in it, has no `rail_cleared` acknowledgement for the group, and nothing the viewer can see has
 * been posted in it (a message from someone hiding from the viewer doesn't count). One item per person (the
 * target has two matches in it, one item). Hidden-from rule as for a direct match: never with a counterpart
 * hiding from the viewer, nor a match made while they hid. MC-8 (M18): the groups of [conversationIds] that are
 * such an item, in one query.
 */
internal fun Connection.loadPsyncGroupNewMatchIds(
    userId: UUID,
    conversationIds: Collection<UUID>,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): Set<UUID> =
    prepareStatement(
        """
        WITH v AS (SELECT ?::uuid AS viewer, ?::text AS token)
        SELECT c.id
        FROM conversations c
        CROSS JOIN v
        WHERE c.id = ANY(?)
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
                AND NOT $PSYNC_GROUP_HIDDEN_SENDER_OF_MSG
          )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, viewerContactToken)
        statement.setArray(3, uuidArray(conversationIds))
        statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/** What the conversation's Unmatch does for one viewer in a Psync couple group. */
internal data class PsyncGroupUnmatchTarget(
    // Who the Unmatch names (ConversationDto.matchedUserId); null when the viewer has no match left in it.
    val matchedUserId: UUID?,
    // The Unmatch with the conversation's id ends more than one match (the target, both partners still in it).
    val endsBothMatches: Boolean,
)

/**
 * The viewer's match counterparts in a Psync couple group: only people who are still ACTIVE participants of
 * it and still matched with the viewer (a partner who left the group is never named, and the target's Unmatch
 * never ends a match with them). A partner viewer's counterpart is the target; the target's are the partners.
 */
internal fun Connection.psyncGroupUnmatchCounterparts(
    userId: UUID,
    conversationId: UUID,
    trio: PsyncGroupTrio,
): List<UUID> {
    val candidates = psyncGroupUnmatchCandidates(userId, trio)
    if (candidates.isEmpty()) return emptyList()
    val active = activeParticipantIds(conversationId)
    return psyncGroupUnmatchCounterpartsFrom(userId, candidates, active) { other -> matchExists(userId, other) }
}

/** Who [userId] could be matched with in [trio]'s group: a partner's counterpart is the target, the target's the partners. */
private fun psyncGroupUnmatchCandidates(
    userId: UUID,
    trio: PsyncGroupTrio,
): List<UUID> =
    when (userId) {
        trio.targetUserId -> trio.partners
        in trio.partners -> listOf(trio.targetUserId)
        else -> emptyList()
    }

/** The rule of [psyncGroupUnmatchCounterparts] over loaded facts: the viewer and each counterpart active, still matched. */
private inline fun psyncGroupUnmatchCounterpartsFrom(
    userId: UUID,
    candidates: List<UUID>,
    active: Set<UUID>,
    matched: (UUID) -> Boolean,
): List<UUID> {
    if (userId !in active) return emptyList()
    return candidates.filter { other -> other in active && matched(other) }
}

/**
 * Who the conversation's Unmatch names for the viewer in each Psync couple group of [trios] (by conversation id),
 * and whether it ends both of the target's matches ([psyncGroupUnmatchCounterparts]). With both partners still in
 * it, the target's Unmatch ends both (the client says so and names nobody); with one left, it names and ends that
 * one only. MC-8 (M18): two queries for any number of groups.
 */
internal fun Connection.loadPsyncGroupUnmatchTargets(
    userId: UUID,
    trios: Map<UUID, PsyncGroupTrio>,
): Map<UUID, PsyncGroupUnmatchTarget> {
    val candidates = trios.mapValues { (_, trio) -> psyncGroupUnmatchCandidates(userId, trio) }
    val withCandidates = candidates.filterValues { it.isNotEmpty() }.keys
    val active = if (withCandidates.isEmpty()) emptyMap() else activeParticipantIdsOf(withCandidates)
    val reachable = withCandidates.filter { userId in active[it].orEmpty() }.flatMap { candidates.getValue(it) }.toSet()
    val matched = if (reachable.isEmpty()) emptySet() else matchedAmong(userId, reachable)
    return trios.mapValues { (conversationId, trio) ->
        val counterparts =
            psyncGroupUnmatchCounterpartsFrom(userId, candidates.getValue(conversationId), active[conversationId].orEmpty()) {
                it in matched
            }
        PsyncGroupUnmatchTarget(
            matchedUserId = counterparts.firstOrNull(),
            endsBothMatches = userId == trio.targetUserId && counterparts.size > 1,
        )
    }
}

/**
 * Opening a Psync couple group (the read mark): as for a direct match, a group that already has messages the
 * viewer can see (never counting one from someone hiding from the viewer) leaves the viewer's rail for good;
 * an empty one is recorded but stays. No-op for anything that is not a psync group or a viewer outside the trio.
 */
internal fun Connection.acknowledgePsyncGroupInInbox(
    userId: UUID,
    conversationId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
) {
    prepareStatement(
        """
        WITH v AS (SELECT ?::uuid AS viewer, ?::text AS token)
        INSERT INTO psync_group_rail_acknowledgements (conversation_id, user_id, rail_cleared)
        SELECT pg.conversation_id,
               v.viewer,
               EXISTS (
                   SELECT 1 FROM messages msg
                   WHERE msg.conversation_id = pg.conversation_id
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
                     AND NOT $PSYNC_GROUP_HIDDEN_SENDER_OF_MSG
               )
        FROM psync_match_conversations pg
        CROSS JOIN v
        WHERE pg.conversation_id = ?
          AND v.viewer IN (pg.partner_low_user_id, pg.partner_high_user_id, pg.target_user_id)
        ON CONFLICT (conversation_id, user_id) DO UPDATE
        SET rail_cleared = psync_group_rail_acknowledgements.rail_cleared OR EXCLUDED.rail_cleared
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, viewerContactToken)
        statement.setObject(3, conversationId)
        statement.executeUpdate()
    }
}

/**
 * A message by [senderUserId] became visible in [conversationId]: if it is a Psync couple group, its rail item
 * leaves the three people's rails for good, in the message's own transaction (stored, so a purge never brings
 * it back). Someone the sender hides from ("Hide from people you know") never sees the message, so it must not
 * clear their item: contact-hide tokens are per viewer and can't be matched here, so while the sender has any
 * active hide rule only the sender's own item is cleared durably. The others' items then follow the
 * per-viewer check in [loadPsyncGroupNewMatchIds] (which leaves the hidden sender's messages out) and their own
 * read mark ([acknowledgePsyncGroupInInbox]).
 */
internal fun Connection.consumePsyncGroupInInbox(
    conversationId: UUID,
    senderUserId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO psync_group_rail_acknowledgements (conversation_id, user_id, rail_cleared)
        SELECT pg.conversation_id, person.user_id, true
        FROM psync_match_conversations pg
        CROSS JOIN LATERAL (
            VALUES (pg.partner_low_user_id), (pg.partner_high_user_id), (pg.target_user_id)
        ) AS person(user_id)
        WHERE pg.conversation_id = ?
          AND (
              person.user_id = ?
              OR NOT EXISTS (
                  SELECT 1 FROM contact_blocks cb_s
                  WHERE cb_s.blocker_user_id = ?
                    AND cb_s.released_at IS NULL
              )
          )
        ON CONFLICT (conversation_id, user_id) DO UPDATE
        SET rail_cleared = true
        WHERE NOT psync_group_rail_acknowledgements.rail_cleared
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, senderUserId)
        statement.setObject(3, senderUserId)
        statement.executeUpdate()
    }
}

/**
 * The live Psync couple group of the together match between [viewerUserId] and [otherUserId], when the viewer
 * is an active participant of it: what the match moment, the recap and Activity open instead of a 1:1. When
 * several trios name the pair, the newest live group the viewer is in wins ([findPsyncTogetherTrio]).
 */
internal fun Connection.findPsyncGroupFor(
    viewerUserId: UUID,
    otherUserId: UUID,
): UUID? {
    val trio = findPsyncTogetherTrio(viewerUserId, otherUserId, preferLiveGroupOf = viewerUserId) ?: return null
    val conversationId = findPsyncGroupConversationId(trio) ?: return null
    if (viewerUserId !in activeParticipantIds(conversationId)) return null
    return conversationId.takeIf { psyncGroupAlive(it) }
}
