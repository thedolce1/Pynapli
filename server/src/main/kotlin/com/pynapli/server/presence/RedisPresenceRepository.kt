package com.pynapli.server.presence

import com.pynapli.server.dependencies.RedisCache
import com.pynapli.server.profiling.profileBlocking
import io.lettuce.core.SetArgs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Clock
import java.util.UUID

class RedisPresenceRepository(
    private val redisCache: RedisCache,
    private val clock: Clock = Clock.systemUTC(),
    private val random: java.util.Random = java.security.SecureRandom(),
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState =
        withContext(Dispatchers.IO) {
            // One atomic SET ... EX ... GET (Redis 6.2+): refreshes the TTL and returns the previous
            // value, so a missing previous key means this person was offline until now.
            // The lapse itself is jittered at the source (review 2026-12-01): every reader (the stream,
            // the Grid page, profiles, the presence snapshot) sees "went offline" somewhere in a fresh
            // 0-60 s window past the 15 minutes, so polling any of them can't time it to the second.
            val ttlSeconds = ONLINE_TTL_SECONDS + random.nextInt(ONLINE_TTL_JITTER_SECONDS + 1)
            val previous =
                profileBlocking("redis.presence.setGet") {
                    redisCache.commands.setGet(
                        keyFor(userId),
                        clock.instant().toString(),
                        SetArgs.Builder.ex(ttlSeconds.toLong()),
                    )
                }
            PresenceState(online = true, expiresInSeconds = ttlSeconds, cameOnline = previous == null)
        }

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> =
        withContext(Dispatchers.IO) {
            if (userIds.isEmpty()) return@withContext emptySet()

            val uniqueUserIds = userIds.distinct()
            val values =
                profileBlocking("redis.presence.mget") {
                    redisCache.commands.mget(*uniqueUserIds.map { keyFor(it) }.toTypedArray())
                }
            buildSet {
                values.forEachIndexed { index, value ->
                    if (value.hasValue()) add(uniqueUserIds[index])
                }
            }
        }

    override suspend fun clear(userId: UUID) {
        withContext(Dispatchers.IO) {
            profileBlocking("redis.presence.del") { redisCache.commands.del(keyFor(userId)) }
        }
    }

    override suspend fun markPresenceEnded(
        userId: UUID,
        at: java.time.Instant,
    ) {
        withContext(Dispatchers.IO) {
            profileBlocking("redis.presence.endedSet") {
                redisCache.commands.setex(endedKeyFor(userId), ENDED_TOMBSTONE_TTL_SECONDS, at.toString())
            }
        }
    }

    override suspend fun presenceEndedAt(userId: UUID): java.time.Instant? =
        withContext(Dispatchers.IO) {
            profileBlocking("redis.presence.endedGet") { redisCache.commands.get(endedKeyFor(userId)) }
                ?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
        }

    private fun keyFor(userId: UUID): String = "presence:user:$userId"

    private fun endedKeyFor(userId: UUID): String = "presence:ended:$userId"

    companion object {
        /**
         * The green dot holds this long after the last authenticated request, open-socket re-auth
         * tick or heartbeat (GRID_IMPLEMENTATION_SPEC "Presence States"; plan G2: 15 minutes).
         */
        const val ONLINE_TTL_SECONDS = 900

        /** Up to this many extra seconds, drawn afresh on every refresh, so the lapse is never exact. */
        const val ONLINE_TTL_JITTER_SECONDS = 60

        /**
         * How long a logout/deletion tombstone lives: longer than any refresh can sit on the bounded
         * background launcher, short enough to leave no lasting trace.
         */
        const val ENDED_TOMBSTONE_TTL_SECONDS = 120L
    }
}
