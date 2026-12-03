package com.pynapli.server.swipe

import com.pynapli.server.dependencies.RedisCache
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** The two Redis commands the shared pool uses; a seam so tests can fake a failing Redis. */
interface SwipePoolStore {
    fun get(key: String): String?

    fun putWithTtl(
        key: String,
        value: String,
        ttlMillis: Long,
    )
}

/** [SwipePoolStore] over the server's Lettuce connection. */
class RedisSwipePoolStore(
    private val redisCache: RedisCache,
) : SwipePoolStore {
    override fun get(key: String): String? = redisCache.commands.get(key)

    override fun putWithTtl(
        key: String,
        value: String,
        ttlMillis: Long,
    ) {
        redisCache.commands.psetex(key, ttlMillis, value)
    }
}

/**
 * Production [SwipeCandidatePoolCache] (S2-5): one pool per key shared across every API instance
 * through Redis (`swipe:pool:v1:<keyed hash>`, [SwipePoolKey.redisKey]), with a decoded per-instance
 * copy in front ([InMemorySwipeCandidatePoolCache], which also gives per-instance single-flight on a
 * miss; across instances single-flight is best effort: two instances that miss together both load).
 *
 * The local copy expires with the pool's own load time, so a pool is never served more than [ttl] after
 * it was read from the database, whichever instance read it.
 *
 * Fails OPEN: any Redis error, or a blob that does not decode, falls through to the loader, so a Redis
 * outage degrades to per-instance pools, never a broken deck.
 *
 * Value: [SwipePoolCodec], 24 bytes a row before Base64 (32 after): about 160 KB for a 5,000-candidate
 * cell, 640 KB at the default 20,000-row cap.
 */
class RedisSwipeCandidatePoolCache(
    private val store: SwipePoolStore,
    private val ttl: Duration,
    maxLocalEntries: Int = 256,
) : SwipeCandidatePoolCache {
    private val local = InMemorySwipeCandidatePoolCache(ttl, maxLocalEntries)

    override fun isEnabled(): Boolean = !ttl.isZero && !ttl.isNegative

    override fun load(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool = local.load(key) { loadShared(key, loader) }

    private fun loadShared(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool {
        val redisKey = key.redisKey()
        val cached = runCatching { store.get(redisKey) }.getOrNull()
        if (cached != null) {
            val decoded = runCatching { SwipePoolCodec.decode(cached) }.getOrNull()
            if (decoded != null && decoded.loadedAtMillis + ttl.toMillis() > System.currentTimeMillis()) return decoded
        }
        val loaded = loader()
        runCatching { store.putWithTtl(redisKey, SwipePoolCodec.encode(loaded), ttl.toMillis().coerceAtLeast(1L)) }
        return loaded
    }
}

/**
 * Compact binary codec for a [SwipeCandidatePool], Base64 for the String Redis connection. Layout
 * (big-endian): version byte, flags byte (bit 0 oversize), load time (long), row count (int), then per
 * row 24 bytes: id (two longs), relax level, rank tier, base score (a byte each), order band (int),
 * flags byte (bit 0 boosted, bit 1 couple candidate). A wrong version or a malformed blob throws, which
 * the Redis cache treats as a miss.
 */
object SwipePoolCodec {
    private const val VERSION: Byte = 1
    private const val HEADER_BYTES = 1 + 1 + 8 + 4
    private const val ROW_BYTES = 16 + 1 + 1 + 1 + 4 + 1

    fun encode(pool: SwipeCandidatePool): String {
        val buffer = ByteBuffer.allocate(HEADER_BYTES + ROW_BYTES * pool.rows.size)
        buffer.put(VERSION)
        buffer.put((if (pool.oversize) 1 else 0).toByte())
        buffer.putLong(pool.loadedAtMillis)
        buffer.putInt(pool.rows.size)
        pool.rows.forEach { row ->
            buffer.putLong(row.userId.mostSignificantBits)
            buffer.putLong(row.userId.leastSignificantBits)
            buffer.put(row.relaxLevel.toByte())
            buffer.put(row.rankTier.toByte())
            buffer.put(row.baseScore.toByte())
            buffer.putInt(row.orderBand)
            buffer.put(((if (row.isBoosted) 1 else 0) or (if (row.coupleCandidate) 2 else 0)).toByte())
        }
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(blob: String): SwipeCandidatePool {
        val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(blob))
        require(buffer.remaining() >= HEADER_BYTES) { "pool blob too short" }
        require(buffer.get() == VERSION) { "pool blob version" }
        val flags = buffer.get().toInt()
        val loadedAtMillis = buffer.getLong()
        val count = buffer.getInt()
        require(count >= 0 && buffer.remaining() == count * ROW_BYTES) { "pool blob length" }
        val rows =
            List(count) {
                val id = UUID(buffer.getLong(), buffer.getLong())
                val relaxLevel = buffer.get().toInt()
                val rankTier = buffer.get().toInt()
                val baseScore = buffer.get().toInt()
                val orderBand = buffer.getInt()
                val rowFlags = buffer.get().toInt()
                SwipePoolRow(
                    userId = id,
                    relaxLevel = relaxLevel,
                    rankTier = rankTier,
                    baseScore = baseScore,
                    orderBand = orderBand,
                    isBoosted = rowFlags and 1 != 0,
                    coupleCandidate = rowFlags and 2 != 0,
                )
            }
        return SwipeCandidatePool(rows = rows, oversize = flags and 1 != 0, loadedAtMillis = loadedAtMillis)
    }
}
