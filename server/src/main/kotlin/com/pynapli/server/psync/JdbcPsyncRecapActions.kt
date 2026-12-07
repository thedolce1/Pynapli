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
    // P-1 / P-5 M8: everyone hiding from a participant ("Hide from people you know"). For either partner they
    // join the couple's drop set: never resolved, left out of the frozen counts.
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

                // P-5 M8: one drop set for the couple. People hiding from EITHER partner join P-1's rule
                // (resolveMatches reads psyncInvalidTargets itself), so a card dropped for one partner is
                // never resolved for the other either.
                val hiddenFromCouple = HashSet<UUID>()
                for (participant in session.participants) hiddenFromCouple += hiddenFromFor(participant.userId)

                // P-3: whether the couple is still linked as this resolves (an unlink ends a started session by
                // putting its deadline in the past), read in this transaction for the "results are in" push.
                // P-5 L9b: read BEFORE resolving. Shared likes are the joint decision of a couple; once the link
                // that made the session has ended (and was not restored), they are not delivered at all: no
                // swipe_actions row, no match, no together row. Spent Pineapple Likes are refunded by the sweep
                // (no swipe_actions row). The same link check as P-3b (psyncSessionLinkActive).
                val partnerLinkActive = connection.isPartnerLinkActive(session.partnerLinkId)

                // P-3 (F1): only likes both partners made are delivered, so nothing here touches a like cap.
                val resolved =
                    if (partnerLinkActive) {
                        connection.resolveMatches(session, matchIdFactory, alsoDropped = hiddenFromCouple)
                    } else {
                        PsyncResolution(emptyList(), emptyList())
                    }
                connection.freezeCompletionCounts(session, hiddenFromCouple)
                connection.setSessionStatus(sessionId, PSYNC_STATUS_COMPLETED, endedAt = now)
                // Crash-safe side effects: the matches' announcements and the delivered likes are
                // written in this same transaction, so a crash before delivery can't lose them.
                val sideEffects = PsyncSideEffectPlans.forCompletion(sessionId, resolved.matches, resolved.deliveredLikes)
                connection.insertMatchSideEffects(sideEffects, now)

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
 * P-1 / P-5: freeze the session's counts as they stand at completion, under the session row lock, by the
 * rule the live counts use (PsyncDeckProgress). The couple's drop set is P-1's (psyncInvalidTargets) plus
 * [hiddenFromCouple] (people hiding from either partner), and it is the same for both partners:
 *
 * - `final_dropped_unanswered` (V157): every dropped card, answered or not, the same on both rows (M8: the
 *   two deck sizes never differ, so comparing them reveals nothing);
 * - `final_reviewed` (V163): each participant's own answers on the cards not dropped;
 * - `final_both_liked` (V163): cards not dropped that both liked, the same on both rows.
 *
 * An ended session's deck size and recap are read from these, never live, so a target's later incognito,
 * ban, block, hide or deletion, and the decision retention sweep, can't change them.
 */
internal fun Connection.freezeCompletionCounts(
    session: PsyncSession,
    hiddenFromCouple: Set<UUID>,
) {
    val targets = deckTargetIds(session.id)
    val participantIds = session.participants.map { it.userId }
    val invalid: Set<UUID> = if (targets.isEmpty()) emptySet() else psyncInvalidTargets(participantIds, targets)
    val kept = targets.filterNot { it in invalid || it in hiddenFromCouple }
    val dropped = targets.size - kept.size
    val likedBy = participantIds.map { likedTargetsByActor(session.id, it).keys }
    val bothLiked = if (likedBy.size < 2) 0 else kept.count { target -> likedBy.all { target in it } }
    for (participantId in participantIds) {
        val answered = answeredTargets(session.id, participantId)
        prepareStatement(
            """
            UPDATE psync_session_participants
            SET final_dropped_unanswered = ?, final_reviewed = ?, final_both_liked = ?
            WHERE session_id = ? AND user_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setInt(1, dropped)
            statement.setInt(2, kept.count { it in answered })
            statement.setInt(3, bothLiked)
            statement.setObject(4, session.id)
            statement.setObject(5, participantId)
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
