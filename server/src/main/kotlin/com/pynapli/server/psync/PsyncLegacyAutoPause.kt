package com.pynapli.server.psync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.sql.DataSource

/**
 * P-2 H5 retired auto-pause, and V159 released every session it had paused. During a rolling deploy a
 * replica still on the old code keeps running the presence sweep until it drains, and can pause a
 * session after V159 ran; nothing new would ever un-pause it. So every read or action on a session
 * releases such a session first: `paused` with `auto_paused_user_id` set is an old auto-pause (a manual
 * pause never sets the column, and any status change clears it). Back to `active`, as V159 does, and
 * both partners are told it resumed. One conditional update by primary key, only for a session read as
 * paused; it takes the row lock and re-checks under it, so a manual pause or resume racing it wins.
 */
internal suspend fun PsyncSessionRepository.releaseIfLegacyAutoPaused(
    session: PsyncSession,
    events: PsyncSessionEvents,
    withDisplayNames: Boolean = false,
): PsyncSession {
    if (session.status != PSYNC_STATUS_PAUSED) return session
    val released = releaseLegacyAutoPause(session.id)
    if (released.isEmpty()) return session
    events.emitDelta(session.id, PsyncBroadcaster.SESSION_RESUMED, released)
    return findById(session.id, withDisplayNames) ?: session
}

/** The participants of [sessionId] if it was an old auto-pause and is now active again; empty otherwise. */
internal suspend fun DataSource.releaseLegacyPsyncAutoPause(sessionId: UUID): List<UUID> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    WITH released AS (
                        UPDATE psync_sessions
                        SET status = 'active', auto_paused_user_id = NULL
                        WHERE id = ?
                          AND status = 'paused'
                          AND auto_paused_user_id IS NOT NULL
                        RETURNING id
                    )
                    SELECT p.user_id
                    FROM psync_session_participants p
                    JOIN released r ON r.id = p.session_id
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, sessionId)
                    statement.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
                    }
                }
        }
    }
