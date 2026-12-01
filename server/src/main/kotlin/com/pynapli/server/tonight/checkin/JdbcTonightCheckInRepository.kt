package com.pynapli.server.tonight.checkin

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * JDBC storage for Tonight venue check-ins (T4b). Every time comparison binds the service clock's
 * `now` (never SQL `now()`). Distances are measured from the member's OWN cell
 * (`user_locations.own_geom`), never the public cell or a travel point, and only for a location the
 * device reported (not `travel` or `manual_city`). Nothing here logs.
 */
internal class JdbcTonightCheckInRepository(
    private val dataSource: DataSource,
) : TonightCheckInRepository {
    override suspend fun memberState(userId: UUID): TonightCheckInMember =
        dataSource.withConnection { connection ->
            connection.prepareStatement(MEMBER_SQL).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) {
                        TonightCheckInMember(photoVerified = false, incognito = false)
                    } else {
                        TonightCheckInMember(photoVerified = rs.getBoolean("photo_verified"), incognito = rs.getBoolean("incognito"))
                    }
                }
            }
        }

    override suspend fun liveSessionFor(
        userId: UUID,
        now: Instant,
    ): TonightLiveSession? =
        dataSource.withConnection { connection ->
            val session =
                connection
                    .prepareStatement(
                        """
                        SELECT ts.id, ts.mode, ts.expires_at
                        FROM tonight_sessions ts
                        JOIN tonight_session_participants p ON p.session_id = ts.id
                        WHERE p.user_id = ?
                          AND ts.status = 'active'
                          AND ts.paused_at IS NULL
                          AND ts.expires_at > ?
                        ORDER BY ts.created_at DESC
                        LIMIT 1
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.setTimestamp(2, Timestamp.from(now))
                        statement.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                Triple(
                                    rs.getObject("id", UUID::class.java),
                                    rs.getString("mode"),
                                    rs.getTimestamp("expires_at").toInstant(),
                                )
                            }
                        }
                    } ?: return@withConnection null
            val participants =
                connection
                    .prepareStatement("SELECT user_id FROM tonight_session_participants WHERE session_id = ? ORDER BY user_id")
                    .use { statement ->
                        statement.setObject(1, session.first)
                        statement.executeQuery().use { rs ->
                            buildList { while (rs.next()) add(rs.getObject("user_id", UUID::class.java)) }
                        }
                    }
            TonightLiveSession(
                sessionId = session.first,
                mode = session.second,
                expiresAt = session.third,
                participantUserIds = participants,
            )
        }

    override suspend fun venueReach(
        userId: UUID,
        venueId: UUID,
        radiusMeters: Double,
    ): TonightVenueReach = dataSource.withConnection { connection -> connection.reach(userId, venueId, radiusMeters) }

    override suspend fun insert(checkIn: NewTonightCheckIn): TonightCheckInInsertOutcome =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // The session row's lock serialises a double tap, the partner and an end racing this.
                val previousVerifiedOnly =
                    prepareStatement(
                        "SELECT verified_only, status, paused_at, expires_at FROM tonight_sessions WHERE id = ? FOR UPDATE",
                    ).use { statement ->
                        statement.setObject(1, checkIn.sessionId)
                        statement.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                val live =
                                    rs.getString("status") == "active" &&
                                        rs.getTimestamp("paused_at") == null &&
                                        rs.getTimestamp("expires_at").toInstant().isAfter(checkIn.checkedInAt)
                                if (live) rs.getBoolean("verified_only") else null
                            }
                        }
                    } ?: return@inTransaction TonightCheckInInsertOutcome.NoLiveSession
                val existing =
                    prepareStatement("SELECT 1 FROM tonight_venue_check_ins WHERE session_id = ?").use { statement ->
                        statement.setObject(1, checkIn.sessionId)
                        statement.executeQuery().use { rs -> rs.next() }
                    }
                if (existing) return@inTransaction TonightCheckInInsertOutcome.AlreadyActive
                when (reach(checkIn.ownerUserId, checkIn.venueId, checkIn.radiusMeters)) {
                    TonightVenueReach.NOT_FOUND -> return@inTransaction TonightCheckInInsertOutcome.VenueNotFound
                    TonightVenueReach.TOO_FAR -> return@inTransaction TonightCheckInInsertOutcome.TooFar
                    TonightVenueReach.IN_REACH -> Unit
                }
                prepareStatement(
                    """
                    INSERT INTO tonight_venue_check_ins (
                        session_id, venue_id, owner_user_id, status, partner_approved_at,
                        checked_in_at, visible_from, hard_expires_at, share_venue_with_partner, previous_verified_only
                    ) VALUES (?, ?, ?, ?, NULL, ?, ?, ?, false, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, checkIn.sessionId)
                    statement.setObject(2, checkIn.venueId)
                    statement.setObject(3, checkIn.ownerUserId)
                    statement.setString(4, checkIn.status)
                    statement.setTimestamp(5, Timestamp.from(checkIn.checkedInAt))
                    statement.setTimestamp(6, Timestamp.from(checkIn.visibleFrom))
                    statement.setTimestamp(7, Timestamp.from(checkIn.hardExpiresAt))
                    statement.setBoolean(8, previousVerifiedOnly)
                    statement.executeUpdate()
                }
                // Checked in = verified-only for as long as it lasts (restored when it ends).
                prepareStatement("UPDATE tonight_sessions SET verified_only = true WHERE id = ?").use { statement ->
                    statement.setObject(1, checkIn.sessionId)
                    statement.executeUpdate()
                }
                TonightCheckInInsertOutcome.Inserted
            }
        }

    override suspend fun findForSession(sessionId: UUID): TonightCheckInRecord? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("$RECORD_SELECT WHERE ci.session_id = ?").use { statement ->
                statement.setObject(1, sessionId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.toRecord() else null }
            }
        }

    override suspend fun findPendingForPartner(
        userId: UUID,
        now: Instant,
    ): TonightCheckInRecord? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    $RECORD_SELECT
                    JOIN tonight_session_participants p ON p.session_id = ci.session_id AND p.user_id = ?
                    WHERE ci.status = 'pending_partner'
                      AND ci.owner_user_id <> ?
                      AND ts.status = 'active'
                      AND ts.expires_at > ?
                    ORDER BY ci.checked_in_at DESC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.setTimestamp(3, Timestamp.from(now))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.toRecord() else null }
                }
        }

    override suspend fun approve(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE tonight_venue_check_ins ci
                    SET status = 'live',
                        partner_approved_at = ?,
                        -- The same delay again from the approval, so approving never makes them visible at once.
                        visible_from = ?::timestamptz + (ci.visible_from - ci.checked_in_at)
                    WHERE ci.session_id = ?
                      AND ci.status = 'pending_partner'
                      AND ci.owner_user_id <> ?
                      AND EXISTS (
                          SELECT 1 FROM tonight_session_participants p
                          WHERE p.session_id = ci.session_id AND p.user_id = ?
                      )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(now))
                    statement.setObject(3, sessionId)
                    statement.setObject(4, userId)
                    statement.setObject(5, userId)
                    statement.executeUpdate() > 0
                }
        }

    override suspend fun decline(userId: UUID): TonightEndedCheckIn? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH gone AS (
                        DELETE FROM tonight_venue_check_ins ci
                        WHERE ci.status = 'pending_partner'
                          AND ci.owner_user_id <> ?
                          AND EXISTS (
                              SELECT 1 FROM tonight_session_participants p
                              WHERE p.session_id = ci.session_id AND p.user_id = ?
                          )
                        RETURNING ci.session_id, ci.owner_user_id, ci.status, ci.checked_in_at, ci.previous_verified_only
                    ),
                    $RESTORE_CTE
                    SELECT session_id, owner_user_id, status, checked_in_at FROM gone
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.toEnded() else null }
                }
        }

    override suspend fun checkOut(userId: UUID): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH gone AS (
                        DELETE FROM tonight_venue_check_ins ci
                        WHERE EXISTS (
                            SELECT 1 FROM tonight_session_participants p
                            WHERE p.session_id = ci.session_id AND p.user_id = ?
                        )
                        RETURNING ci.session_id, ci.previous_verified_only
                    ),
                    $RESTORE_CTE
                    SELECT count(*) AS deleted FROM gone
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt("deleted")
                    }
                }
        }

    override suspend fun setShareWithPartner(
        userId: UUID,
        share: Boolean,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE tonight_venue_check_ins ci
                    SET share_venue_with_partner = ?
                    WHERE EXISTS (
                        SELECT 1 FROM tonight_session_participants p
                        WHERE p.session_id = ci.session_id AND p.user_id = ?
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setBoolean(1, share)
                    statement.setObject(2, userId)
                    statement.executeUpdate() > 0
                }
        }

    override suspend fun rosterGate(
        userId: UUID,
        venueId: UUID,
        now: Instant,
        radiusMeters: Double,
    ): UUID? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT ci.session_id
                    FROM tonight_venue_check_ins ci
                    JOIN tonight_session_participants sp ON sp.session_id = ci.session_id AND sp.user_id = ?
                    JOIN tonight_sessions ts ON ts.id = ci.session_id
                    JOIN tonight_venues v ON v.id = ci.venue_id
                    JOIN user_locations ul ON ul.user_id = sp.user_id
                    JOIN profiles pr ON pr.user_id = sp.user_id
                    LEFT JOIN discovery_settings ds ON ds.user_id = sp.user_id
                    LEFT JOIN account_risk_states risk ON risk.user_id = sp.user_id
                    WHERE ci.venue_id = ?
                      AND ci.status = 'live'
                      AND ci.visible_from <= ?
                      AND ci.hard_expires_at > ?
                      AND ts.status = 'active'
                      AND ts.paused_at IS NULL
                      AND ts.expires_at > ?
                      AND v.status = 'active'
                      AND $OWN_CELL_SOURCE
                      AND ST_DWithin(ul.own_geom, v.geom, ?)
                      AND pr.face_photo_verified_at IS NOT NULL
                      AND COALESCE(ds.incognito, false) = false
                      AND COALESCE(risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
                      -- Reciprocal: only someone the roster itself could list may read it (the feed's
                      -- own session and owner gates: map opt-in, visible profile, grid-visible, the
                      -- travel opt-out).
                      AND ts.map_visible = true
                      AND pr.visibility_status = 'visible'
                      AND COALESCE(ds.grid_visible, false) = true
                      AND (
                          COALESCE(ds.visible_while_traveling, false) = true
                          OR NOT EXISTS (
                              SELECT 1 FROM travel_locations tl
                              WHERE tl.user_id = sp.user_id AND tl.status = 'active' AND tl.active_until IS NULL
                          )
                      )
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, venueId)
                    statement.setTimestamp(3, Timestamp.from(now))
                    statement.setTimestamp(4, Timestamp.from(now))
                    statement.setTimestamp(5, Timestamp.from(now))
                    statement.setDouble(6, radiusMeters)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getObject("session_id", UUID::class.java) else null }
                }
        }

    override suspend fun sweep(
        now: Instant,
        radiusMeters: Double,
        pendingTtl: Duration,
    ): List<TonightEndedCheckIn> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH doomed AS (
                        SELECT ci.session_id
                        FROM tonight_venue_check_ins ci
                        JOIN tonight_sessions ts ON ts.id = ci.session_id
                        JOIN tonight_venues v ON v.id = ci.venue_id
                        WHERE ts.status <> 'active'
                           OR ts.expires_at <= ?
                           OR ci.hard_expires_at <= ?
                           OR v.status <> 'active'
                           OR (ci.status = 'pending_partner' AND ci.checked_in_at <= ?)
                           -- Whoever has to be there (the proposer; every participant once live) must
                           -- still be: reported own cell near the venue, photo-verified, not incognito,
                           -- not risk-restricted.
                           OR EXISTS (
                               SELECT 1
                               FROM tonight_session_participants sp
                               LEFT JOIN user_locations ul ON ul.user_id = sp.user_id
                               LEFT JOIN profiles pr ON pr.user_id = sp.user_id
                               LEFT JOIN discovery_settings ds ON ds.user_id = sp.user_id
                               LEFT JOIN account_risk_states risk ON risk.user_id = sp.user_id
                               WHERE sp.session_id = ci.session_id
                                 AND (ci.status = 'live' OR sp.user_id = ci.owner_user_id)
                                 AND (
                                     ul.user_id IS NULL
                                     OR NOT ($OWN_CELL_SOURCE)
                                     OR NOT ST_DWithin(ul.own_geom, v.geom, ?)
                                     OR pr.face_photo_verified_at IS NULL
                                     OR COALESCE(ds.incognito, false)
                                     OR COALESCE(risk.tier, 'clean') IN ('quarantine', 'terminate')
                                 )
                           )
                    ),
                    gone AS (
                        DELETE FROM tonight_venue_check_ins ci
                        USING doomed
                        WHERE ci.session_id = doomed.session_id
                        RETURNING ci.session_id, ci.owner_user_id, ci.status, ci.checked_in_at, ci.previous_verified_only
                    ),
                    $RESTORE_CTE
                    SELECT session_id, owner_user_id, status, checked_in_at FROM gone
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(now))
                    statement.setTimestamp(3, Timestamp.from(now.minus(pendingTtl)))
                    statement.setDouble(4, radiusMeters)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toEnded()) } }
                }
        }

    private fun Connection.reach(
        userId: UUID,
        venueId: UUID,
        radiusMeters: Double,
    ): TonightVenueReach =
        prepareStatement(
            """
            SELECT v.status = 'active' AS listed,
                   COALESCE(ST_DWithin(ul.own_geom, v.geom, ?), false) AS near
            FROM tonight_venues v
            LEFT JOIN user_locations ul
              ON ul.user_id = ?
             AND $OWN_CELL_SOURCE
            WHERE v.id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setDouble(1, radiusMeters)
            statement.setObject(2, userId)
            statement.setObject(3, venueId)
            statement.executeQuery().use { rs ->
                when {
                    !rs.next() || !rs.getBoolean("listed") -> TonightVenueReach.NOT_FOUND
                    !rs.getBoolean("near") -> TonightVenueReach.TOO_FAR
                    else -> TonightVenueReach.IN_REACH
                }
            }
        }

    private fun ResultSet.toRecord(): TonightCheckInRecord =
        TonightCheckInRecord(
            sessionId = getObject("session_id", UUID::class.java),
            venueId = getObject("venue_id", UUID::class.java),
            venueName = getString("venue_name"),
            venueCityName = getString("venue_city_name"),
            ownerUserId = getObject("owner_user_id", UUID::class.java),
            status = getString("status"),
            checkedInAt = getTimestamp("checked_in_at").toInstant(),
            visibleFrom = getTimestamp("visible_from").toInstant(),
            hardExpiresAt = getTimestamp("hard_expires_at").toInstant(),
            sessionExpiresAt = getTimestamp("session_expires_at").toInstant(),
            shareVenueWithPartner = getBoolean("share_venue_with_partner"),
        )

    private fun ResultSet.toEnded(): TonightEndedCheckIn =
        TonightEndedCheckIn(
            sessionId = getObject("session_id", UUID::class.java),
            ownerUserId = getObject("owner_user_id", UUID::class.java),
            status = getString("status"),
            checkedInAt = getTimestamp("checked_in_at").toInstant(),
        )

    companion object {
        /**
         * A location the device reported, read as the member's OWN cell: never a Travel point and
         * never a typed city (`user_locations` alias `ul`).
         */
        const val OWN_CELL_SOURCE = "ul.location_source NOT IN ('travel', 'manual_city')"

        private const val MEMBER_SQL =
            """
            SELECT COALESCE(p.face_photo_verified_at IS NOT NULL, false) AS photo_verified,
                   COALESCE(ds.incognito, false) AS incognito
            FROM (SELECT ?::uuid AS id) me
            LEFT JOIN profiles p ON p.user_id = me.id
            LEFT JOIN discovery_settings ds ON ds.user_id = me.id
            """

        private const val RECORD_SELECT =
            """
            SELECT ci.session_id, ci.venue_id, v.name AS venue_name, v.city_name AS venue_city_name,
                   ci.owner_user_id, ci.status, ci.checked_in_at, ci.visible_from, ci.hard_expires_at,
                   ts.expires_at AS session_expires_at, ci.share_venue_with_partner
            FROM tonight_venue_check_ins ci
            JOIN tonight_venues v ON v.id = ci.venue_id
            JOIN tonight_sessions ts ON ts.id = ci.session_id
            """

        /**
         * After a `gone` CTE that returned `session_id` and `previous_verified_only`: a session that is
         * still live gets back the verified-only choice the check-in overrode. (Executed even though the
         * final SELECT never reads it: PostgreSQL runs every data-modifying CTE.)
         */
        private const val RESTORE_CTE =
            """
            restored AS (
                UPDATE tonight_sessions ts
                SET verified_only = gone.previous_verified_only
                FROM gone
                WHERE ts.id = gone.session_id
                  AND ts.status = 'active'
                RETURNING ts.id
            )
            """
    }
}
