package com.pynapli.server.testsupport

import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * A live session row for [userId], to bind a test push device to. Since SEC-7 (#6, V189) a device only
 * receives (and only counts for the push gate) while the session that registered it is live: a device
 * without a session never does.
 */
fun DataSource.insertLiveSession(userId: UUID): UUID {
    val sessionId = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO user_sessions (
                    id, user_id, device_id, access_token_hash, refresh_token_hash,
                    platform, app_version, access_expires_at, refresh_expires_at
                )
                VALUES (?, ?, NULL, ?, ?, 'android', '1.0', ?, ?)
                """.trimIndent(),
            ).use { statement ->
                val now = Instant.now()
                statement.setObject(1, sessionId)
                statement.setObject(2, userId)
                statement.setString(3, "test-access-$sessionId")
                statement.setString(4, "test-refresh-$sessionId")
                statement.setTimestamp(5, Timestamp.from(now.plus(Duration.ofHours(1))))
                statement.setTimestamp(6, Timestamp.from(now.plus(Duration.ofDays(30))))
                statement.executeUpdate()
            }
    }
    return sessionId
}
