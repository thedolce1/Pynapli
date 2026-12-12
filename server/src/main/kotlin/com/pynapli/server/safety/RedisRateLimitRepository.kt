package com.pynapli.server.safety

import com.pynapli.server.dependencies.RedisCache
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.future.await

/**
 * Rate-limit counters in Redis. Async commands awaited cancellably, so a caller's timeout really ends
 * the wait ([RateLimitService] bounds every check this way; SEC-6 review). A blocking call would hold
 * its thread for Lettuce's 60 s default during an outage, whatever timeout wrapped it, and the async
 * futures themselves never time out (Lettuce's command timeouts are off by default).
 */
class RedisRateLimitRepository(
    private val redisCache: RedisCache,
) : RateLimitRepository {
    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter {
        val result =
            redisCache.asyncCommands
                .eval<List<Any>>(
                    RATE_LIMIT_SCRIPT,
                    ScriptOutputType.MULTI,
                    arrayOf(key),
                    windowSeconds.toString(),
                ).await()
        return RateLimitCounter(
            count = result[0].toLongValue(),
            ttlSeconds = result[1].toLongValue().takeIf { it >= 0 } ?: windowSeconds,
        )
    }

    override suspend fun current(key: String): RateLimitCounter? {
        val commands = redisCache.asyncCommands
        val count = commands.get(key).await()?.toLongOrNull() ?: return null
        val ttl = commands.ttl(key).await() ?: -1L
        return RateLimitCounter(count = count, ttlSeconds = ttl.coerceAtLeast(0))
    }

    private fun Any.toLongValue(): Long =
        when (this) {
            is Number -> toLong()
            is String -> toLong()
            else -> error("Unexpected Redis rate-limit script value: $this")
        }

    companion object {
        private val RATE_LIMIT_SCRIPT =
            """
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
                return { count, tonumber(ARGV[1]) }
            end

            local ttl = redis.call('TTL', KEYS[1])
            if ttl < 0 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
                ttl = tonumber(ARGV[1])
            end
            return { count, ttl }
            """.trimIndent()
    }
}
