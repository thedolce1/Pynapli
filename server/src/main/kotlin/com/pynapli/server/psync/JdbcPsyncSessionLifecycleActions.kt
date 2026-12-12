package com.pynapli.server.psync

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.profilelink.lockActiveLinkById
import com.pynapli.server.psync.PsyncSessionRepository.ActiveLink
import com.pynapli.server.psync.PsyncSessionRepository.MutateOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

private const val PSYNC_LINK_LOCK_NAMESPACE = "psync-link"

internal suspend fun DataSource.findPsyncActiveLink(userId: UUID): ActiveLink? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id,
                           CASE WHEN user_id = ? THEN linked_user_id ELSE user_id END AS partner_user_id
                    FROM user_profile_links
                    WHERE status = 'active'
                      AND unlinked_at IS NULL
                      AND (user_id = ? OR linked_user_id = ?)
                    ORDER BY accepted_at DESC NULLS LAST, id ASC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.setObject(3, userId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            ActiveLink(
                                linkId = rs.getObject("id", UUID::class.java),
                                partnerUserId = rs.getObject("partner_user_id", UUID::class.java),
                            )
                        }
                    }
                }
        }
    }

internal suspend fun DataSource.countStartedCouplePsyncSessionsSince(
    userA: UUID,
    userB: UUID,
    since: Instant,
): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COUNT(*)
                    FROM psync_sessions s
                    WHERE s.started_at >= ?
                      AND EXISTS (SELECT 1 FROM psync_session_participants a WHERE a.session_id = s.id AND a.user_id = ?)
                      AND EXISTS (SELECT 1 FROM psync_session_participants b WHERE b.session_id = s.id AND b.user_id = ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(since))
                    statement.setObject(2, userA)
                    statement.setObject(3, userB)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
    }

internal suspend fun DataSource.hasNonTerminalPsyncSessionForLink(linkId: UUID): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.hasNonTerminalSessionForLink(linkId) }
    }

private fun Connection.hasNonTerminalSessionForLink(linkId: UUID): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM psync_sessions
            WHERE partner_link_id = ?
              AND status IN ($PSYNC_NON_TERMINAL_STATUS_LIST)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, linkId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/** Null when the link already has a session that hasn't ended: nothing is inserted. */
internal suspend fun DataSource.insertPsyncSession(
    json: Json,
    session: PsyncSession,
    participants: List<PsyncSessionParticipant>,
): PsyncSession? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                // Both partners can tap Start Psync at once, and each would pass the service's
                // check before the other's insert. Serialise creates per link and check again here.
                connection.lockForTransaction(PSYNC_LINK_LOCK_NAMESPACE, session.partnerLinkId.toString())
                // SEC-7 (#5): the link is read again FOR SHARE in this transaction, so an unlink in flight is
                // waited for (it locks the link rows FOR UPDATE) and a session is never created on a dead link
                // where the unlink's cancel step could not see it.
                if (!connection.lockActiveLinkById(session.partnerLinkId)) throw PsyncException("PSYNC_NO_LINKED_PARTNER")
                if (connection.hasNonTerminalSessionForLink(session.partnerLinkId)) return@inTransaction null
                connection
                    .prepareStatement(
                        """
                        INSERT INTO psync_sessions (
                            id, partner_link_id, initiator_user_id, status, filters,
                            deck_size, deck_session_id, created_at, started_at, expires_at, ended_at,
                            travel_location_id, location_label
                        )
                        VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, session.id)
                        statement.setObject(2, session.partnerLinkId)
                        statement.setObject(3, session.initiatorUserId)
                        statement.setString(4, session.status)
                        statement.setObject(5, jsonbOf(json, session.filters))
                        statement.setInt(6, session.deckSize)
                        statement.setObject(7, session.deckSessionId)
                        statement.setTimestamp(8, Timestamp.from(session.createdAt))
                        statement.setTimestamp(9, session.startedAt?.let(Timestamp::from))
                        statement.setTimestamp(10, Timestamp.from(session.expiresAt))
                        statement.setTimestamp(11, session.endedAt?.let(Timestamp::from))
                        statement.setObject(12, session.travelLocationId)
                        statement.setString(13, session.locationLabel)
                        statement.executeUpdate()
                    }

                participants.forEach { participant ->
                    connection.insertParticipant(session.id, participant)
                }

                connection.loadSession(json, session.id)
                    ?: error("Inserted Psync session could not be reloaded")
            }
        }
    }

internal suspend fun DataSource.acceptPsyncSession(
    json: Json,
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction MutateOutcome.NotParticipant
                }
                if (session.status != PSYNC_STATUS_INVITED && session.status != PSYNC_STATUS_CONFIGURING) {
                    return@inTransaction MutateOutcome.InvalidState
                }

                connection.setParticipantConsent(sessionId, userId, PSYNC_CONSENT_ACCEPTED, approved = true, now = now)

                val allApproved =
                    session.participants.all { existing ->
                        existing.userId == userId || existing.approved
                    }
                if (allApproved) {
                    connection.setSessionStatus(sessionId, PSYNC_STATUS_READY)
                }

                val updated =
                    connection.loadSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.denyPsyncSession(
    json: Json,
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction MutateOutcome.NotParticipant
                }
                // Declining is for a session that hasn't started: a started one has decisions that
                // must resolve, never be dropped by a cancel (P-2 L2).
                if (session.status in PSYNC_TERMINAL_STATUSES || session.status in PSYNC_STARTED_STATUSES) {
                    return@inTransaction MutateOutcome.InvalidState
                }

                connection.setParticipantConsent(sessionId, userId, PSYNC_CONSENT_DENIED, approved = false, now = now)
                connection.setSessionStatus(sessionId, PSYNC_STATUS_CANCELLED, endedAt = now)

                val updated =
                    connection.loadSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.suggestPsyncFilters(
    json: Json,
    sessionId: UUID,
    userId: UUID,
    filtersJson: String,
    now: Instant,
    deckSize: Int? = null,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction MutateOutcome.NotParticipant
                }
                if (session.status !in PSYNC_SUGGESTABLE_STATUSES) {
                    return@inTransaction MutateOutcome.InvalidState
                }

                // New setup: reset everyone's approval and Start tap, then re-approve only the suggester.
                connection.resetAllApprovalsAndStarts(sessionId, now)
                connection.setParticipantConsent(sessionId, userId, PSYNC_CONSENT_ACCEPTED, approved = true, now = now)
                connection.updateFilters(sessionId, filtersJson)
                // P-2 M3: a new setup is a new question, so an earlier empty deal no longer speaks for it.
                connection
                    .prepareStatement(
                        """
                        UPDATE psync_sessions
                        SET deck_empty_at = NULL, deck_size = COALESCE(?, deck_size), setup_version = setup_version + 1
                        WHERE id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        if (deckSize == null) statement.setNull(1, java.sql.Types.INTEGER) else statement.setInt(1, deckSize)
                        statement.setObject(2, sessionId)
                        statement.executeUpdate()
                    }
                connection.setSessionStatus(sessionId, PSYNC_STATUS_CONFIGURING)

                val updated =
                    connection.loadSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.leavePsyncSession(
    json: Json,
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction MutateOutcome.NotParticipant
                }
                if (session.status in PSYNC_TERMINAL_STATUSES) {
                    return@inTransaction MutateOutcome.InvalidState
                }
                // P-2 L2: decided under the lock. A session that went active since the caller looked
                // has a deck and maybe decisions: the caller resolves it instead of cancelling it.
                if (session.status in PSYNC_STARTED_STATUSES) {
                    return@inTransaction MutateOutcome.AlreadyStarted
                }

                connection.setSessionStatus(sessionId, PSYNC_STATUS_CANCELLED, endedAt = now)

                val updated =
                    connection.loadSession(json, sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.findPsyncSessionById(
    json: Json,
    sessionId: UUID,
    withDisplayNames: Boolean,
): PsyncSession? =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.loadSession(json, sessionId, withDisplayNames) }
    }

internal suspend fun DataSource.findCurrentPsyncSessionForUser(
    json: Json,
    userId: UUID,
    now: Instant,
): PsyncSession? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            val sessionId =
                connection
                    .prepareStatement(
                        """
                        SELECT s.id
                        FROM psync_sessions s
                        JOIN psync_session_participants p ON p.session_id = s.id
                        WHERE p.user_id = ?
                          AND s.status IN ($PSYNC_NON_TERMINAL_STATUS_LIST)
                          AND s.expires_at > ?
                        ORDER BY s.created_at DESC
                        LIMIT 1
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.setTimestamp(2, Timestamp.from(now))
                        statement.executeQuery().use { rs ->
                            if (!rs.next()) null else rs.getObject("id", UUID::class.java)
                        }
                    } ?: return@withContext null
            connection.loadSession(json, sessionId, withDisplayNames = true)
        }
    }

/**
 * The location the session was set up with no longer matches the initiator's (they turned Travel
 * mode on, off, or picked another city). Record the new one and send the session back to both
 * partners for approval, clearing anyone's Start tap. Only a session that hasn't started can move.
 */
internal suspend fun DataSource.resetPsyncLocation(
    json: Json,
    sessionId: UUID,
    travelLocationId: UUID?,
    locationLabel: String?,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                connection.lockSession(json, sessionId) ?: return@inTransaction MutateOutcome.SessionNotFound
                val moved =
                    connection
                        .prepareStatement(
                            """
                            UPDATE psync_sessions
                            SET status = 'configuring', travel_location_id = ?, location_label = ?,
                                setup_version = setup_version + 1
                            WHERE id = ? AND status IN ('invited', 'configuring', 'ready')
                            """.trimIndent(),
                        ).use { statement ->
                            statement.setObject(1, travelLocationId)
                            statement.setString(2, locationLabel)
                            statement.setObject(3, sessionId)
                            statement.executeUpdate()
                        }
                if (moved == 0) return@inTransaction MutateOutcome.InvalidState
                connection
                    .prepareStatement(
                        "UPDATE psync_session_participants SET approved = false, started = false, updated_at = ? WHERE session_id = ?",
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setObject(2, sessionId)
                        statement.executeUpdate()
                    }
                val updated = connection.loadSession(json, sessionId) ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

/**
 * P-2 M3: both partners tapped Start but the deal could not be made (nobody matched, or it failed).
 * Under the lock, a session still 'ready' gets both Start taps cleared, so neither partner is left
 * waiting on a deck that will never come; [deckEmpty] records that nobody matched this setup. Both
 * approvals stand: the setup is still the one both agreed to. Only the setup the deal was made from
 * ([setupVersion]): a newer one (suggested, or moved, since) is never marked and keeps its Start taps.
 * Anything else is left alone.
 */
internal suspend fun DataSource.resetPsyncAfterFailedDeal(
    json: Json,
    sessionId: UUID,
    setupVersion: Int,
    deckEmpty: Boolean,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                connection.lockSession(json, sessionId) ?: return@inTransaction MutateOutcome.SessionNotFound
                val reset =
                    connection
                        .prepareStatement(
                            """
                            UPDATE psync_sessions
                            SET deck_empty_at = CASE WHEN ? THEN ?::timestamptz ELSE deck_empty_at END
                            WHERE id = ? AND status = 'ready' AND setup_version = ?
                            """.trimIndent(),
                        ).use { statement ->
                            statement.setBoolean(1, deckEmpty)
                            statement.setTimestamp(2, Timestamp.from(now))
                            statement.setObject(3, sessionId)
                            statement.setInt(4, setupVersion)
                            statement.executeUpdate()
                        }
                if (reset == 0) return@inTransaction MutateOutcome.InvalidState
                connection
                    .prepareStatement(
                        "UPDATE psync_session_participants SET started = false, updated_at = ? WHERE session_id = ?",
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setObject(2, sessionId)
                        statement.executeUpdate()
                    }
                val updated = connection.loadSession(json, sessionId) ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

/**
 * Started sessions past their deadline (resolved, never expired). P-6 M9: with [userId], only the sessions
 * that member takes part in, for a read closing out the caller's own; null for the background sweep.
 */
internal suspend fun DataSource.listOverdueStartedPsyncSessions(
    now: Instant,
    userId: UUID? = null,
): List<PsyncOverdueSession> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT s.id, s.initiator_user_id FROM psync_sessions s
                    WHERE s.status IN ('active', 'paused')
                      AND s.expires_at <= ?
                      ${if (userId == null) "" else PSYNC_CALLER_PARTICIPATES}
                    ORDER BY s.id
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    if (userId != null) statement.setObject(2, userId)
                    statement.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    PsyncOverdueSession(
                                        sessionId = rs.getObject("id", UUID::class.java),
                                        initiatorUserId = rs.getObject("initiator_user_id", UUID::class.java),
                                    ),
                                )
                            }
                        }
                    }
                }
        }
    }

/** P-6 M9: restricts a `psync_sessions s` query to the sessions the bound user id takes part in. */
private const val PSYNC_CALLER_PARTICIPATES =
    "AND EXISTS (SELECT 1 FROM psync_session_participants caller WHERE caller.session_id = s.id AND caller.user_id = ?)"

/** P-6 M9: whether [userId] takes part in a session that never started and is past its deadline. Unlocked. */
private fun Connection.hasStaleUnstartedSessionFor(
    userId: UUID,
    now: Instant,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM psync_sessions s
            WHERE s.status IN ($PSYNC_EXPIRABLE_STATUS_LIST)
              AND s.expires_at <= ?
              $PSYNC_CALLER_PARTICIPATES
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(now))
        statement.setObject(2, userId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * Flip sessions that never started and are past their deadline to 'expired'. Rows are locked (in id order)
 * and re-checked under the lock, so only the transaction that flips a session returns it: the background
 * sweep and a read racing it never both report the same session, and its side effects fire once.
 *
 * P-6 M9: with [userId], only the sessions that member takes part in (a read closing out the caller's own),
 * behind an unlocked probe so a poll with nothing stale opens no transaction. Null: every session (the
 * background sweep, PsyncSessionExpiryWorker).
 */
internal suspend fun DataSource.expireStalePsyncSessions(
    now: Instant,
    userId: UUID? = null,
): List<PsyncExpiredSession> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            if (userId != null && !connection.hasStaleUnstartedSessionFor(userId, now)) {
                emptyList()
            } else {
                connection.expireStaleInTransaction(now, userId)
            }
        }
    }

private fun Connection.expireStaleInTransaction(
    now: Instant,
    userId: UUID?,
): List<PsyncExpiredSession> =
    inTransaction {
        val expiredIds =
            prepareStatement(
                """
                SELECT s.id FROM psync_sessions s
                WHERE s.status IN ($PSYNC_EXPIRABLE_STATUS_LIST)
                  AND s.expires_at <= ?
                  ${if (userId == null) "" else PSYNC_CALLER_PARTICIPATES}
                ORDER BY s.id
                FOR UPDATE OF s
                """.trimIndent(),
            ).use { statement ->
                statement.setTimestamp(1, Timestamp.from(now))
                if (userId != null) statement.setObject(2, userId)
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getObject("id", UUID::class.java)) }
                }
            }
        if (expiredIds.isEmpty()) return@inTransaction emptyList()

        val participantsBySession = participantIdsForSessions(expiredIds)
        prepareStatement(
            "UPDATE psync_sessions SET status = 'expired', ended_at = ? WHERE id = ANY(?)",
        ).use { statement ->
            statement.setTimestamp(1, Timestamp.from(now))
            statement.setArray(2, createArrayOf("uuid", expiredIds.toTypedArray()))
            statement.executeUpdate()
        }

        expiredIds.map { sessionId ->
            PsyncExpiredSession(sessionId, participantsBySession[sessionId].orEmpty())
        }
    }
