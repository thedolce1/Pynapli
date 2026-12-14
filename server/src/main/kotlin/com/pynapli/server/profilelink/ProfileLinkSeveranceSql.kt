package com.pynapli.server.profilelink

import java.sql.Connection
import java.util.UUID

/**
 * Ending a partner link, the one path both "Unlink" and a block between linked partners take (SEC-7,
 * #3 #4 #5 #10). Must run inside a transaction ([com.pynapli.server.db.inTransaction]).
 *
 * Serialisation, so nothing couple-only survives an unlink:
 *  1. Both directed link rows are locked FOR UPDATE. Psync create, Tonight "together" propose/approve
 *     and partner chat-invite accept read the link FOR SHARE ([lockActiveLinkBetween],
 *     [lockActiveLinkById]) inside their own transactions, so they either finish first (and the
 *     cleanup below sees what they wrote) or wait and then find no active link.
 *  2. The link's live Psync sessions are locked FOR UPDATE, so a concurrent Start (which locks the
 *     session row) can't flip 'ready' to 'active' between the cancel and the end below.
 *  3. One statement, on a snapshot taken after both locks, ends everything tied to the link.
 *
 * Returns the former partner's id, or null when [userId] had no active link (or, with
 * [onlyWithPartnerUserId], no active link to that person): nothing is changed then.
 */
internal fun Connection.severActiveLink(
    userId: UUID,
    onlyWithPartnerUserId: UUID? = null,
): UUID? {
    check(!autoCommit) { "severActiveLink needs an open transaction" }
    val linkRows = lockActiveLinkRowsOf(userId)
    val partnerUserId =
        linkRows.firstOrNull { it.userId == userId }?.linkedUserId
            ?: linkRows.firstOrNull { it.linkedUserId == userId }?.userId
            ?: return null
    if (onlyWithPartnerUserId != null && partnerUserId != onlyWithPartnerUserId) return null
    val pairLinkIds = linkRows.filter { it.involves(userId, partnerUserId) }.map { it.id }
    lockLivePsyncSessionsOf(pairLinkIds)
    endLinkAndEverythingOnIt(userId, partnerUserId)
    return partnerUserId
}

/**
 * SEC-7 (#5, #10, #3): [userIdA] and [userIdB] hold an active link to each other, read FOR SHARE so an
 * unlink in flight ([severActiveLink]) is waited for. Must run inside a transaction.
 */
internal fun Connection.lockActiveLinkBetween(
    userIdA: UUID,
    userIdB: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT id
        FROM user_profile_links
        WHERE status = 'active'
          AND unlinked_at IS NULL
          AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
        ORDER BY id
        FOR SHARE
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userIdA)
        statement.setObject(2, userIdB)
        statement.setObject(3, userIdB)
        statement.setObject(4, userIdA)
        statement.executeQuery().use { rs -> rs.next() }
    }

/**
 * MC-2 (M14): one statement locks, FOR UPDATE and in id order, every active link row of [userId] (what
 * [severActiveLink] would lock) together with the active link between [userIdA] and [userIdB]; returns whether
 * that second link exists. Two transactions that each need both sets (two couples blocking each other with
 * "Also block {partner}") take them in the same order, so neither waits on a row the other already holds while
 * holding one it wants. Later [severActiveLink] / [lockActiveLinkBetween] calls in the same transaction find the
 * rows already held. Must run inside a transaction.
 */
internal fun Connection.lockActiveLinksOfAndBetween(
    userId: UUID,
    userIdA: UUID,
    userIdB: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT id, user_id, linked_user_id
        FROM user_profile_links
        WHERE status = 'active'
          AND unlinked_at IS NULL
          AND (
              user_id = ? OR linked_user_id = ?
              OR (user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?)
          )
        ORDER BY id
        FOR UPDATE
        """.trimIndent(),
    ).use { statement ->
        check(!autoCommit) { "lockActiveLinksOfAndBetween needs an open transaction" }
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.setObject(3, userIdA)
        statement.setObject(4, userIdB)
        statement.setObject(5, userIdB)
        statement.setObject(6, userIdA)
        statement.executeQuery().use { rs ->
            var linked = false
            while (rs.next()) {
                val rowUser = rs.getObject("user_id", UUID::class.java)
                val rowLinked = rs.getObject("linked_user_id", UUID::class.java)
                if ((rowUser == userIdA && rowLinked == userIdB) || (rowUser == userIdB && rowLinked == userIdA)) linked = true
            }
            linked
        }
    }

/** SEC-7 (#5): the link row [linkId] is still active, read FOR SHARE (see [lockActiveLinkBetween]). */
internal fun Connection.lockActiveLinkById(linkId: UUID): Boolean =
    prepareStatement(
        """
        SELECT id
        FROM user_profile_links
        WHERE id = ?
          AND status = 'active'
          AND unlinked_at IS NULL
        FOR SHARE
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, linkId)
        statement.executeQuery().use { rs -> rs.next() }
    }

/**
 * SEC-7 (#8): a block either way ends every pending partner-link invite between the pair, as a system
 * decline (no re-invite wait is recorded: a block already stops invites). Must run in the block's
 * transaction.
 */
internal fun Connection.endPendingLinkInvitesBetween(
    userIdA: UUID,
    userIdB: UUID,
) {
    prepareStatement(
        """
        UPDATE user_profile_links
        SET status = 'declined',
            declined_by_user_id = NULL,
            updated_at = now()
        WHERE status = 'pending'
          AND unlinked_at IS NULL
          AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userIdA)
        statement.setObject(2, userIdB)
        statement.setObject(3, userIdB)
        statement.setObject(4, userIdA)
        statement.executeUpdate()
    }
}

/**
 * MC-2 (M14): locks, without changing them, the pending link invites between [userIdA] and [userIdB], in id
 * order. A flagged block takes these before its link locks, so a plain block by the partner (which ends those
 * invites first, then locks its own links) can't wait on it from the other side (40P01).
 */
internal fun Connection.lockPendingLinkInvitesBetween(
    userIdA: UUID,
    userIdB: UUID,
) {
    prepareStatement(
        """
        SELECT id FROM user_profile_links
        WHERE status = 'pending'
          AND unlinked_at IS NULL
          AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
        ORDER BY id
        FOR UPDATE
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userIdA)
        statement.setObject(2, userIdB)
        statement.setObject(3, userIdB)
        statement.setObject(4, userIdA)
        statement.executeQuery().use { rows -> while (rows.next()) Unit }
    }
}

private data class LockedLinkRow(
    val id: UUID,
    val userId: UUID,
    val linkedUserId: UUID,
) {
    fun involves(
        a: UUID,
        b: UUID,
    ): Boolean = (userId == a && linkedUserId == b) || (userId == b && linkedUserId == a)
}

private fun Connection.lockActiveLinkRowsOf(userId: UUID): List<LockedLinkRow> =
    prepareStatement(
        """
        SELECT id, user_id, linked_user_id
        FROM user_profile_links
        WHERE status = 'active'
          AND unlinked_at IS NULL
          AND (user_id = ? OR linked_user_id = ?)
        ORDER BY id
        FOR UPDATE
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        LockedLinkRow(
                            id = rs.getObject("id", UUID::class.java),
                            userId = rs.getObject("user_id", UUID::class.java),
                            linkedUserId = rs.getObject("linked_user_id", UUID::class.java),
                        ),
                    )
                }
            }
        }
    }

private fun Connection.lockLivePsyncSessionsOf(linkIds: List<UUID>) {
    if (linkIds.isEmpty()) return
    prepareStatement(
        """
        SELECT id
        FROM psync_sessions
        WHERE partner_link_id = ANY(?)
          AND status IN ('invited', 'configuring', 'ready', 'active', 'paused')
        ORDER BY id
        FOR UPDATE
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", linkIds.toTypedArray()))
        statement.executeQuery().close()
    }
}

private fun Connection.endLinkAndEverythingOnIt(
    userId: UUID,
    partnerUserId: UUID,
) {
    prepareStatement(
        """
        WITH unlinked AS (
            UPDATE user_profile_links
            SET status = 'unlinked',
                unlinked_at = now(),
                updated_at = now()
            WHERE status = 'active'
              AND unlinked_at IS NULL
              AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
            RETURNING id
        ),
        -- Met in person (TRUST_AND_SAFETY_SPEC): unlinking voids couple credit for good. The link row id is
        -- reused on relink, so the end is recorded: couple confirmations given before it never count again,
        -- and the couple badge goes off now. Personal confirmations stay.
        ended_met_in_person_links AS (
            INSERT INTO vouch_link_ends (link_id, ended_at)
            SELECT id, now() FROM unlinked
            ON CONFLICT (link_id) DO UPDATE SET ended_at = EXCLUDED.ended_at
            RETURNING link_id
        ),
        cleared_met_in_person_badges AS (
            UPDATE vouch_badges
            SET couple_badge = false, couple_link_id = NULL
            WHERE couple_link_id IN (SELECT id FROM unlinked)
            RETURNING subject_user_id
        ),
        -- PSYNC_SPEC edge case: ending the partner link ends any live Psync session. One that never
        -- started is cancelled outright.
        cancelled_psync AS (
            UPDATE psync_sessions
            SET status = 'cancelled', ended_at = now()
            WHERE partner_link_id IN (SELECT id FROM unlinked)
              AND status IN ('invited', 'configuring', 'ready')
            RETURNING id
        ),
        -- A started one has decisions in it: put its deadline in the past so the Psync service refuses
        -- further swipes and resolves it (likes made so far are delivered, matches resolve) instead of
        -- discarding them. A minute back rather than now() so app/database clock skew can't leave it
        -- briefly swipeable.
        ended_psync AS (
            UPDATE psync_sessions
            SET expires_at = now() - interval '1 minute'
            WHERE partner_link_id IN (SELECT id FROM unlinked)
              AND status IN ('active', 'paused')
            RETURNING id
        ),
        -- PLAYING_TONIGHT_SPEC: "Session ends if partner link ends." Without this a couple who unlinked
        -- could stay live on the public Tonight feed as a pair.
        ended_tonight AS (
            UPDATE tonight_sessions ts
            SET status = 'ended', ended_at = now()
            WHERE EXISTS (SELECT 1 FROM unlinked)
              AND ts.mode = 'together'
              AND ts.status IN ('proposed', 'scheduled', 'active')
              AND EXISTS (SELECT 1 FROM tonight_session_participants p WHERE p.session_id = ts.id AND p.user_id = ?)
              AND EXISTS (SELECT 1 FROM tonight_session_participants p WHERE p.session_id = ts.id AND p.user_id = ?)
            RETURNING ts.id
        ),
        -- SEC-7 (#3): an open "invite my partner" into a chat is about the couple, so it ends with the
        -- link, whoever invited whom and whoever had already said yes. Declined for the partner (no
        -- third-party cooldown is recorded), so an ex can never join a thread later.
        resolved_partner_chat_invites AS (
            UPDATE partner_chat_invites
            SET partner_status = 'declined',
                resolved_at = now()
            WHERE resolved_at IS NULL
              AND EXISTS (SELECT 1 FROM unlinked)
              AND ((inviter_user_id = ? AND invited_partner_user_id = ?)
                OR (inviter_user_id = ? AND invited_partner_user_id = ?))
            RETURNING thread_id, invited_partner_user_id
        ),
        -- ...and the invitee's 'invited' seat goes, so the thread (and who is in it) leaves their inbox.
        declined_chat_seats AS (
            UPDATE conversation_participants cp
            SET invitation_status = 'declined',
                invitation_responded_at = now(),
                left_at = now()
            FROM resolved_partner_chat_invites r
            WHERE cp.conversation_id = r.thread_id
              AND cp.user_id = r.invited_partner_user_id
              AND cp.invitation_status = 'invited'
              AND cp.left_at IS NULL
            RETURNING cp.conversation_id
        ),
        touched_conversations AS (
            UPDATE conversations c
            SET updated_at = now(),
                updated_by_user_id = r.invited_partner_user_id
            FROM resolved_partner_chat_invites r
            WHERE c.id = r.thread_id
            RETURNING c.id
        )
        SELECT count(*) FROM unlinked
        """.trimIndent(),
    ).use { statement ->
        var index = 1
        // unlinked
        statement.setObject(index++, userId)
        statement.setObject(index++, partnerUserId)
        statement.setObject(index++, partnerUserId)
        statement.setObject(index++, userId)
        // ended_tonight
        statement.setObject(index++, userId)
        statement.setObject(index++, partnerUserId)
        // resolved_partner_chat_invites
        statement.setObject(index++, userId)
        statement.setObject(index++, partnerUserId)
        statement.setObject(index++, partnerUserId)
        statement.setObject(index, userId)
        statement.executeQuery().close()
    }
}
