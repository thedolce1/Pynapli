package com.pynapli.server.swipe

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Per-instance [SwipeCandidatePoolCache] (S2-5): tests, single-instance deployments, and the decoded
 * copy in front of Redis ([RedisSwipeCandidatePoolCache]). A pool expires [ttl] after it was read from
 * the database (`loadedAtMillis`), wherever it came from. Single-flight per key: concurrent misses on
 * one key wait for one load. At most [maxEntries] pools; every store evicts the expired ones, then
 * (still full) the oldest. A pool is about 60 bytes a candidate in memory, so 64 pools of 5,000 are
 * about 20 MB.
 */
class InMemorySwipeCandidatePoolCache(
    private val ttl: Duration,
    private val maxEntries: Int,
) : SwipeCandidatePoolCache {
    private val pools = ConcurrentHashMap<SwipePoolKey, CachedPool>()
    private val inFlight = ConcurrentHashMap<SwipePoolKey, CompletableFuture<SwipeCandidatePool>>()

    override fun isEnabled(): Boolean = !ttl.isZero && !ttl.isNegative && maxEntries > 0

    override fun load(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool {
        if (!isEnabled()) return loader()
        val now = Instant.now()
        pools[key]?.let { cached ->
            if (cached.expiresAt.isAfter(now)) return cached.pool
            pools.remove(key, cached)
        }

        val newFuture = CompletableFuture<SwipeCandidatePool>()
        val existingFuture = inFlight.putIfAbsent(key, newFuture)
        if (existingFuture != null) {
            // Bounded (S2-5 review): each waiter holds a DB connection, so a load stuck behind a slow
            // Redis or database must not pile requests up; past the wait, load for this request alone.
            return try {
                existingFuture.get(SINGLE_FLIGHT_WAIT_MILLIS, TimeUnit.MILLISECONDS)
            } catch (error: ExecutionException) {
                throw (error.cause ?: error)
            } catch (_: TimeoutException) {
                loader()
            }
        }

        try {
            val loaded = loader()
            val expiresAt = Instant.ofEpochMilli(loaded.loadedAtMillis).plus(ttl)
            if (expiresAt.isAfter(now)) {
                evict(now)
                pools[key] = CachedPool(loaded, expiresAt)
            }
            newFuture.complete(loaded)
            return loaded
        } catch (error: Throwable) {
            newFuture.completeExceptionally(error)
            throw error
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    /** Test and metrics hook: how many pools are held now. */
    internal fun size(): Int = pools.size

    private fun evict(now: Instant) {
        // Every store drops expired pools (each can be hundreds of KB), then the oldest while full.
        pools.entries.removeIf { (_, cached) -> !cached.expiresAt.isAfter(now) }
        while (pools.size >= maxEntries) {
            val oldest = pools.entries.minByOrNull { it.value.expiresAt } ?: break
            pools.remove(oldest.key, oldest.value)
        }
    }

    private companion object {
        /** How long a concurrent miss waits for the key's in-flight load before loading itself. */
        const val SINGLE_FLIGHT_WAIT_MILLIS = 2_000L
    }

    private class CachedPool(
        val pool: SwipeCandidatePool,
        val expiresAt: Instant,
    )
}
