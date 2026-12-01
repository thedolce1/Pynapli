package com.pynapli.server.presence

import com.pynapli.server.db.withConnection
import com.pynapli.server.grid.GridActivitySql
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Durable "last active" signal behind the coarse last-seen buckets (V106). The timestamp only ever
 * feeds a server-side bucket; it is never returned to another user.
 */
interface LastActiveRepository {
    suspend fun record(
        userId: UUID,
        at: Instant,
    )

    /** What another person may learn about [userId]'s recent activity, before bucketing. */
    suspend fun lookup(userId: UUID): LastActiveLookup
}

/**
 * [hidden] is true when the person browses incognito: they show no last seen at all. Otherwise
 * [lastActiveAt] is the Grid card's own last activity (`GridActivitySql.lastActiveAt`: the later of
 * `user_last_active` and account creation), so the profile's "last seen" and the card's `activeAgo`
 * always read the same instant (privacy review F4). Session `last_seen_at` is no longer a source.
 */
data class LastActiveLookup(
    val hidden: Boolean,
    val lastActiveAt: Instant?,
)

class JdbcLastActiveRepository(
    private val dataSource: DataSource,
) : LastActiveRepository {
    override suspend fun record(
        userId: UUID,
        at: Instant,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO user_last_active (user_id, last_active_at)
                    VALUES (?, ?)
                    ON CONFLICT (user_id) DO UPDATE
                    SET last_active_at = EXCLUDED.last_active_at
                    WHERE user_last_active.last_active_at < EXCLUDED.last_active_at
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, Timestamp.from(at))
                    statement.executeUpdate()
                }
        }
    }

    override suspend fun lookup(userId: UUID): LastActiveLookup =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT ds.incognito,
                           ${GridActivitySql.lastActiveAt(user = "la_u", tag = "la")} AS last_active_at
                    FROM discovery_settings ds
                    JOIN users la_u ON la_u.id = ds.user_id
                    WHERE ds.user_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) return@use LastActiveLookup(hidden = true, lastActiveAt = null)
                        val incognito = rs.getBoolean("incognito")
                        LastActiveLookup(
                            hidden = incognito,
                            lastActiveAt = if (incognito) null else rs.getTimestamp("last_active_at")?.toInstant(),
                        )
                    }
                }
        }
}

/**
 * Writes the heartbeat through to [repository] at most once per [minInterval] per user, so a busy
 * Grid session costs one small upsert a minute, not one per query. Best-effort: a failed write is
 * dropped (the next request a minute later writes again).
 */
class LastActiveRecorder(
    private val repository: LastActiveRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val minInterval: Duration = Duration.ofMinutes(1),
) {
    private val lastWritten = ConcurrentHashMap<UUID, Instant>()

    suspend fun record(userId: UUID) {
        val now = clock.instant()
        val previous = lastWritten[userId]
        if (previous != null && Duration.between(previous, now) < minInterval) return
        if (lastWritten.size > MAX_TRACKED_USERS) lastWritten.clear()
        lastWritten[userId] = now
        runCatching { repository.record(userId, now) }
    }

    private companion object {
        const val MAX_TRACKED_USERS = 100_000
    }
}
