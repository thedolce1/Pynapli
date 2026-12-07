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
 */
internal fun Connection.erasePsyncDataOf(userId: UUID): Int {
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
