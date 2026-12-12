package com.pynapli.server.safetycheckin

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.db.withConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSafetyCheckInRepository(
    private val dataSource: DataSource,
) : SafetyCheckInRepository {
    override suspend fun insertShare(share: NewSafetyShare): SafetyCheckInRepository.InsertOutcome =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // Serialise a member's starts: the one-active unique index would otherwise abort the
                // transaction on a double tap instead of answering "already active".
                lockForTransaction("safety-share", share.userId.toString())
                expireForUser(this, share.userId, share.now)
                if (liveShareRow(this, share.userId, share.now, forUpdate = false) != null) {
                    return@inTransaction SafetyCheckInRepository.InsertOutcome.AlreadyActive
                }
                prepareStatement(
                    """
                    INSERT INTO safety_shares (
                        id, user_id, tonight_session_id, display_name, nickname, share_area, status,
                        last_check_in_at, check_in_due_at, created_at, ends_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, share.id)
                    statement.setObject(2, share.userId)
                    statement.setObject(3, share.tonightSessionId)
                    statement.setString(4, share.displayName)
                    statement.setString(5, share.nickname)
                    statement.setBoolean(6, share.shareArea)
                    statement.setTimestamp(7, Timestamp.from(share.now))
                    statement.setTimestamp(8, Timestamp.from(share.checkInDueAt))
                    statement.setTimestamp(9, Timestamp.from(share.now))
                    statement.setTimestamp(10, Timestamp.from(share.endsAt))
                    statement.executeUpdate()
                }
                SafetyCheckInRepository.InsertOutcome.Inserted(checkNotNull(liveShareRow(this, share.userId, share.now, forUpdate = false)))
            }
        }

    override suspend fun findLiveShareForUser(
        userId: UUID,
        now: Instant,
    ): SafetyShareRecord? = dataSource.withConnection { connection -> liveShareRow(connection, userId, now, forUpdate = false) }

    override suspend fun checkIn(
        userId: UUID,
        now: Instant,
        nextDueAt: Instant,
    ): SafetyCheckInOutcome? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val before = liveShareRow(this, userId, now, forUpdate = true) ?: return@inTransaction null
                prepareStatement("UPDATE safety_shares SET last_check_in_at = ?, check_in_due_at = ? WHERE id = ?").use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(nextDueAt))
                    statement.setObject(3, before.id)
                    statement.executeUpdate()
                }
                SafetyCheckInOutcome(
                    share = checkNotNull(liveShareRow(this, userId, now, forUpdate = false)),
                    wasOverdue = before.wasAlerted(),
                    previousDueAt = before.checkInDueAt,
                )
            }
        }

    override suspend fun endShare(
        userId: UUID,
        now: Instant,
    ): SafetyCheckInOutcome? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val before = liveShareRow(this, userId, now, forUpdate = true) ?: return@inTransaction null
                prepareStatement("UPDATE safety_shares SET status = 'ended', ended_at = ? WHERE id = ?").use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setObject(2, before.id)
                    statement.executeUpdate()
                }
                SafetyCheckInOutcome(share = before.copy(status = "ended"), wasOverdue = before.wasAlerted(), previousDueAt = before.checkInDueAt)
            }
        }

    override suspend fun findProfileName(userId: UUID): String? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT display_name FROM profiles WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        rs
                            .getString("display_name")
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.take(80)
                    }
                }
            }
        }

    override suspend fun findActivePartner(userId: UUID): UUID? =
        dataSource.withConnection { connection ->
            // SEC-7 (#4): a block between the partners unlinks them; the block filter is defence in depth.
            connection
                .prepareStatement(
                    """
                    SELECT p.partner_user_id
                    FROM (SELECT $PARTNER_SUBQUERY AS partner_user_id) p
                    WHERE p.partner_user_id IS NOT NULL
                      AND $NOT_BLOCKED_WITH_PARTNER
                    """.trimIndent(),
                ).use { statement ->
                    for (index in 1..5) statement.setObject(index, userId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getObject("partner_user_id", UUID::class.java) else null }
                }
        }

    override suspend fun findSharesWatchedBy(
        viewerUserId: UUID,
        now: Instant,
    ): List<SafetyShareRecord> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT $SHARE_COLUMNS FROM safety_shares s
                    WHERE s.status = 'active' AND s.ends_at > ?
                      AND s.user_id = $PARTNER_SUBQUERY
                      -- SEC-7 (#4): never to someone the sharer blocked, or who blocked them (defence in depth:
                      -- a block between linked partners also unlinks them).
                      AND NOT EXISTS (
                          SELECT 1 FROM user_blocks b
                          WHERE (b.blocker_user_id = s.user_id AND b.blocked_user_id = ?)
                             OR (b.blocker_user_id = ? AND b.blocked_user_id = s.user_id)
                      )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setObject(2, viewerUserId)
                    statement.setObject(3, viewerUserId)
                    statement.setObject(4, viewerUserId)
                    statement.setObject(5, viewerUserId)
                    statement.setObject(6, viewerUserId)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toShare()) } }
                }
        }

    override suspend fun findArea(userId: UUID): SafetyArea? {
        val cityOnly = tonightCityPrecision(userId)
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT pynapli_tonight_zone_x(geom) AS zone_x, pynapli_tonight_zone_y(geom) AS zone_y, city
                    FROM user_locations
                    WHERE user_id = ? AND location_source <> 'travel'
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            // A zone is two 0.01-degree cells per axis (PLAYING_TONIGHT_SPEC "Map"): its
                            // centre sits half a cell past the first cell centre. No timestamp is read.
                            SafetyArea(
                                latitude = (2 * rs.getInt("zone_y") + 0.5) * 0.01,
                                longitude = (2 * rs.getInt("zone_x") + 0.5) * 0.01,
                                cityOnly = cityOnly,
                                city = rs.getString("city")?.trim()?.takeIf { it.isNotEmpty() },
                            )
                        }
                    }
                }
        }
    }

    override suspend fun findSharedVenue(
        userId: UUID,
        now: Instant,
    ): SafetyVenue? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT v.name, v.city_name
                    FROM tonight_venue_check_ins ci
                    JOIN tonight_session_participants p ON p.session_id = ci.session_id AND p.user_id = ?
                    JOIN tonight_sessions ts ON ts.id = ci.session_id
                    JOIN tonight_venues v ON v.id = ci.venue_id
                    WHERE ci.status = 'live'
                      AND ci.share_venue_with_partner = true
                      AND ci.hard_expires_at > ?
                      AND ts.status = 'active'
                      AND ts.expires_at > ?
                      AND v.status = 'active'
                    ORDER BY ci.checked_in_at DESC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, Timestamp.from(now))
                    statement.setTimestamp(3, Timestamp.from(now))
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            SafetyVenue(
                                name = rs.getString("name"),
                                city = rs.getString("city_name")?.trim()?.takeIf { it.isNotEmpty() },
                            )
                        }
                    }
                }
        }

    override suspend fun claimReminders(
        now: Instant,
        lead: Duration,
        limit: Int,
    ): List<SafetyDueClaim> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE safety_shares s SET reminder_sent_for = s.check_in_due_at
                    WHERE s.id IN (
                        SELECT id FROM safety_shares
                        WHERE status = 'active' AND ends_at > ?
                          AND check_in_due_at <= ? AND check_in_due_at > ?
                          AND reminder_sent_for IS DISTINCT FROM check_in_due_at
                        ORDER BY check_in_due_at
                        LIMIT ?
                        FOR UPDATE SKIP LOCKED
                    )
                    RETURNING s.id, s.user_id, s.check_in_due_at
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(now.plus(lead)))
                    statement.setTimestamp(3, Timestamp.from(now))
                    statement.setInt(4, limit)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDueClaim()) } }
                }
        }

    override suspend fun claimOverdue(
        now: Instant,
        grace: Duration,
        limit: Int,
    ): List<SafetyDueClaim> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE safety_shares s SET overdue_notified_for = s.check_in_due_at
                    WHERE s.id IN (
                        SELECT id FROM safety_shares
                        WHERE status = 'active' AND ends_at > ?
                          AND check_in_due_at <= ?
                          AND overdue_notified_for IS DISTINCT FROM check_in_due_at
                        ORDER BY check_in_due_at
                        LIMIT ?
                        FOR UPDATE SKIP LOCKED
                    )
                    RETURNING s.id, s.user_id, s.check_in_due_at
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(now.minus(grace)))
                    statement.setInt(3, limit)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDueClaim()) } }
                }
        }

    override suspend fun listOverduePushesOwed(limit: Int): List<SafetyDueClaim> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id, user_id, overdue_notified_for AS check_in_due_at
                    FROM safety_shares
                    WHERE status = 'active'
                      AND overdue_notified_for IS NOT NULL
                      AND overdue_pushed_for IS DISTINCT FROM overdue_notified_for
                    ORDER BY overdue_notified_for
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setInt(1, limit)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDueClaim()) } }
                }
        }

    override suspend fun markOverduePushed(
        shareId: UUID,
        dueAt: Instant,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("UPDATE safety_shares SET overdue_pushed_for = ? WHERE id = ? AND overdue_notified_for = ?")
                .use { statement ->
                    statement.setTimestamp(1, Timestamp.from(dueAt))
                    statement.setObject(2, shareId)
                    statement.setTimestamp(3, Timestamp.from(dueAt))
                    statement.executeUpdate()
                }
        }
    }

    override suspend fun expireEnded(now: Instant): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("UPDATE safety_shares SET status = 'expired', ended_at = ends_at WHERE status = 'active' AND ends_at <= ?")
                .use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.executeUpdate()
                }
        }

    override suspend fun purgeFinished(before: Instant): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("DELETE FROM safety_shares WHERE status <> 'active' AND COALESCE(ended_at, ends_at) < ?")
                .use { statement ->
                    statement.setTimestamp(1, Timestamp.from(before))
                    statement.executeUpdate()
                }
        }

    // ── helpers ────────────────────────────────────────────────────────────────

    /**
     * Whether the member's current Playing Tonight session shows them at city precision ("Just my
     * city", Tonight T1: `tonight_sessions.location_precision`, V137). The partner's area then names the
     * city instead of the 2 km zone. A database without the column (SQLSTATE 42703) answers "no".
     */
    private suspend fun tonightCityPrecision(userId: UUID): Boolean =
        dataSource.withConnection { connection ->
            try {
                connection
                    .prepareStatement(
                        """
                        SELECT ts.location_precision
                        FROM tonight_sessions ts
                        JOIN tonight_session_participants p ON p.session_id = ts.id
                        WHERE p.user_id = ? AND ts.status IN ('proposed', 'scheduled', 'active')
                        ORDER BY ts.created_at DESC
                        LIMIT 1
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.executeQuery().use { rs -> rs.next() && rs.getString(1).equals(CITY_PRECISION, ignoreCase = true) }
                    }
            } catch (error: SQLException) {
                if (error.sqlState == UNDEFINED_COLUMN) false else throw error
            }
        }

    private fun liveShareRow(
        connection: Connection,
        userId: UUID,
        now: Instant,
        forUpdate: Boolean,
    ): SafetyShareRecord? =
        connection
            .prepareStatement(
                """
                SELECT $SHARE_COLUMNS FROM safety_shares s
                WHERE s.user_id = ? AND s.status = 'active' AND s.ends_at > ?
                ${if (forUpdate) "FOR UPDATE" else ""}
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setTimestamp(2, Timestamp.from(now))
                statement.executeQuery().use { rs -> if (rs.next()) rs.toShare() else null }
            }

    /** A share past its hard end that the worker hasn't swept yet must not block a new night. */
    private fun expireForUser(
        connection: Connection,
        userId: UUID,
        now: Instant,
    ) {
        connection
            .prepareStatement("UPDATE safety_shares SET status = 'expired', ended_at = ends_at WHERE user_id = ? AND status = 'active' AND ends_at <= ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.setTimestamp(2, Timestamp.from(now))
                statement.executeUpdate()
            }
    }

    private fun SafetyShareRecord.wasAlerted(): Boolean = overdueNotifiedFor != null && overdueNotifiedFor == checkInDueAt

    private fun ResultSet.toShare(): SafetyShareRecord =
        SafetyShareRecord(
            id = getObject("share_id_col", UUID::class.java),
            userId = getObject("share_user_id", UUID::class.java),
            tonightSessionId = getObject("tonight_session_id", UUID::class.java),
            displayName = getString("display_name"),
            nickname = getString("nickname"),
            shareArea = getBoolean("share_area"),
            status = getString("share_status"),
            lastCheckInAt = getTimestamp("last_check_in_at").toInstant(),
            checkInDueAt = getTimestamp("check_in_due_at").toInstant(),
            overdueNotifiedFor = getTimestamp("overdue_notified_for")?.toInstant(),
            createdAt = getTimestamp("share_created_at").toInstant(),
            endsAt = getTimestamp("ends_at").toInstant(),
        )

    private fun ResultSet.toDueClaim(): SafetyDueClaim =
        SafetyDueClaim(
            shareId = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            dueAt = getTimestamp("check_in_due_at").toInstant(),
        )

    private companion object {
        const val CITY_PRECISION = "city"
        const val UNDEFINED_COLUMN = "42703"

        const val SHARE_COLUMNS =
            "s.id AS share_id_col, s.user_id AS share_user_id, s.tonight_session_id, s.display_name, s.nickname, " +
                "s.share_area, s.status AS share_status, s.last_check_in_at, s.check_in_due_at, s.overdue_notified_for, " +
                "s.created_at AS share_created_at, s.ends_at"

        // The member's current linked partner (three ? for the same user id), as Playing Tonight reads it.
        const val PARTNER_SUBQUERY =
            "(SELECT CASE WHEN l.user_id = ? THEN l.linked_user_id ELSE l.user_id END FROM user_profile_links l " +
                "WHERE l.status = 'active' AND l.unlinked_at IS NULL AND (l.user_id = ? OR l.linked_user_id = ?) " +
                "ORDER BY l.accepted_at DESC NULLS LAST, l.id ASC LIMIT 1)"

        // No block either way between the member (two ? for their id) and p.partner_user_id.
        const val NOT_BLOCKED_WITH_PARTNER =
            "NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_user_id = ? AND b.blocked_user_id = p.partner_user_id) " +
                "OR (b.blocker_user_id = p.partner_user_id AND b.blocked_user_id = ?))"
    }
}
