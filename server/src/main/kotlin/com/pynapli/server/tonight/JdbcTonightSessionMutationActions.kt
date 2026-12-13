package com.pynapli.server.tonight

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.profilelink.lockActiveLinkBetween
import com.pynapli.server.tonight.TonightSessionRepository.ApproveOutcome
import com.pynapli.server.tonight.TonightSessionRepository.InsertOutcome
import com.pynapli.server.tonight.TonightSessionRepository.MutateOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.insertTonightSessionIfAllowed(
    session: TonightSession,
    now: Instant,
    weeklyCap: TonightSessionRepository.WeeklyCap?,
): InsertOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                // One lock per participant, in a fixed order: two proposals by the same user, or
                // by both partners of a together session, queue here instead of both passing the
                // checks below (there is no row to lock until one of them inserts it).
                session.participants
                    .map { it.userId.toString() }
                    .distinct()
                    .sorted()
                    .forEach { connection.lockForTransaction(TONIGHT_PROPOSE_LOCK, it) }

                if (connection.hasActiveOrProposedTonightSession(session.createdByUserId, now)) {
                    return@inTransaction InsertOutcome.AlreadyActive
                }
                // SEC-7 (#10): the partner read happened before this transaction; an unlink may have landed
                // since. FOR SHARE waits for one in flight, whose cleanup then sees this row.
                val others =
                    session.participants
                        .map { it.userId }
                        .filter { it != session.createdByUserId }
                        .distinct()
                if (session.mode == TONIGHT_MODE_TOGETHER) {
                    if (others.any { !connection.lockActiveLinkBetween(session.createdByUserId, it) }) {
                        return@inTransaction InsertOutcome.NoLinkedPartner
                    }
                    if (others.any { connection.hasActiveOrProposedTonightSession(it, now) }) {
                        return@inTransaction InsertOutcome.PartnerAlreadyActive
                    }
                }
                if (weeklyCap != null &&
                    connection.countTonightSessionsCreatedSince(session.createdByUserId, weeklyCap.since) >= weeklyCap.limit
                ) {
                    return@inTransaction InsertOutcome.WeeklyLimitReached
                }

                connection
                    .prepareStatement(
                        """
                        INSERT INTO tonight_sessions (
                            id, created_by_user_id, mode, intent, host_mode, note,
                            photo_media_asset_id, map_visible, status,
                            created_at, started_at, expires_at, ended_at, location_precision,
                            starts_at, looking_for, verified_only
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, session.id)
                        statement.setObject(2, session.createdByUserId)
                        statement.setString(3, session.mode)
                        statement.setString(4, session.intent)
                        statement.setString(5, session.hostMode)
                        statement.setString(6, session.note)
                        statement.setObject(7, session.photoMediaAssetId)
                        statement.setBoolean(8, session.mapVisible)
                        statement.setString(9, session.status)
                        statement.setTimestamp(10, Timestamp.from(session.createdAt))
                        statement.setTimestamp(11, session.startedAt?.let(Timestamp::from))
                        statement.setTimestamp(12, Timestamp.from(session.expiresAt))
                        statement.setTimestamp(13, session.endedAt?.let(Timestamp::from))
                        statement.setString(14, session.locationPrecision)
                        statement.setTimestamp(15, Timestamp.from(session.effectiveStart))
                        statement.setArray(16, connection.createArrayOf("text", session.lookingFor.toTypedArray()))
                        statement.setBoolean(17, session.verifiedOnly)
                        statement.executeUpdate()
                    }

                session.participants.forEach { participant ->
                    connection.insertTonightParticipant(session.id, participant)
                }
                InsertOutcome.Inserted(session)
            }
        }
    }

private const val TONIGHT_PROPOSE_LOCK = "tonight-propose"

internal suspend fun DataSource.approveTonightParticipant(
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): ApproveOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                // SEC-7 (#10): a together pair's link is read FOR SHARE before the session row is locked, the
                // order an unlink takes them (link, then sessions), so the two queue instead of deadlocking.
                // The unlocked read only says whose link; everything is re-read under the lock below.
                val linkHeld =
                    connection.loadTonightSession(sessionId)?.let { preview ->
                        preview.mode != TONIGHT_MODE_TOGETHER ||
                            preview.createdByUserId == userId ||
                            connection.lockActiveLinkBetween(preview.createdByUserId, userId)
                    } ?: true
                val session =
                    connection.lockTonightSession(sessionId)
                        ?: return@inTransaction ApproveOutcome.SessionNotFound
                val participant =
                    session.participants.firstOrNull { it.userId == userId }
                        ?: return@inTransaction ApproveOutcome.NotParticipant
                // An expired proposal the sweep hasn't reached yet can't be approved back to life.
                if (
                    session.status != TONIGHT_STATUS_PROPOSED ||
                    participant.approvalStatus != TONIGHT_APPROVAL_PENDING ||
                    !session.expiresAt.isAfter(now)
                ) {
                    return@inTransaction ApproveOutcome.NotPending
                }
                if (session.mode == TONIGHT_MODE_TOGETHER) {
                    // SEC-7 (#10): approving puts the pair live as a couple, so they must still be linked.
                    if (!linkHeld || !connection.lockActiveLinkBetween(session.createdByUserId, userId)) {
                        return@inTransaction ApproveOutcome.NoLinkedPartner
                    }
                    // The same propose lock as a proposal of the approver's own, so they never end up live twice.
                    connection.lockForTransaction(TONIGHT_PROPOSE_LOCK, userId.toString())
                    if (connection.hasOtherLiveTonightSession(userId, sessionId, now)) {
                        return@inTransaction ApproveOutcome.AlreadyActive
                    }
                }

                connection.setTonightParticipantApproval(sessionId, userId, TONIGHT_APPROVAL_APPROVED, now)

                val allApproved =
                    session.participants.all { existing ->
                        existing.userId == userId || existing.approvalStatus == TONIGHT_APPROVAL_APPROVED
                    }
                if (allApproved) {
                    // Honor the originally-requested window length, counted from when it goes live.
                    val originalWindow = java.time.Duration.between(session.effectiveStart, session.expiresAt)
                    // Same "now" rule as propose: a start within the tolerance is now. (starts_at comes
                    // back from Postgres at microsecond precision, so a strict compare against the
                    // in-memory clock could turn a "now" session into a scheduled one.)
                    if (session.effectiveStart.isAfter(now.plus(TONIGHT_START_NOW_TOLERANCE))) {
                        // T2: approved before the planned start: it waits as 'scheduled' and the window
                        // counts from starts_at.
                        connection.scheduleTonightSession(sessionId, expiresAt = session.effectiveStart.plus(originalWindow))
                    } else {
                        connection.activateTonightSession(sessionId, startedAt = now, expiresAt = now.plus(originalWindow))
                    }
                }

                val updated =
                    connection.loadTonightSession(sessionId)
                        ?: return@inTransaction ApproveOutcome.SessionNotFound
                ApproveOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.declineTonightParticipant(
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockTonightSession(sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                val participant =
                    session.participants.firstOrNull { it.userId == userId }
                        ?: return@inTransaction MutateOutcome.NotParticipant
                if (session.status != TONIGHT_STATUS_PROPOSED || participant.approvalStatus != TONIGHT_APPROVAL_PENDING) {
                    return@inTransaction MutateOutcome.NotPending
                }

                connection.setTonightParticipantApproval(sessionId, userId, TONIGHT_APPROVAL_DECLINED, now)
                connection.setTonightSessionStatus(sessionId, TONIGHT_STATUS_DECLINED)

                val updated =
                    connection.loadTonightSession(sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }

internal suspend fun DataSource.endTonightSession(
    sessionId: UUID,
    userId: UUID,
    now: Instant,
): MutateOutcome =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val session =
                    connection.lockTonightSession(sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                if (session.participants.none { it.userId == userId }) {
                    return@inTransaction MutateOutcome.NotParticipant
                }
                // T2: a scheduled session can be cancelled before it starts (same endpoint).
                if (session.status !in setOf(TONIGHT_STATUS_PROPOSED, TONIGHT_STATUS_SCHEDULED, TONIGHT_STATUS_ACTIVE)) {
                    return@inTransaction MutateOutcome.SessionNotFound
                }

                connection
                    .prepareStatement(
                        "UPDATE tonight_sessions SET status = 'ended', ended_at = ? WHERE id = ?",
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setObject(2, sessionId)
                        statement.executeUpdate()
                    }

                val updated =
                    connection.loadTonightSession(sessionId)
                        ?: return@inTransaction MutateOutcome.SessionNotFound
                MutateOutcome.Updated(updated)
            }
        }
    }
