package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S2-5 shared candidate pool, the parts that need no database: the Redis codec, the key's canonical
 * form, the eligibility rule and the in-memory cache's TTL, single-flight and bound.
 */
class SwipeCandidatePoolTest {
    private fun row(
        n: Int,
        relaxLevel: Int = 0,
        rankTier: Int = 1,
        baseScore: Int = 0,
        orderBand: Int = 1_000,
        boosted: Boolean = false,
        couple: Boolean = false,
        linked: Boolean = false,
        singleMatch: Boolean = true,
        admitsSingle: Boolean = true,
        admitsCouple: Boolean = true,
    ) = SwipePoolRow(UUID(n.toLong(), n.toLong() * 31), relaxLevel, rankTier, baseScore, orderBand, boosted, couple, linked, singleMatch, admitsSingle, admitsCouple)

    private fun key(
        filters: DiscoveryFilters = DiscoveryFilters(),
        radius: Int = 25_000,
        relaxation: List<SwipeRelaxationStep> = emptyList(),
        cell: Pair<Int, Int> = -7938 to 4365,
        mutual: SwipeMutualMatch = SwipeMutualMatch.NONE,
    ) = SwipePoolKey(cell.first, cell.second, radius, filters, relaxation, mutual)

    @Test
    fun codecRoundTripsEveryField() {
        val pool =
            SwipeCandidatePool(
                rows =
                    listOf(
                        row(1),
                        row(2, relaxLevel = 6, rankTier = 0, baseScore = 1, orderBand = 450_000, boosted = true, couple = true),
                        row(3, rankTier = 2, orderBand = 0),
                        // S2-4a flags, every combination.
                        row(4, linked = true, singleMatch = false),
                        row(5, linked = true, singleMatch = true, couple = true),
                        row(6, linked = false, singleMatch = false),
                        // S2-4a review: the "Who can like me" bits, every combination.
                        row(7, admitsSingle = false, admitsCouple = true),
                        row(8, admitsSingle = true, admitsCouple = false),
                        row(9, admitsSingle = false, admitsCouple = false, linked = true),
                    ),
                oversize = false,
                loadedAtMillis = 1_764_000_000_123L,
            )
        assertEquals(pool, SwipePoolCodec.decode(SwipePoolCodec.encode(pool)))
        val oversize = SwipeCandidatePool(emptyList(), oversize = true, loadedAtMillis = 42L)
        assertEquals(oversize, SwipePoolCodec.decode(SwipePoolCodec.encode(oversize)))
    }

    @Test
    fun codecIsCompactAndRejectsMalformedBlobs() {
        val pool = SwipeCandidatePool(List(5_000) { row(it) }, oversize = false, loadedAtMillis = 1L)
        val blob = SwipePoolCodec.encode(pool)
        // 14 header bytes + 24 a row, Base64: about 160 KB for a 5,000-candidate cell.
        assertEquals(((14 + 24 * 5_000) + 2) / 3 * 4, blob.length)
        assertFailsWith<Exception> { SwipePoolCodec.decode(blob.dropLast(8)) }
        assertFailsWith<Exception> { SwipePoolCodec.decode("not base64 at all!") }
        // Another version is a miss, never a misread.
        val bytes =
            java.util.Base64
                .getDecoder()
                .decode(blob)
        bytes[0] = 9
        assertFailsWith<Exception> {
            SwipePoolCodec.decode(
                java.util.Base64
                    .getEncoder()
                    .encodeToString(bytes),
            )
        }
        // S2-4a: a version-1 blob (written before mutual match, no linked / single-match bits) is a miss,
        // and so is a version-2 blob (no "Who can like me" bits: it must never decode as "admits nobody").
        listOf<Byte>(1, 2).forEach { oldVersion ->
            bytes[0] = oldVersion
            assertFailsWith<Exception> {
                SwipePoolCodec.decode(
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(bytes),
                )
            }
        }
    }

    @Test
    fun keyIsCanonicalOverSetOrder() {
        val a = key(DiscoveryFilters(genders = linkedSetOf("woman", "man"), intents = linkedSetOf("b", "a")))
        val b = key(DiscoveryFilters(genders = linkedSetOf("man", "woman"), intents = linkedSetOf("a", "b")))
        assertEquals(a, b)
        assertEquals(a.canonical(), b.canonical())
        assertEquals(a.redisKey(), b.redisKey())
        assertTrue(a.redisKey().startsWith("swipe:pool:v3:"))
        // Keyed: the name is the prefix and a hex HMAC only, so no cell or filter is readable in it.
        assertTrue(Regex("swipe:pool:v3:[0-9a-f]{40}").matches(a.redisKey()), a.redisKey())
    }

    @Test
    fun everyKeyComponentSplitsThePool() {
        val base = key()
        val variants =
            listOf(
                key(cell = -7937 to 4365),
                key(cell = -7938 to 4366),
                key(radius = 50_000),
                key(DiscoveryFilters(verifiedPreferred = true)),
                key(DiscoveryFilters(minimumAge = 30)),
                key(DiscoveryFilters(withPhotosOnly = true)),
                key(DiscoveryFilters(lifestyleMatchAll = true)),
                key(DiscoveryFilters(boundaryItems = setOf("home_meets"))),
                key(relaxation = listOf(SwipeRelaxationStep("radius", DiscoveryFilters(), 50_000))),
                key(relaxation = listOf(SwipeRelaxationStep("radius", DiscoveryFilters(), 100_000))),
                // S2-4a: the viewer's kinds, looking-for and Everyone switch.
                key(mutual = SwipeMutualMatch.of(listOf("single_man"), emptyList(), showEveryone = false)),
                key(mutual = SwipeMutualMatch.of(listOf("couple"), emptyList(), showEveryone = false)),
                key(mutual = SwipeMutualMatch.of(emptyList(), listOf("couple"), showEveryone = false)),
                key(mutual = SwipeMutualMatch.of(emptyList(), emptyList(), showEveryone = true)),
                // S2-4a review: the liker kinds and the liker-linked switch ("Who can like me").
                key(mutual = SwipeMutualMatch.of(emptyList(), emptyList(), showEveryone = false, likerKinds = listOf("single_man"))),
                key(mutual = SwipeMutualMatch.of(emptyList(), emptyList(), showEveryone = false, likerLinked = true)),
            )
        variants.forEach { variant ->
            assertNotEquals(base, variant)
            assertNotEquals(base.canonical(), variant.canonical(), "$variant")
            assertNotEquals(base.redisKey(), variant.redisKey(), "$variant")
        }
        assertEquals(variants.size, variants.map { it.canonical() }.toSet().size)
    }

    @Test
    fun mutualMatchKeyIsCanonicalAndEveryoneSharesOnePool() {
        val a = key(mutual = SwipeMutualMatch.of(listOf("single_woman", "single_other"), listOf("couple", "single_man"), showEveryone = false))
        val b = key(mutual = SwipeMutualMatch.of(listOf("single_other", "single_woman"), listOf("single_man", "couple", "couple"), showEveryone = false))
        assertEquals(a, b)
        assertEquals(a.canonical(), b.canonical())
        // Under Everyone the looking-for plays no part, so it is blanked and viewers share one pool.
        val everyoneA = key(mutual = SwipeMutualMatch.of(listOf("single_man"), listOf("couple"), showEveryone = true))
        val everyoneB = key(mutual = SwipeMutualMatch.of(listOf("single_man"), listOf("single_woman"), showEveryone = true))
        assertEquals(everyoneA.redisKey(), everyoneB.redisKey())
        assertTrue(SwipeMutualMatch.psync().showEveryone)
        assertEquals(setOf("couple"), SwipeMutualMatch.psync().viewerKinds)
        // Psync: "Who can like me" reads the couple, with no partner gate.
        assertEquals(setOf("couple"), SwipeMutualMatch.psync().likerKinds)
        assertFalse(SwipeMutualMatch.psync().likerLinked)
    }

    @Test
    fun onlyFiltersThatReadTheCandidateAloneArePooled() {
        assertTrue(isSwipePoolEligible(DiscoveryFilters(verifiedPreferred = true, minimumAge = 30), emptyList()))
        listOf(
            DiscoveryFilters(linkedOnly = true),
            DiscoveryFilters(linkedOnly = false),
            DiscoveryFilters(verifiedCouplesOnly = true),
            DiscoveryFilters(partnerGenders = setOf("woman")),
            DiscoveryFilters(partnerVerifiedOnly = true),
            DiscoveryFilters(excludeSingleMen = true),
        ).forEach { filters ->
            assertFalse(isSwipePoolEligible(filters, emptyList()), "$filters")
            assertFalse(isSwipePoolEligible(DiscoveryFilters(), listOf(SwipeRelaxationStep("x", filters, 25_000))), "rung $filters")
        }
    }

    @Test
    fun inMemoryCacheServesUntilThePoolsOwnLoadTimeExpires() {
        val cache = InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 8)
        val loads = AtomicInteger()

        fun load(at: Long) = cache.load(key()) { SwipeCandidatePool(listOf(row(loads.incrementAndGet())), false, at) }

        val first = load(System.currentTimeMillis())
        assertEquals(first, load(System.currentTimeMillis()))
        assertEquals(1, loads.get())
        // A pool read from Redis long ago is not kept past its own expiry.
        val other = InMemorySwipeCandidatePoolCache(Duration.ofSeconds(15), maxEntries = 8)
        val stale = System.currentTimeMillis() - 60_000
        other.load(key()) { SwipeCandidatePool(emptyList(), false, stale) }
        assertEquals(0, other.size())
        assertFalse(InMemorySwipeCandidatePoolCache(Duration.ZERO, 8).isEnabled())
    }

    @Test
    fun inMemoryCacheIsBoundedAndSingleFlight() {
        val cache = InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 4)
        (0 until 10).forEach { n -> cache.load(key(radius = 1_000 * (n + 1))) { SwipeCandidatePool(emptyList(), false, System.currentTimeMillis()) } }
        assertTrue(cache.size() <= 4, "unbounded: ${cache.size()}")

        val loads = AtomicInteger()
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures =
                (0 until 8).map {
                    pool.submit<SwipeCandidatePool> {
                        cache.load(key(radius = 999)) {
                            loads.incrementAndGet()
                            gate.await(5, TimeUnit.SECONDS)
                            SwipeCandidatePool(listOf(row(7)), false, System.currentTimeMillis())
                        }
                    }
                }
            Thread.sleep(200)
            gate.countDown()
            futures.forEach { assertEquals(listOf(row(7)), it.get(10, TimeUnit.SECONDS).rows) }
            assertEquals(1, loads.get(), "concurrent misses on one key loaded more than once")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun redisCacheFailsOpenAndSharesAcrossInstances() {
        val failing =
            object : SwipePoolStore {
                override fun get(key: String): String? = throw IllegalStateException("redis down")

                override fun putWithTtl(
                    key: String,
                    value: String,
                    ttlMillis: Long,
                ): Unit = throw IllegalStateException("redis down")
            }
        val loaded = SwipeCandidatePool(listOf(row(1)), false, System.currentTimeMillis())
        assertEquals(loaded, RedisSwipeCandidatePoolCache(failing, Duration.ofSeconds(15)).load(key()) { loaded })

        val shared = MapSwipePoolStore()
        val loads = AtomicInteger()
        val instanceA = RedisSwipeCandidatePoolCache(shared, Duration.ofSeconds(15))
        val instanceB = RedisSwipeCandidatePoolCache(shared, Duration.ofSeconds(15))
        instanceA.load(key()) {
            loads.incrementAndGet()
            loaded
        }
        assertEquals(loaded, instanceB.load(key()) { error("instance B should read instance A's pool") })
        assertEquals(1, loads.get())
        assertTrue(
            shared.values.keys
                .single()
                .startsWith("swipe:pool:v3:"),
        )
        // A corrupt blob is a miss.
        shared.values[shared.values.keys.single()] = "garbage"
        assertEquals(loaded, RedisSwipeCandidatePoolCache(shared, Duration.ofSeconds(15)).load(key()) { loaded })
    }
}

/** An in-process [SwipePoolStore] (no TTL): two cache instances over it behave like two API replicas. */
internal class MapSwipePoolStore : SwipePoolStore {
    val values = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun get(key: String): String? = values[key]

    override fun putWithTtl(
        key: String,
        value: String,
        ttlMillis: Long,
    ) {
        values[key] = value
    }
}
