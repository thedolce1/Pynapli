package com.pynapli.server.psync

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion and a real gender change (S2-4c, GenderChangeConsequences), inside their
 * transaction: every Psync session the member takes part in that has not ended is cancelled. A
 * cancelled session never resolves (completion answers InvalidState), so the likes swiped in it are
 * never delivered; spent Pineapple Likes in it are refunded by the usual sweep
 * (claimUndeliveredPsyncPineappleRefunds). Takes each session's row lock, so a completion already
 * delivering likes finishes first. Returns how many sessions were cancelled.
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
