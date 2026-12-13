package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.viewerTokenIfTargeted
import com.pynapli.server.db.withConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.postgresql.PGStatement
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

class JdbcActivityRepository(
    private val dataSource: DataSource,
    private val profileViewCooldown: Duration = Duration.ofMinutes(30),
    private val flirtCooldown: Duration = Duration.ofMinutes(15),
    private val albumRequestCooldown: Duration = Duration.ofHours(24),
    // "Hide from people you know": the recipient's feed and counts leave out anyone hiding from them.
    // Required: dropping it would silently disable the rule. ServerDependencies passes the configured keys.
    private val contactBlockTokens: ContactBlockTokens,
) : ActivityRepository {
    override suspend fun recordProfileView(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (viewerUserId == targetUserId) return@withContext false

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_ELIGIBLE_PROFILE_VIEW_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, viewerUserId)
                    statement.setObject(4, targetUserId)
                    statement.setObject(5, viewerUserId)
                    statement.setObject(6, targetUserId)
                    statement.setString(7, "${profileViewCooldown.toMinutes()} minutes")
                    statement.setString(8, "${profileViewCooldown.toMinutes()} minutes")
                    statement.setString(9, "${profileViewCooldown.toMinutes()} minutes")
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun likesFromAdmits(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        WITH ids AS (SELECT ?::uuid AS actor_id, ?::uuid AS target_id)
                        SELECT (
                            NOT EXISTS (
                                SELECT 1
                                FROM discovery_settings ds
                                WHERE ds.user_id = ids.target_id
                                  AND NOT ${com.pynapli.server.swipe.SwipeMutualMatchSql.likesFromAdmitsSql(settings = "ds", targetId = "ids.target_id", actorId = "ids.actor_id")}
                            )
                            OR EXISTS (
                                SELECT 1 FROM matches m
                                WHERE m.user_a = LEAST(ids.actor_id, ids.target_id)
                                  AND m.user_b = GREATEST(ids.actor_id, ids.target_id)
                            )
                        ) AS admitted
                        FROM ids
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, actorUserId)
                        statement.setObject(2, targetUserId)
                        // likesFromAdmitsSql's one placeholder: the actor's partner's hidden-from set, bound
                        // empty exactly as the Swipe like binds it.
                        statement.setArray(3, connection.createArrayOf("uuid", emptyArray<UUID>()))
                        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean("admitted") }
                    }
            }
        }

    override suspend fun recordFlirt(
        senderUserId: UUID,
        targetUserId: UUID,
        source: String?,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (senderUserId == targetUserId) return@withContext false

            dataSource.connection.use { connection ->
                val eligible =
                    connection.prepareStatement(JdbcActivitySql.FLIRT_ELIGIBILITY_QUERY).use { statement ->
                        statement.setObject(1, senderUserId)
                        statement.setObject(2, targetUserId)
                        statement.executeQuery().use { rs ->
                            rs.next()
                            rs.getBoolean(1)
                        }
                    }
                if (!eligible) return@withContext false

                val metadataJson = source?.let { """{"source":"$it"}""" }
                connection.prepareStatement(JdbcActivitySql.UPSERT_FLIRT_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, senderUserId)
                    statement.setObject(4, targetUserId)
                    statement.setString(5, metadataJson)
                    statement.setString(6, "${flirtCooldown.toMinutes()} minutes")
                    statement.setString(7, "${flirtCooldown.toMinutes()} minutes")
                    statement.setString(8, metadataJson)
                    statement.setString(9, "${flirtCooldown.toMinutes()} minutes")
                    statement.executeUpdate() > 0
                }
            }
        }

    override suspend fun recordAlbumRequest(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (requesterUserId == targetUserId) return@withContext false

            dataSource.connection.use { connection ->
                val eligible =
                    connection.prepareStatement(JdbcActivitySql.ALBUM_REQUEST_ELIGIBILITY_QUERY).use { statement ->
                        statement.setObject(1, requesterUserId)
                        statement.setObject(2, targetUserId)
                        statement.executeQuery().use { rs ->
                            rs.next()
                            rs.getBoolean(1)
                        }
                    }
                if (!eligible) return@withContext false

                connection.prepareStatement(JdbcActivitySql.UPSERT_ALBUM_REQUEST_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, requesterUserId)
                    statement.setObject(4, targetUserId)
                    statement.setString(5, "${albumRequestCooldown.toHours()} hours")
                    statement.setString(6, "${albumRequestCooldown.toHours()} hours")
                    statement.setString(7, "${albumRequestCooldown.toHours()} hours")
                    statement.executeUpdate() > 0
                }
            }
        }

    override suspend fun recordSwipeInterest(
        actorUserId: UUID,
        targetUserId: UUID,
        eventType: String,
        metadataJson: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (actorUserId == targetUserId || eventType !in JdbcActivitySql.SWIPE_INTEREST_EVENT_TYPES) return@withContext false

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_SWIPE_INTEREST_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, actorUserId)
                    statement.setString(4, eventType)
                    statement.setObject(5, targetUserId)
                    statement.setString(6, metadataJson)
                    statement.setObject(7, actorUserId)
                    statement.setObject(8, targetUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun recordMatch(
        recipientUserId: UUID,
        actorUserId: UUID,
        matchId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (recipientUserId == actorUserId) return@withContext false

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_MATCH_ACTIVITY_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, recipientUserId)
                    statement.setObject(3, actorUserId)
                    statement.setObject(4, recipientUserId)
                    statement.setString(5, """{"matchId":"$matchId"}""")
                    statement.setObject(6, actorUserId)
                    statement.setObject(7, recipientUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun recordPartnerChatInvite(
        inviterUserId: UUID,
        inviteeUserId: UUID,
        conversationId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (inviterUserId == inviteeUserId) return@withContext false

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_PARTNER_CHAT_INVITE_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, inviteeUserId)
                    statement.setObject(3, inviterUserId)
                    statement.setObject(4, inviteeUserId)
                    statement.setString(5, """{"conversationId":"$conversationId"}""")
                    statement.setObject(6, inviterUserId)
                    statement.setObject(7, inviteeUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun recordAlbumGranted(
        ownerUserId: UUID,
        requesterUserId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (ownerUserId == requesterUserId) return@withContext false
            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySignalSql.UPSERT_ALBUM_GRANTED_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, requesterUserId)
                    statement.setObject(3, ownerUserId)
                    statement.setObject(4, requesterUserId)
                    statement.setObject(5, requesterUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun recordPsyncSessionEvent(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
        sessionId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (recipientUserId == actorUserId || eventType !in JdbcActivitySql.PSYNC_SESSION_EVENT_TYPES) {
                return@withContext false
            }

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_PSYNC_SESSION_EVENT_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, recipientUserId)
                    statement.setObject(3, actorUserId)
                    statement.setString(4, eventType)
                    statement.setObject(5, actorUserId)
                    statement.setString(6, """{"sessionId":"$sessionId"}""")
                    statement.setObject(7, actorUserId)
                    statement.setObject(8, recipientUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun recordTonightInvite(
        recipientUserId: UUID,
        actorUserId: UUID,
        sessionId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (recipientUserId == actorUserId) return@withContext false

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.UPSERT_TONIGHT_INVITE_QUERY).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, recipientUserId)
                    statement.setObject(3, actorUserId)
                    statement.setObject(4, actorUserId)
                    statement.setString(5, """{"sessionId":"$sessionId"}""")
                    statement.setObject(6, actorUserId)
                    statement.setObject(7, recipientUserId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        }

    override suspend fun listActivity(query: ActivityFeedQuery): List<ActivityEventRecord> =
        dataSource.withConnection { connection ->
            val sql = if (query.revealWindow) JdbcActivityFeedSql.REVEAL_WINDOW_QUERY else JdbcActivitySql.ACTIVITY_FEED_QUERY
            connection.prepareStatement(sql).use { statement ->
                if (query.revealWindow) statement.planWithBoundValues()
                val eventTypeArray = connection.createArrayOf("text", query.eventTypes.toTypedArray())
                statement.setObject(1, query.recipientUserId)
                statement.setObject(2, query.recipientUserId)
                statement.setBoolean(3, query.eventTypes.isEmpty())
                statement.setArray(4, eventTypeArray)
                statement.setArray(5, connection.createArrayOf("text", query.gatedEventTypes.toTypedArray()))
                statement.setArray(6, connection.createArrayOf("uuid", query.revealedEventIds.toTypedArray()))
                statement.setBoolean(7, query.cursor != null)
                statement.setTimestamp(8, query.cursor?.occurredAt?.let { Timestamp.from(it) })
                statement.setTimestamp(9, query.cursor?.occurredAt?.let { Timestamp.from(it) })
                statement.setObject(10, query.cursor?.eventId)
                statement.setString(11, connection.viewerTokenIfTargeted(contactBlockTokens, query.recipientUserId)) // hidden-from rule
                statement.setInt(12, query.limit)
                statement.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(JdbcActivityRowMappers.activityEvent(rs))
                        }
                    }
                }
            }
        }

    override suspend fun getActivitySummary(recipientUserId: UUID): ActivitySummaryRecord = getActivitySummary(recipientUserId, emptySet())

    override suspend fun getActivitySummary(
        recipientUserId: UUID,
        revealedEventIds: Set<UUID>,
    ): ActivitySummaryRecord =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcActivitySql.ACTIVITY_SUMMARY_QUERY).use { statement ->
                statement.setObject(1, recipientUserId)
                statement.setString(2, connection.viewerTokenIfTargeted(contactBlockTokens, recipientUserId)) // hidden-from rule
                // AC-2 badges (capped counts): the reveal window's events, for revealed_flirt_count/revealed_like_count.
                val revealed = connection.createArrayOf("uuid", revealedEventIds.toTypedArray())
                statement.setArray(3, revealed)
                statement.setArray(4, revealed)
                statement.executeQuery().use { rs ->
                    rs.next()
                    JdbcActivityRowMappers.summary(rs)
                }
            }
        }

    override suspend fun markActivityEventsSeen(
        recipientUserId: UUID,
        eventIds: Set<UUID>,
    ): Int =
        withContext(Dispatchers.IO) {
            if (eventIds.isEmpty()) return@withContext 0

            dataSource.connection.use { connection ->
                connection.prepareStatement(JdbcActivitySql.MARK_ACTIVITY_EVENTS_SEEN_QUERY).use { statement ->
                    val eventIdArray = connection.createArrayOf("uuid", eventIds.toTypedArray())
                    statement.setObject(1, recipientUserId)
                    statement.setArray(2, eventIdArray)
                    // A7: a couple card's folded partner is marked too, but only the ids sent are counted.
                    statement.executeQuery().use { rs ->
                        var marked = 0
                        while (rs.next()) {
                            if (rs.getObject("id", UUID::class.java) in eventIds) marked += 1
                        }
                        marked
                    }
                }
            }
        }

    override suspend fun markActivityTabSeen(
        recipientUserId: UUID,
        eventTypes: Set<String>,
        through: java.time.Instant,
    ): Int {
        if (eventTypes.isEmpty()) return 0
        return dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcActivitySql.MARK_ACTIVITY_TAB_SEEN_QUERY).use { statement ->
                statement.setObject(1, recipientUserId)
                statement.setArray(2, connection.createArrayOf("text", eventTypes.toTypedArray()))
                statement.setTimestamp(3, Timestamp.from(through))
                statement.executeUpdate()
            }
        }
    }

    override suspend fun databaseNow(): java.time.Instant =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcActivitySql.DATABASE_NOW_QUERY).use { statement ->
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("now").toInstant()
                }
            }
        }

    override suspend fun dismissActivityEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcActivitySql.DISMISS_ACTIVITY_EVENT_QUERY).use { statement ->
                statement.setObject(1, eventId)
                statement.setObject(2, recipientUserId)
                statement.executeUpdate() > 0
            }
        }

    override suspend fun getAlbumRequestEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): AlbumRequestEventRecord? =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcActivitySql.GET_ALBUM_REQUEST_EVENT_QUERY).use { statement ->
                statement.setObject(1, eventId)
                statement.setObject(2, recipientUserId)
                statement.executeQuery().use { rs ->
                    if (rs.next()) {
                        AlbumRequestEventRecord(
                            eventId = rs.getObject("id", UUID::class.java),
                            ownerUserId = rs.getObject("recipient_user_id", UUID::class.java),
                            requesterUserId = rs.getObject("actor_user_id", UUID::class.java),
                        )
                    } else {
                        null
                    }
                }
            }
        }
}

/**
 * AC-7 (A27): plan this statement with its bound values on every execution (pgjdbc's unnamed statement), never with
 * Postgres's generic plan. Used for REVEAL_WINDOW_QUERY, which runs on every capped feed page and every capped
 * /summary: pgjdbc server-prepares a statement after prepareThreshold (5) executions, and the window's generic plan
 * reads every row of the recipient and sorts them. EXPLAIN ANALYZE on a 5k-view seed: 0.3 ms custom vs ~10 ms
 * generic, growing with how popular the account is. No extra round trip; unwraps through Hikari's statement proxy.
 */
private fun PreparedStatement.planWithBoundValues() {
    unwrap(PGStatement::class.java).prepareThreshold = 0
}
