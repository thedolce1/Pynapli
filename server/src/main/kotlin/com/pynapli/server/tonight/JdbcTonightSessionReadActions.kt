package com.pynapli.server.tonight

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.isTonightPhotoOwnedBy(
    userId: UUID,
    photoAssetId: UUID,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT 1
                    FROM media_assets
                    WHERE id = ?
                      AND owner_user_id = ?
                      AND deleted_at IS NULL
                      -- The session photo is public: only a profile photo may be chosen.
                      AND intended_album_kind = 'profile'
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, photoAssetId)
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
        }
    }

internal suspend fun DataSource.hasActiveOrProposedTonightSession(
    userId: UUID,
    now: Instant,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.hasActiveOrProposedTonightSession(userId, now) }
    }

internal fun Connection.hasActiveOrProposedTonightSession(
    userId: UUID,
    now: Instant,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM tonight_session_participants p
            JOIN tonight_sessions s ON s.id = p.session_id
            WHERE p.user_id = ?
              AND s.status IN ('proposed', 'scheduled', 'active')
              AND s.expires_at > ?
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setTimestamp(2, Timestamp.from(now))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/** SEC-7 (#10): [userId] is in a live or proposed session other than [exceptSessionId]. */
internal fun Connection.hasOtherLiveTonightSession(
    userId: UUID,
    exceptSessionId: UUID,
    now: Instant,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM tonight_session_participants p
            JOIN tonight_sessions s ON s.id = p.session_id
            WHERE p.user_id = ?
              AND s.id <> ?
              AND s.status IN ('proposed', 'scheduled', 'active')
              AND s.expires_at > ?
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, exceptSessionId)
        statement.setTimestamp(3, Timestamp.from(now))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

internal suspend fun DataSource.countTonightSessionsCreatedSince(
    userId: UUID,
    since: Instant,
): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.countTonightSessionsCreatedSince(userId, since) }
    }

internal fun Connection.countTonightSessionsCreatedSince(
    userId: UUID,
    since: Instant,
): Int =
    prepareStatement(
        """
        SELECT COUNT(*)
        FROM tonight_sessions
        WHERE created_by_user_id = ?
          AND created_at > ?
          AND status <> 'declined'
          -- T2: a planned session counts when it is created, like any other. It is listed as a
          -- "Later" row from then on, so refunding a cancel would give free, unlimited feed presence.
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setTimestamp(2, Timestamp.from(since))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getInt(1)
        }
    }

internal suspend fun DataSource.findActiveTonightLinkedPartner(userId: UUID): UUID? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT CASE WHEN user_id = ? THEN linked_user_id ELSE user_id END AS partner_user_id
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
                        if (!rs.next()) null else rs.getObject("partner_user_id", UUID::class.java)
                    }
                }
        }
    }

internal suspend fun DataSource.findTonightSessionById(sessionId: UUID): TonightSession? =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.loadTonightSession(sessionId) }
    }

internal suspend fun DataSource.findCurrentTonightSessionForUser(
    userId: UUID,
    now: Instant,
): TonightSession? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            val sessionId =
                connection
                    .prepareStatement(
                        """
                        SELECT s.id
                        FROM tonight_sessions s
                        JOIN tonight_session_participants p ON p.session_id = s.id
                        WHERE p.user_id = ?
                          AND s.status IN ('proposed', 'scheduled', 'active')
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
            connection.loadTonightSession(sessionId, withDisplayNames = true)
        }
    }

internal suspend fun DataSource.expireStaleTonightSessions(now: Instant): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE tonight_sessions
                    SET status = 'expired'
                    WHERE status IN ('proposed', 'scheduled', 'active')
                      AND expires_at <= ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.executeUpdate()
                }
        }
    }

/**
 * T2: flip scheduled sessions whose start has come to 'active' (started_at = starts_at, the window was
 * already counted from it). `status = 'scheduled' AND starts_at <= now` is the idempotency guard: a
 * second sweep, a second replica or a concurrent read finds nothing left to flip. [onlySessionId]
 * narrows it to one session (a read of the owner's own session). Returns each flipped session with
 * its participants.
 */
internal suspend fun DataSource.activateDueScheduledTonightSessions(
    now: Instant,
    onlySessionId: UUID?,
): List<TonightSessionRepository.TonightActivatedSession> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            val activated =
                connection
                    .prepareStatement(
                        """
                        UPDATE tonight_sessions
                        SET status = 'active',
                            started_at = starts_at
                        WHERE status = 'scheduled'
                          AND starts_at <= ?
                          AND expires_at > ?
                          AND (?::uuid IS NULL OR id = ?::uuid)
                        RETURNING id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setTimestamp(2, Timestamp.from(now))
                        if (onlySessionId == null) {
                            statement.setNull(3, java.sql.Types.OTHER)
                            statement.setNull(4, java.sql.Types.OTHER)
                        } else {
                            statement.setObject(3, onlySessionId)
                            statement.setObject(4, onlySessionId)
                        }
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) add(rs.getObject("id", UUID::class.java))
                            }
                        }
                    }
            if (activated.isEmpty()) return@use emptyList<TonightSessionRepository.TonightActivatedSession>()
            val participants = connection.loadTonightParticipantsBySession(activated)
            activated.map { id ->
                TonightSessionRepository.TonightActivatedSession(
                    sessionId = id,
                    participantUserIds = participants[id].orEmpty().toList(),
                )
            }
        }
    }

/** T2: the photo-verification gate for "verified only" (the Grid "Face photo verified" column). */
internal suspend fun DataSource.isTonightOwnerPhotoVerified(userId: UUID): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM profiles WHERE user_id = ? AND face_photo_verified_at IS NOT NULL)",
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getBoolean(1)
                    }
                }
        }
    }
