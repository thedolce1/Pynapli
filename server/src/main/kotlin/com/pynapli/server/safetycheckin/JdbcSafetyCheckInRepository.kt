package com.pynapli.server.safetycheckin

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.db.withConnection
import java.sql.Connection
import java.sql.ResultSet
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
                        id, user_id, tonight_session_id, display_name, message_key, share_with_partner,
                        share_area, time_zone, status, last_check_in_at, check_in_due_at, created_at, ends_at, nickname
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, share.id)
                    statement.setObject(2, share.userId)
                    statement.setObject(3, share.tonightSessionId)
                    statement.setString(4, share.displayName)
                    statement.setString(5, share.messageKey)
                    statement.setBoolean(6, share.shareWithPartner)
                    statement.setBoolean(7, share.shareArea)
                    statement.setString(8, share.timeZone)
                    statement.setTimestamp(9, Timestamp.from(share.now))
                    statement.setTimestamp(10, Timestamp.from(share.checkInDueAt))
                    statement.setTimestamp(11, Timestamp.from(share.now))
                    statement.setTimestamp(12, Timestamp.from(share.endsAt))
                    statement.setString(13, share.nickname)
                    statement.executeUpdate()
                }
                share.contacts.forEach { contact ->
                    prepareStatement(
                        """
                        INSERT INTO safety_share_contacts (id, share_id, label, email_sealed, email_hash, token_hash, token_sealed, created_at, key_version)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, contact.id)
                        statement.setObject(2, share.id)
                        statement.setString(3, contact.label)
                        statement.setBytes(4, contact.emailSealed)
                        statement.setString(5, contact.emailHash)
                        statement.setString(6, contact.tokenHash)
                        statement.setBytes(7, contact.tokenSealed)
                        statement.setTimestamp(8, Timestamp.from(share.now))
                        statement.setInt(9, contact.keyVersion)
                        statement.executeUpdate()
                    }
                    prepareStatement(
                        """
                        INSERT INTO safety_email_outbox (id, contact_id, kind, idempotency_key, next_attempt_at, created_at)
                        VALUES (?, ?, 'invite', ?, ?, ?)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, UUID.randomUUID())
                        statement.setObject(2, contact.id)
                        statement.setString(3, "invite:${contact.id}")
                        statement.setTimestamp(4, Timestamp.from(share.now))
                        statement.setTimestamp(5, Timestamp.from(share.now))
                        statement.executeUpdate()
                    }
                }
                val inserted = checkNotNull(liveShareRow(this, share.userId, share.now, forUpdate = false))
                SafetyCheckInRepository.InsertOutcome.Inserted(inserted.withContacts(this))
            }
        }

    override suspend fun findLiveShareForUser(
        userId: UUID,
        now: Instant,
    ): SafetyShareRecord? =
        dataSource.withConnection { connection ->
            liveShareRow(connection, userId, now, forUpdate = false)?.withContacts(connection)
        }

    override suspend fun checkIn(
        userId: UUID,
        now: Instant,
        nextDueAt: Instant,
    ): SafetyCheckInOutcome? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val before = liveShareRow(this, userId, now, forUpdate = true) ?: return@inTransaction null
                val wasOverdue = before.overdueNotifiedFor != null && before.overdueNotifiedFor == before.checkInDueAt
                prepareStatement("UPDATE safety_shares SET last_check_in_at = ?, check_in_due_at = ? WHERE id = ?").use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setTimestamp(2, Timestamp.from(nextDueAt))
                    statement.setObject(3, before.id)
                    statement.executeUpdate()
                }
                if (wasOverdue) settleAlert(this, before.id, before.checkInDueAt, now)
                val after = checkNotNull(liveShareRow(this, userId, now, forUpdate = false))
                SafetyCheckInOutcome(share = after.withContacts(this), wasOverdue = wasOverdue, previousDueAt = before.checkInDueAt)
            }
        }

    override suspend fun endShare(
        userId: UUID,
        now: Instant,
    ): SafetyCheckInOutcome? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val before = liveShareRow(this, userId, now, forUpdate = true) ?: return@inTransaction null
                val wasOverdue = before.overdueNotifiedFor != null && before.overdueNotifiedFor == before.checkInDueAt
                prepareStatement("UPDATE safety_shares SET status = 'ended', ended_at = ? WHERE id = ?").use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setObject(2, before.id)
                    statement.executeUpdate()
                }
                // Nothing still waiting goes out once the night is over, except "they're OK" below.
                prepareStatement(
                    """
                    UPDATE safety_email_outbox SET status = 'skipped'
                    WHERE status = 'pending' AND kind <> 'resolved'
                      AND contact_id IN (SELECT id FROM safety_share_contacts WHERE share_id = ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, before.id)
                    statement.executeUpdate()
                }
                if (wasOverdue) settleAlert(this, before.id, before.checkInDueAt, now)
                SafetyCheckInOutcome(
                    share = before.copy(status = "ended").withContacts(this),
                    wasOverdue = wasOverdue,
                    previousDueAt = before.checkInDueAt,
                )
            }
        }

    override suspend fun revokeContact(
        userId: UUID,
        contactId: UUID,
        now: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val updated =
                    prepareStatement(
                        """
                        UPDATE safety_share_contacts c SET revoked_at = COALESCE(c.revoked_at, ?)
                        FROM safety_shares s
                        WHERE c.id = ? AND s.id = c.share_id AND s.user_id = ? AND s.status = 'active'
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setObject(2, contactId)
                        statement.setObject(3, userId)
                        statement.executeUpdate()
                    }
                if (updated > 0) skipPendingFor(this, contactId)
                updated > 0
            }
        }

    override suspend fun anyOptedOut(
        userId: UUID,
        versionedHashes: Collection<Pair<Int, String>>,
    ): Boolean {
        if (versionedHashes.isEmpty()) return false
        return dataSource.withConnection { connection ->
            val versions = connection.createArrayOf("int4", versionedHashes.map { it.first }.toTypedArray())
            val hashes = connection.createArrayOf("text", versionedHashes.map { it.second }.toTypedArray())
            connection
                .prepareStatement(
                    """
                    WITH candidates AS (SELECT * FROM unnest(?::int4[], ?::text[]) AS c(key_version, email_hash))
                    SELECT EXISTS (
                        SELECT 1 FROM candidates c
                        WHERE EXISTS (
                                  SELECT 1 FROM safety_global_opt_outs g
                                  WHERE g.key_version = c.key_version AND g.email_hash = c.email_hash
                              )
                           OR EXISTS (
                                  SELECT 1 FROM safety_contact_opt_outs o
                                  WHERE o.user_id = ? AND o.key_version = c.key_version AND o.email_hash = c.email_hash
                              )
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setArray(1, versions)
                    statement.setArray(2, hashes)
                    statement.setObject(3, userId)
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }
    }

    override suspend fun findActivePartner(userId: UUID): UUID? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT $PARTNER_SUBQUERY AS partner_user_id").use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, userId)
                statement.setObject(3, userId)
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
                    WHERE s.status = 'active' AND s.ends_at > ? AND s.share_with_partner
                      AND s.user_id = $PARTNER_SUBQUERY
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(now))
                    statement.setObject(2, viewerUserId)
                    statement.setObject(3, viewerUserId)
                    statement.setObject(4, viewerUserId)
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
                            // centre sits half a cell past the first cell centre. No timestamp is read:
                            // when the member last reported a location is not the contacts' business.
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

    /**
     * Whether the member's current Playing Tonight session shows them at city precision ("Just my
     * city", Tonight T1: `tonight_sessions.location_precision`, V137). The area then names the city
     * instead of the 2 km zone. T1 may not be deployed with this slice: a database without the column
     * (SQLSTATE 42703) answers "no", so the zone is used.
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
                        WHERE p.user_id = ? AND ts.status IN ('proposed', 'active')
                        ORDER BY ts.created_at DESC
                        LIMIT 1
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.executeQuery().use { rs -> rs.next() && rs.getString(1).equals(CITY_PRECISION, ignoreCase = true) }
                    }
            } catch (error: java.sql.SQLException) {
                if (error.sqlState == UNDEFINED_COLUMN) false else throw error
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
                    RETURNING s.id, s.user_id, s.share_with_partner, s.check_in_due_at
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
            connection.inTransaction {
                val claims =
                    prepareStatement(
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
                        RETURNING s.id, s.user_id, s.share_with_partner, s.check_in_due_at
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setTimestamp(2, Timestamp.from(now.minus(grace)))
                        statement.setInt(3, limit)
                        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDueClaim()) } }
                    }
                claims.forEach { claim ->
                    prepareStatement(
                        """
                        INSERT INTO safety_email_outbox (id, contact_id, kind, idempotency_key, due_for, next_attempt_at, created_at)
                        SELECT gen_random_uuid(), c.id, 'overdue', 'overdue:' || c.id::text || ':' || ?, ?, ?, ?
                        FROM safety_share_contacts c
                        WHERE c.share_id = ? AND c.revoked_at IS NULL AND c.unsubscribed_at IS NULL AND c.reported_at IS NULL
                          -- At most MAX_ALERTS_PER_CONTACT overdue emails per contact per night.
                          AND (SELECT count(*) FROM safety_email_outbox prior
                               WHERE prior.contact_id = c.id AND prior.kind = 'overdue') < ?
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, claim.dueAt.toEpochMilli().toString())
                        statement.setTimestamp(2, Timestamp.from(claim.dueAt))
                        statement.setTimestamp(3, Timestamp.from(now))
                        statement.setTimestamp(4, Timestamp.from(now))
                        statement.setObject(5, claim.shareId)
                        statement.setInt(6, SafetyCheckInRules.MAX_ALERTS_PER_CONTACT)
                        statement.executeUpdate()
                    }
                }
                claims
            }
        }

    override suspend fun listOverduePushesOwed(limit: Int): List<SafetyDueClaim> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id, user_id, share_with_partner, overdue_notified_for AS check_in_due_at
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

    override suspend fun claimEmailJobs(
        now: Instant,
        staleBefore: Instant,
        limit: Int,
    ): List<SafetyEmailJob> =
        dataSource.withConnection { connection ->
            val claimed =
                connection
                    .prepareStatement(
                        """
                        UPDATE safety_email_outbox o SET status = 'sending', claimed_at = ?, attempts = o.attempts + 1
                        WHERE o.id IN (
                            SELECT id FROM safety_email_outbox
                            WHERE (status = 'pending' AND next_attempt_at <= ?)
                               OR (status = 'sending' AND claimed_at < ?)
                            ORDER BY next_attempt_at
                            LIMIT ?
                            FOR UPDATE SKIP LOCKED
                        )
                        RETURNING o.id, o.kind, o.due_for, o.attempts, o.contact_id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setTimestamp(2, Timestamp.from(now))
                        statement.setTimestamp(3, Timestamp.from(staleBefore))
                        statement.setInt(4, limit)
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        ClaimedEmailRow(
                                            id = rs.getObject("id", UUID::class.java),
                                            kind = rs.getString("kind"),
                                            dueFor = rs.getTimestamp("due_for")?.toInstant(),
                                            attempts = rs.getInt("attempts"),
                                            contactId = rs.getObject("contact_id", UUID::class.java),
                                        ),
                                    )
                                }
                            }
                        }
                    }
            claimed.mapNotNull { row -> loadEmailJob(connection, row) }
        }

    override suspend fun markEmail(
        jobId: UUID,
        status: String,
        now: Instant,
    ) {
        dataSource.withConnection { connection ->
            connection.prepareStatement("UPDATE safety_email_outbox SET status = ?, sent_at = ? WHERE id = ?").use { statement ->
                statement.setString(1, status)
                statement.setTimestamp(2, if (status == "sent") Timestamp.from(now) else null)
                statement.setObject(3, jobId)
                statement.executeUpdate()
            }
        }
    }

    override suspend fun retryEmail(
        jobId: UUID,
        nextAttemptAt: Instant,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("UPDATE safety_email_outbox SET status = 'pending', claimed_at = NULL, next_attempt_at = ? WHERE id = ?")
                .use { statement ->
                    statement.setTimestamp(1, Timestamp.from(nextAttemptAt))
                    statement.setObject(2, jobId)
                    statement.executeUpdate()
                }
        }
    }

    override suspend fun findLink(tokenHash: String): SafetyLinkView? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT c.id AS contact_id,
                           c.revoked_at IS NOT NULL AS contact_revoked,
                           c.unsubscribed_at IS NOT NULL AS contact_unsubscribed,
                           c.reported_at IS NOT NULL AS contact_reported,
                           $SHARE_COLUMNS
                    FROM safety_share_contacts c
                    JOIN safety_shares s ON s.id = c.share_id
                    WHERE c.token_hash = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, tokenHash)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            SafetyLinkView(
                                contactId = rs.getObject("contact_id", UUID::class.java),
                                revoked = rs.getBoolean("contact_revoked"),
                                unsubscribed = rs.getBoolean("contact_unsubscribed"),
                                reported = rs.getBoolean("contact_reported"),
                                share = rs.toShare(),
                            )
                        }
                    }
                }
        }

    override suspend fun unsubscribe(
        tokenHash: String,
        now: Instant,
        everyone: Boolean,
    ): Boolean = stopLink(tokenHash, now, column = "unsubscribed_at", everyone = everyone)

    override suspend fun report(
        tokenHash: String,
        now: Instant,
    ): Boolean = stopLink(tokenHash, now, column = "reported_at")

    private suspend fun stopLink(
        tokenHash: String,
        now: Instant,
        column: String,
        everyone: Boolean = false,
    ): Boolean {
        require(column == "unsubscribed_at" || column == "reported_at")
        return dataSource.withConnection { connection ->
            connection.inTransaction {
                val stopped =
                    prepareStatement(
                        """
                        UPDATE safety_share_contacts c SET $column = COALESCE(c.$column, ?)
                        FROM safety_shares s
                        WHERE c.token_hash = ? AND s.id = c.share_id
                        RETURNING c.id, c.email_hash, c.key_version, s.user_id, s.id AS share_id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(now))
                        statement.setString(2, tokenHash)
                        statement.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                StoppedContact(
                                    contactId = rs.getObject("id", UUID::class.java),
                                    emailHash = rs.getString("email_hash"),
                                    keyVersion = rs.getInt("key_version"),
                                    ownerId = rs.getObject("user_id", UUID::class.java),
                                    shareId = rs.getObject("share_id", UUID::class.java),
                                )
                            }
                        }
                    } ?: return@inTransaction false
                prepareStatement(
                    "INSERT INTO safety_contact_opt_outs (user_id, key_version, email_hash, created_at) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                ).use { statement ->
                    statement.setObject(1, stopped.ownerId)
                    statement.setInt(2, stopped.keyVersion)
                    statement.setString(3, stopped.emailHash)
                    statement.setTimestamp(4, Timestamp.from(now))
                    statement.executeUpdate()
                }
                if (everyone) {
                    prepareStatement(
                        "INSERT INTO safety_global_opt_outs (key_version, email_hash, created_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    ).use { statement ->
                        statement.setInt(1, stopped.keyVersion)
                        statement.setString(2, stopped.emailHash)
                        statement.setTimestamp(3, Timestamp.from(now))
                        statement.executeUpdate()
                    }
                }
                if (column == "reported_at") recordReport(this, stopped, now)
                val contactId = stopped.contactId
                skipPendingFor(this, contactId)
                true
            }
        }
    }

    override suspend fun findProfileIdentity(userId: UUID): SafetyProfileIdentity? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("SELECT display_name, face_photo_verified_at IS NOT NULL AS photo_verified FROM profiles WHERE user_id = ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            rs.getString("display_name")?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
                                SafetyProfileIdentity(displayName = name.take(80), photoVerified = rs.getBoolean("photo_verified"))
                            }
                        }
                    }
                }
        }

    override suspend fun countContactReportsSince(
        userId: UUID,
        since: Instant,
    ): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("SELECT count(*) FROM safety_contact_reports WHERE user_id = ? AND created_at >= ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, Timestamp.from(since))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        }

    // ── helpers ────────────────────────────────────────────────────────────────

    /**
     * A contact reported the link: a durable row that outlives the night's purge (it counts toward the
     * automatic suspension of the member's email contacts) and a system report in the existing
     * moderation queue (`safety_reports`, source 'system', target 'session'), keyed by a hash of the
     * share id so the queue never holds the id of a night that is about to be purged.
     */
    private fun recordReport(
        connection: Connection,
        stopped: StoppedContact,
        now: Instant,
    ) {
        val shareRef = SafetyContactCrypto.tokenHash("safety-share:${stopped.shareId}")
        connection
            .prepareStatement("INSERT INTO safety_contact_reports (id, user_id, share_ref, created_at) VALUES (?, ?, ?, ?)")
            .use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, stopped.ownerId)
                statement.setString(3, shareRef)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, target_id, category, note, source, created_at)
                VALUES (?, ?, ?, 'session', ?, 'other', ?, 'system', ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, stopped.ownerId)
                statement.setObject(3, stopped.ownerId)
                statement.setString(4, shareRef)
                statement.setString(5, SAFETY_CONTACT_REPORT_NOTE)
                statement.setTimestamp(6, Timestamp.from(now))
                statement.executeUpdate()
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

    private fun SafetyShareRecord.withContacts(connection: Connection): SafetyShareRecord =
        copy(
            contacts =
                connection
                    .prepareStatement(
                        """
                        SELECT id, share_id, label, revoked_at, unsubscribed_at, reported_at
                        FROM safety_share_contacts WHERE share_id = ? ORDER BY created_at, id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, id)
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        SafetyContactRecord(
                                            id = rs.getObject("id", UUID::class.java),
                                            shareId = rs.getObject("share_id", UUID::class.java),
                                            label = rs.getString("label"),
                                            revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                                            unsubscribedAt = rs.getTimestamp("unsubscribed_at")?.toInstant(),
                                            reportedAt = rs.getTimestamp("reported_at")?.toInstant(),
                                        ),
                                    )
                                }
                            }
                        }
                    },
        )

    /**
     * The member is OK after an alert went out for [dueFor]: an overdue email not sent yet is dropped,
     * and every contact who did get one is queued a "they've checked in" email.
     */
    private fun settleAlert(
        connection: Connection,
        shareId: UUID,
        dueFor: Instant,
        now: Instant,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE safety_email_outbox SET status = 'skipped'
                WHERE kind = 'overdue' AND status = 'pending' AND due_for = ?
                  AND contact_id IN (SELECT id FROM safety_share_contacts WHERE share_id = ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setTimestamp(1, Timestamp.from(dueFor))
                statement.setObject(2, shareId)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO safety_email_outbox (id, contact_id, kind, idempotency_key, due_for, next_attempt_at, created_at)
                SELECT gen_random_uuid(), o.contact_id, 'resolved', 'resolved:' || o.contact_id::text || ':' || ?, o.due_for, ?, ?
                FROM safety_email_outbox o
                WHERE o.kind = 'overdue' AND o.status IN ('sent', 'sending') AND o.due_for = ?
                  AND o.contact_id IN (SELECT id FROM safety_share_contacts WHERE share_id = ?)
                  -- One follow-up per alert, so never more than MAX_ALERTS_PER_CONTACT a night.
                  AND (SELECT count(*) FROM safety_email_outbox prior
                       WHERE prior.contact_id = o.contact_id AND prior.kind = 'resolved') < ?
                ON CONFLICT (idempotency_key) DO NOTHING
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, dueFor.toEpochMilli().toString())
                statement.setTimestamp(2, Timestamp.from(now))
                statement.setTimestamp(3, Timestamp.from(now))
                statement.setTimestamp(4, Timestamp.from(dueFor))
                statement.setObject(5, shareId)
                statement.setInt(6, SafetyCheckInRules.MAX_ALERTS_PER_CONTACT)
                statement.executeUpdate()
            }
    }

    private fun skipPendingFor(
        connection: Connection,
        contactId: UUID,
    ) {
        connection
            .prepareStatement("UPDATE safety_email_outbox SET status = 'skipped' WHERE contact_id = ? AND status = 'pending'")
            .use { statement ->
                statement.setObject(1, contactId)
                statement.executeUpdate()
            }
    }

    private fun loadEmailJob(
        connection: Connection,
        row: ClaimedEmailRow,
    ): SafetyEmailJob? =
        connection
            .prepareStatement(
                """
                SELECT c.email_sealed, c.token_sealed, c.key_version,
                       (c.revoked_at IS NULL AND c.unsubscribed_at IS NULL AND c.reported_at IS NULL) AS contact_active,
                       $SHARE_COLUMNS
                FROM safety_share_contacts c
                JOIN safety_shares s ON s.id = c.share_id
                WHERE c.id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, row.contactId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        SafetyEmailJob(
                            id = row.id,
                            kind = row.kind,
                            dueFor = row.dueFor,
                            attempts = row.attempts,
                            contactId = row.contactId,
                            contactActive = rs.getBoolean("contact_active"),
                            emailSealed = rs.getBytes("email_sealed"),
                            tokenSealed = rs.getBytes("token_sealed"),
                            keyVersion = rs.getInt("key_version"),
                            share = rs.toShare(),
                        )
                    }
                }
            }

    private fun ResultSet.toShare(): SafetyShareRecord =
        SafetyShareRecord(
            id = getObject("share_id_col", UUID::class.java),
            userId = getObject("share_user_id", UUID::class.java),
            tonightSessionId = getObject("tonight_session_id", UUID::class.java),
            displayName = getString("display_name"),
            nickname = getString("nickname"),
            messageKey = getString("message_key"),
            shareWithPartner = getBoolean("share_with_partner"),
            shareArea = getBoolean("share_area"),
            timeZone = getString("time_zone"),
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
            shareWithPartner = getBoolean("share_with_partner"),
            dueAt = getTimestamp("check_in_due_at").toInstant(),
        )

    private data class StoppedContact(
        val contactId: UUID,
        val emailHash: String,
        val keyVersion: Int,
        val ownerId: UUID,
        val shareId: UUID,
    )

    private data class ClaimedEmailRow(
        val id: UUID,
        val kind: String,
        val dueFor: Instant?,
        val attempts: Int,
        val contactId: UUID,
    )

    private companion object {
        const val CITY_PRECISION = "city"
        const val UNDEFINED_COLUMN = "42703"

        const val SAFETY_CONTACT_REPORT_NOTE =
            "Safety check-in: an email contact reported this member's check-in link as unwanted or abusive " +
                "(\"I don't know this person / report abuse\"). Two in 30 days suspend the member's email contacts."

        // Aliased so joins with safety_share_contacts (which has its own id/created_at) stay unambiguous.
        const val SHARE_COLUMNS =
            "s.id AS share_id_col, s.user_id AS share_user_id, s.tonight_session_id, s.display_name, s.nickname, s.message_key, " +
                "s.share_with_partner, s.share_area, s.time_zone, s.status AS share_status, s.last_check_in_at, " +
                "s.check_in_due_at, s.overdue_notified_for, s.created_at AS share_created_at, s.ends_at"

        // The member's current linked partner (three ? for the same user id), as Playing Tonight reads it.
        const val PARTNER_SUBQUERY =
            "(SELECT CASE WHEN l.user_id = ? THEN l.linked_user_id ELSE l.user_id END FROM user_profile_links l " +
                "WHERE l.status = 'active' AND l.unlinked_at IS NULL AND (l.user_id = ? OR l.linked_user_id = ?) " +
                "ORDER BY l.accepted_at DESC NULLS LAST, l.id ASC LIMIT 1)"
    }
}
