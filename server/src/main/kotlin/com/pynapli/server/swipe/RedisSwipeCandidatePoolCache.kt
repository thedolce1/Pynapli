package com.pynapli.server.swipe

import com.pynapli.server.dependencies.RedisCache
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The two Redis commands the shared pool uses; a seam so tests can fake a failing Redis. */
interface SwipePoolStore {
    fun get(key: String): String?

    fun putWithTtl(
        key: String,
        value: String,
        ttlMillis: Long,
    )
}

/**
 * [SwipePoolStore] over the pool's own Lettuce connection ([RedisCache.swipePoolCommands]). Every call
 * waits at most [timeout] (S2-5 review: the default 60 s command timeout would hold the request's DB
 * connection behind a stuck Redis); a timeout throws, which the cache treats as a miss (fail open). A
 * write is not waited for at all.
 */
class RedisSwipePoolStore(
    private val redisCache: RedisCache,
    private val timeout: Duration = DEFAULT_TIMEOUT,
) : SwipePoolStore {
    override fun get(key: String): String? = redisCache.swipePoolCommands.get(key).get(timeout.toMillis(), TimeUnit.MILLISECONDS)

    override fun putWithTtl(
        key: String,
        value: String,
        ttlMillis: Long,
    ) {
        // Fire and forget: a slow write must not delay the deck that loaded the pool.
        redisCache.swipePoolCommands.psetex(key, ttlMillis, value)
    }

    companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofMillis(200)
    }
}

/**
 * Production [SwipeCandidatePoolCache] (S2-5): one pool per key shared across every API instance
 * through Redis (`swipe:pool:v3:<keyed hash>`, [SwipePoolKey.redisKey]), with a decoded per-instance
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
    maxLocalEntries: Int = 64,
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
 * flags byte (bit 0 boosted, bit 1 couple candidate, bit 2 linked, bit 3 single match, bit 4 admits
 * single, bit 5 admits couple: S2-4a). A wrong version or a malformed blob throws, which the Redis cache
 * treats as a miss (version 2 since S2-4a: a version-1 blob has no mutual-match bits and must never
 * decode as "not linked, no single match"; version 3 since the S2-4a review: a version-2 blob has no
 * "Who can like me" bits and must never decode as "admits nobody").
 */
object SwipePoolCodec {
    private const val VERSION: Byte = 3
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
            buffer.put(
                (
                    (if (row.isBoosted) 1 else 0) or
                        (if (row.coupleCandidate) 2 else 0) or
                        (if (row.linked) 4 else 0) or
                        (if (row.singleMatch) 8 else 0) or
                        (if (row.admitsSingle) 16 else 0) or
                        (if (row.admitsCouple) 32 else 0)
                ).toByte(),
            )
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
        require(count >= 0 && buffer.remaining().toLong() == count.toLong() * ROW_BYTES) { "pool blob length" }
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
                    linked = rowFlags and 4 != 0,
                    singleMatch = rowFlags and 8 != 0,
                    admitsSingle = rowFlags and 16 != 0,
                    admitsCouple = rowFlags and 32 != 0,
                )
            }
        return SwipeCandidatePool(rows = rows, oversize = flags and 1 != 0, loadedAtMillis = loadedAtMillis)
    }
}
