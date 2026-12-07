package com.pynapli.server.psync

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion, a real gender change (S2-4c, GenderChangeConsequences), and an admin ban, lock or
 * restricted-tier set (P-1: enforceAccountStatusWithAudit, setRiskTierWithAudit), inside their
 * transaction: every Psync session the member takes part in that has not ended is cancelled. A
 * cancelled session never resolves (completion answers InvalidState), so the likes swiped in it are
 * never delivered; spent Pineapple Likes in it are refunded by the usual sweep
 * (claimUndeliveredPsyncPineappleRefunds). Takes each session's row lock, so a completion already
 * delivering likes finishes first. Returns how many sessions were cancelled.
 *
 * Lock order: that completion inserts `swipe_actions` / `matches` rows whose FK takes FOR KEY SHARE on the
 * member's `users` row while it holds the session row. So a caller must not hold FOR UPDATE on that users
 * row (a key-column change or SELECT ... FOR UPDATE) when it calls this, or the two deadlock. FOR NO KEY
 * UPDATE is fine (lockUserStatus); account deletion calls this before it anonymises the UNIQUE columns.
 */
internal fun Connection.cancelLivePsyncSessionsOf(userId: UUID): Int =
    prepareStatement(
        """
        UPDATE psync_sessions
        SET status = 'cancelled', ended_at = COALESCE(ended_at, now())
        WHERE status IN ('invited', 'configuring', 'ready', 'active', 'paused')
          AND id IN (SELECT session_id FROM psync_session_participants WHERE user_id = ?)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }

/**
 * P-5 M11, account deletion (accounts are soft-deleted, so no FK cascade fires): inside the deletion
 * transaction, after [cancelLivePsyncSessionsOf].
 *
 * - Every dealt card showing the member as the target is cut down to the target id (no name, photos or bio
 *   in anyone's deck history). A live deck drops the card anyway (the target is no longer swipeable).
 * - Every card showing the member as a target's partner mini loses the mini (and the couple badge).
 * - The member's own Psync decisions are deleted (their private choices). Their partners' recaps read the
 *   counts frozen at completion (V163), so they don't change.
 *
 * Kept: the session and participant rows (the partner's session history), `psync_session_matches` (the
 * recap no longer lists a deleted target, L8), and the partners' own decisions about the member (an id of an
 * anonymised account; removed by the 90-day retention sweep). Returns the number of cards changed.
 *
 * Lock order with the retention sweep (DataRetentionService MINIMISE_OLD_PSYNC_CARD_SNAPSHOTS and
 * PURGE_OLD_PSYNC_DECISIONS), which locks a batch of ended sessions and then writes their cards and
 * decisions. Account deletion is a single request with no retry, so a deadlock would fail the member's
 * deletion. So this first takes the row lock of every ENDED session whose cards or decisions it will
 * write, in id order, and only then writes them. The sweep takes session rows with SKIP LOCKED, so it
 * never waits on a session held here and never writes a card or decision of one; this waits at most for
 * the sweep's current batch statement to commit. Sessions not yet ended need no lock: the sweep only
 * touches sessions ended 7 days or more ago, and this member's own live sessions were cancelled (and
 * locked) by [cancelLivePsyncSessionsOf] just before. Runs before the deletion takes FOR UPDATE on the
 * users row, as cancelLivePsyncSessionsOf requires.
 *
 * The lock is FOR NO KEY UPDATE, not FOR UPDATE: it still conflicts with the sweep's FOR UPDATE (so the
 * sweep skips these sessions), but not with the FOR KEY SHARE a P-3b like-back or R2 mirror takes on an
 * ended session's row when it inserts a together row (psync_session_matches.session_id FK) after its own
 * swipe_actions / matches inserts took FOR KEY SHARE on this member's users row. With FOR UPDATE here that
 * like-back would wait on the session while this deletion's later anonymisation waits on the users row.
 */
internal fun Connection.erasePsyncDataOf(userId: UUID): Int {
    prepareStatement(
        """
        SELECT s.id
        FROM psync_sessions s
        WHERE s.status IN ('completed', 'expired', 'cancelled')
          AND s.id IN (
              SELECT c.session_id FROM psync_session_cards c WHERE c.target_user_id = ?
              UNION
              SELECT c.session_id FROM psync_session_cards c WHERE (c.card_snapshot -> 'linkedPartner' ->> 'userId') = ?
              UNION
              SELECT a.session_id FROM psync_session_actions a WHERE a.actor_user_id = ?
          )
        ORDER BY s.id
        FOR NO KEY UPDATE OF s
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, userId.toString())
        statement.setObject(3, userId)
        // Reading every row takes every lock (the driver may fetch lazily otherwise).
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }
    val minimised =
        prepareStatement(
            """
            UPDATE psync_session_cards
            SET card_snapshot = jsonb_build_object('userId', target_user_id::text, 'displayName', '')
            WHERE target_user_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    val minisRemoved =
        prepareStatement(
            """
            UPDATE psync_session_cards
            SET card_snapshot = (card_snapshot - 'linkedPartner') || jsonb_build_object('coupleVerified', false)
            WHERE (card_snapshot -> 'linkedPartner' ->> 'userId') = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, userId.toString())
            statement.executeUpdate()
        }
    prepareStatement("DELETE FROM psync_session_actions WHERE actor_user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
    return minimised + minisRemoved
}
