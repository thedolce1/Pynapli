package com.pynapli.server.psync

import com.pynapli.server.db.inTransaction
import com.pynapli.server.psync.PsyncSessionRepository.CompleteOutcome
import com.pynapli.server.swipe.insertMatchSideEffects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.completePsyncSession(
    json: Json,
    sessionId: UUID,
    userId: UUID,
    now: Instant,
    matchIdFactory: () -> UUID,
    // P-1: everyone hiding from a participant ("Hide from people you know"), for the frozen deck count.
    hiddenFromFor: suspend (UUID) -> Set<UUID> = { emptySet() },
): CompleteOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockSession(json, sessionId)
                        ?: return@inTransaction CompleteOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction CompleteOutcome.NotParticipant
                }
                // Idempotent: matches were already resolved on a prior completion. Return no
                // resolved matches so the service does not re-emit Activity/notifications.
                if (session.status == PSYNC_STATUS_COMPLETED) {
                    return@inTransaction CompleteOutcome.Completed(session, emptyList(), sideEffects = emptyList(), newlyCompleted = false)
                }
                if (session.status != PSYNC_STATUS_ACTIVE && session.status != PSYNC_STATUS_PAUSED) {
                    return@inTransaction CompleteOutcome.InvalidState
                }

                // P-3 (F1): only likes both partners made are delivered, so nothing here touches a like cap.
                val resolved = connection.resolveMatches(session, matchIdFactory)
                connection.freezeDroppedUnanswered(session, hiddenFromFor)
                connection.setSessionStatus(sessionId, PSYNC_STATUS_COMPLETED, endedAt = now)
                // Crash-safe side effects: the matches' announcements and the delivered likes are
                // written in this same transaction, so a crash before delivery can't lose them.
                val sideEffects = PsyncSideEffectPlans.forCompletion(sessionId, resolved.matches, resolved.deliveredLikes)
                connection.insertMatchSideEffects(sideEffects, now)

                // P-3: whether the couple is still linked as this resolves (an unlink ends a started session by
                // putting its deadline in the past), read in this transaction for the "results are in" push.
                val partnerLinkActive = connection.isPartnerLinkActive(session.partnerLinkId)

                val updated =
                    connection.loadSession(json, sessionId)
                        ?: return@inTransaction CompleteOutcome.SessionNotFound
                CompleteOutcome.Completed(
                    session = updated,
                    resolvedMatches = resolved.matches,
                    deliveredLikes = resolved.deliveredLikes,
                    sideEffects = sideEffects,
                    partnerLinkActive = partnerLinkActive,
                )
            }
        }
    }

/**
 * P-3: the session's partner link is still active (unlinkCurrent sets status 'unlinked' and `unlinked_at`).
 * A relink reuses the link row, so a couple who unlinked and linked again before the session resolved reads
 * as linked here.
 */
internal fun Connection.isPartnerLinkActive(partnerLinkId: UUID): Boolean =
    prepareStatement(
        "SELECT EXISTS (SELECT 1 FROM user_profile_links WHERE id = ? AND status = 'active' AND unlinked_at IS NULL)",
    ).use { statement ->
        statement.setObject(1, partnerLinkId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/**
 * P-1: store each participant's dropped-and-unanswered card count as it stands at completion, under the
 * session row lock, by the rule the live count uses (PsyncDeckProgress: the couple's drop set plus the
 * people hiding from that participant, minus the cards they answered). An ended session's deck size is
 * read from this, never live, so a target's later incognito, ban, block or hide can't change it.
 */
internal suspend fun Connection.freezeDroppedUnanswered(
    session: PsyncSession,
    hiddenFromFor: suspend (UUID) -> Set<UUID>,
) {
    val targets = deckTargetIds(session.id)
    val participantIds = session.participants.map { it.userId }
    val invalid: Set<UUID> = if (targets.isEmpty()) emptySet() else psyncInvalidTargets(participantIds, targets)
    for (participantId in participantIds) {
        val hidden: Set<UUID> = if (targets.isEmpty()) emptySet() else hiddenFromFor(participantId)
        val answered = answeredTargets(session.id, participantId)
        val dropped = targets.count { (it in invalid || it in hidden) && it !in answered }
        prepareStatement(
            "UPDATE psync_session_participants SET final_dropped_unanswered = ? WHERE session_id = ? AND user_id = ?",
        ).use { statement ->
            statement.setInt(1, dropped)
            statement.setObject(2, session.id)
            statement.setObject(3, participantId)
            statement.executeUpdate()
        }
    }
}

private fun Connection.answeredTargets(
    sessionId: UUID,
    actorUserId: UUID,
): Set<UUID> =
    prepareStatement(
        "SELECT target_user_id FROM psync_session_actions WHERE session_id = ? AND actor_user_id = ?",
    ).use { statement ->
        statement.setObject(1, sessionId)
        statement.setObject(2, actorUserId)
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
        }
    }

internal suspend fun DataSource.listPsyncSessionMatches(sessionId: UUID): List<PsyncSessionMatch> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.target_user_id, m.kind, m.owner_user_id,
                           COALESCE(NULLIF(TRIM(pr.display_name), ''), 'New member') AS display_name
                    FROM psync_session_matches m
                    LEFT JOIN profiles pr ON pr.user_id = m.target_user_id
                    WHERE m.session_id = ?
                    ORDER BY m.kind ASC, m.created_at ASC
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, sessionId)
                    statement.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    PsyncSessionMatch(
                                        targetUserId = rs.getObject("target_user_id", UUID::class.java),
                                        kind = rs.getString("kind"),
                                        ownerUserId = rs.getObject("owner_user_id", UUID::class.java),
                                        displayName = rs.getString("display_name"),
                                    ),
                                )
                            }
                        }
                    }
                }
        }
    }

internal suspend fun DataSource.countPsyncDeckCards(sessionId: UUID): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement("SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ?")
                .use { statement ->
                    statement.setObject(1, sessionId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
    }

internal suspend fun DataSource.countPsyncBothLiked(sessionId: UUID): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COUNT(*) FROM (
                        SELECT target_user_id
                        FROM psync_session_actions
                        WHERE session_id = ? AND action IN ('like', 'pineapple_like')
                        GROUP BY target_user_id
                        HAVING COUNT(DISTINCT actor_user_id) = 2
                    ) both_liked
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, sessionId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
    }

internal suspend fun DataSource.isPsyncSoloShareEnabled(userId: UUID): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    "SELECT COALESCE(share_psync_solo_matches, false) FROM discovery_settings WHERE user_id = ?",
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs -> if (!rs.next()) false else rs.getBoolean(1) }
                }
        }
    }
