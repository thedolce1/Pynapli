package com.pynapli.server.swipe

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertApprovedProfilePhoto
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertBoostActivation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertHiddenProfile
import com.pynapli.server.grid.insertSwipeAction
import com.pynapli.server.grid.markCoupleVerified
import com.pynapli.server.grid.markProfileVerified
import com.pynapli.server.profiling.RequestProfiler
import com.pynapli.server.profiling.profilerContextElement
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S2-5 (SWIPE_IMPLEMENTATION_SPEC "Shared candidate pool (S2-5)"): a deck served through the shared,
 * viewer-free candidate pool is card for card the deck the uncached rank deals, for every viewer that
 * shares the pool, whatever each one blocked, hid, swiped, was Pineapple-liked by or may see of a
 * partner; nothing that changed after the pool was cached ever ships; Psync, oversize pools and a
 * broken Redis fall back to the uncached rank.
 */
class SwipeCandidatePoolIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val today: Instant = Instant.parse("2026-12-03T12:00:00Z")

        fun id(n: Int) = UUID.fromString("00000000-0000-0000-0000-00000%07d".format(n))

        val viewerA = id(1)
        val viewerB = id(2)

        fun service(
            pool: SwipeCandidatePoolCache = DisabledSwipeCandidatePoolCache,
            maxRows: Int = 20_000,
        ) = SwipeService(
            repository = JdbcSwipeRepository(dataSource, candidatePoolCache = pool, candidatePoolMaxRows = maxRows),
            blockRepository = JdbcBlockRepository(dataSource),
            clock = Clock.fixed(today, ZoneOffset.UTC),
        )

        fun counting(delegate: SwipeCandidatePoolCache = InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 64)) = CountingPoolCache(delegate)

        fun request(
            limit: Int = 7,
            verifiedPreferred: Boolean = true,
            minimumAge: Int? = null,
            maximumAge: Int? = null,
            dealbreakers: Set<String> = setOf(SwipeDealbreakerKey.DISTANCE),
        ) = SwipeDeckRequestDto(
            radiusMeters = 25_000,
            limit = limit,
            minimumAge = minimumAge,
            maximumAge = maximumAge,
            verifiedPreferred = verifiedPreferred,
            dealbreakers = dealbreakers,
        )

        fun seed(
            userId: UUID,
            age: Int = 30,
            latitudeOffset: Double = 0.0,
        ) = dataSource.insertDiscoverableUser(userId, "Member", age, -79.38, 43.65 + latitudeOffset)

        // What a viewer sees of a card that the pool could change: who, in which order (the list), the
        // Pineapple badge and note, the relaxed mark, the distance label and the couple badge.
        fun SwipeCardDto.view(): List<Any?> = listOf(userId, pineappleLike, pineappleNote, outsideYourFilters, distanceLabel, coupleVerified)

        suspend fun SwipeService.dealAll(
            viewer: UUID,
            base: SwipeDeckRequestDto,
        ): List<SwipeCardDto> {
            val dealt = mutableListOf<SwipeCardDto>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = queryDeck(viewer, base.copy(cursor = cursor))
                dealt += page.items
                cursor = page.nextCursor
                pages++
            } while (cursor != null && pages < 40)
            return dealt
        }

        fun pineappleLike(
            sender: UUID,
            recipient: UUID,
            note: String? = null,
        ) {
            dataSource.insertSwipeAction(sender, recipient, SwipeAction.PINEAPPLE_LIKE)
            if (note != null) {
                dataSource.poolTestExec("UPDATE swipe_actions SET note_text = ? WHERE actor_user_id = ? AND target_user_id = ?", note, sender, recipient)
            }
        }

        // Two viewers in one cell with the same filters, and a mixed deck: three public bands, photo and
        // photo-less tiers, verified members, hidden distances, two boosted, and a couple-verified member
        // whose partner only a verified viewer may see (A is verified, B is not), so "Prefer verified"
        // scores that member differently for each viewer. Each viewer has their own blocks, hides,
        // swipes, unmatches and Pineapple Likes.
        fun seedTwoViewerDeck(): List<UUID> {
            seed(viewerA)
            seed(viewerB)
            dataSource.markProfileVerified(viewerA)
            val members = (0 until 60).map { id(1_000 + it) }
            members.forEachIndexed { i, member ->
                seed(member, age = 25 + i % 15, latitudeOffset = listOf(0.001, 0.035, 0.07)[i % 3] + (i % 4) * 0.0002)
                if (i % 2 == 0) dataSource.insertApprovedProfilePhoto(member)
                if (i % 3 == 0) dataSource.markProfileVerified(member)
                if (i % 5 == 2) dataSource.poolTestExec("UPDATE discovery_settings SET show_distance = false WHERE user_id = ?", member)
            }
            listOf(members[7], members[31]).forEach { dataSource.insertBoostActivation(it) }
            val couple = id(3_000)
            val partner = id(3_001)
            seed(couple, latitudeOffset = 0.07)
            seed(partner, latitudeOffset = 1.0)
            listOf(couple, partner).forEach { dataSource.markProfileVerified(it) }
            dataSource.insertActiveProfileLink(couple, partner)
            dataSource.insertActiveProfileLink(partner, couple)
            dataSource.markCoupleVerified(couple, partner)
            dataSource.poolTestExec("UPDATE discovery_settings SET partner_visibility = 'verified_only' WHERE user_id = ?", couple)

            dataSource.insertBlock(viewerA, members[3])
            dataSource.insertBlock(members[10], viewerB)
            dataSource.insertHiddenProfile(viewerB, members[4])
            dataSource.insertSwipeAction(viewerA, members[5], SwipeAction.PASS)
            dataSource.insertSwipeAction(viewerB, members[6], SwipeAction.LIKE)
            dataSource.poolTestExec(
                "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                viewerB,
                members[11],
                viewerB,
                members[11],
                viewerB,
            )
            pineappleLike(members[20], viewerA, note = "For A only")
            pineappleLike(members[21], viewerB, note = "For B only")
            pineappleLike(members[22], viewerA)
            pineappleLike(members[22], viewerB, note = "For both")
            return members + couple
        }

        "cross-viewer equivalence: each viewer's deck from a shared pool is card for card their uncached deck" {
            runBlocking {
                val members = seedTwoViewerDeck()
                val base = request()
                val uncachedA = service().dealAll(viewerA, base).map { it.view() }
                val uncachedB = service().dealAll(viewerB, base).map { it.view() }
                // Sanity: the two viewers really differ, so equality below is not trivial.
                assertTrue(uncachedA.size > 40 && uncachedB.size > 40)
                assertFalse(uncachedA.any { it[0] == members[3].toString() }, "A's block dealt")
                assertFalse(uncachedB.any { it[0] in setOf(members[4], members[6], members[10], members[11]).map(UUID::toString) })

                // A warms the pool, then B; and the other way round on a fresh pool.
                listOf(listOf(viewerA, viewerB), listOf(viewerB, viewerA)).forEach { order ->
                    val pool = counting()
                    val decks = order.associateWith { viewer -> service(pool).dealAll(viewer, base) }
                    assertEquals(1, pool.misses.get(), "the second viewer did not share the first one's pool ($order)")
                    // Page 1 of each deck, plus any whole-radius re-rank at the end of a deck.
                    assertTrue(pool.loads.get() >= 2, "a whole-radius rank bypassed the pool ($order)")
                    assertEquals(uncachedA, decks.getValue(viewerA).map { it.view() }, "A's pooled deck differs ($order)")
                    assertEquals(uncachedB, decks.getValue(viewerB).map { it.view() }, "B's pooled deck differs ($order)")

                    // Pineapple Likes stay with their recipient: A's sender is a plain card for B and vice versa.
                    val deckA = decks.getValue(viewerA)
                    val deckB = decks.getValue(viewerB)
                    val forA = members[20].toString()
                    val forB = members[21].toString()
                    val forBoth = members[22].toString()
                    assertTrue(deckA.single { it.userId == forA }.pineappleLike)
                    assertEquals("For A only", deckA.single { it.userId == forA }.pineappleNote)
                    assertFalse(deckB.single { it.userId == forA }.let { it.pineappleLike || it.pineappleNote != null }, "A's Pineapple Like showed in B's deck")
                    assertFalse(deckA.single { it.userId == forB }.let { it.pineappleLike || it.pineappleNote != null }, "B's Pineapple Like showed in A's deck")
                    assertTrue(deckB.single { it.userId == forB }.pineappleLike)
                    assertTrue(deckA.single { it.userId == forBoth }.pineappleLike && deckB.single { it.userId == forBoth }.pineappleLike)
                    assertEquals("For both", deckB.single { it.userId == forBoth }.pineappleNote)
                    assertTrue(deckA.take(3).none { it.userId == forB } && deckB.take(3).none { it.userId == forA }, "another viewer's sender was fronted")
                    // The couple badge is per viewer: A (verified) sees the partner, B does not.
                    val couple = members.last().toString()
                    assertTrue(deckA.single { it.userId == couple }.coupleVerified)
                    assertFalse(deckB.single { it.userId == couple }.coupleVerified)
                }
            }
        }

        "a dense cell (more candidates than the order window): every page of both viewers equals the uncached deck" {
            runBlocking {
                // More eligible people than the 200-id order window plus the 50-row margin, so the pool
                // statement's own order (bands, hidden pseudo-bands, tiers, the verified and per-viewer
                // couple score, each viewer's keyed tiebreak) decides who reaches the window.
                seed(viewerA)
                seed(viewerB)
                dataSource.markProfileVerified(viewerA)
                val members = (0 until 320).map { id(10_000 + it) }
                members.forEachIndexed { i, member ->
                    seed(member, latitudeOffset = listOf(0.001, 0.035, 0.07, 0.12)[i % 4] + (i % 7) * 0.0002)
                    if (i % 2 == 0) dataSource.insertApprovedProfilePhoto(member)
                    if (i % 3 == 0) dataSource.markProfileVerified(member)
                    if (i % 5 == 2) dataSource.poolTestExec("UPDATE discovery_settings SET show_distance = false WHERE user_id = ?", member)
                }
                listOf(members[7], members[131]).forEach { dataSource.insertBoostActivation(it) }
                val couple = id(20_000)
                val partner = id(20_001)
                seed(couple, latitudeOffset = 0.12)
                seed(partner, latitudeOffset = 1.0)
                listOf(couple, partner).forEach { dataSource.markProfileVerified(it) }
                dataSource.insertActiveProfileLink(couple, partner)
                dataSource.insertActiveProfileLink(partner, couple)
                dataSource.markCoupleVerified(couple, partner)
                dataSource.poolTestExec("UPDATE discovery_settings SET partner_visibility = 'verified_only' WHERE user_id = ?", couple)
                // A deep Pineapple sender (the farthest band, past the window) for A; B blocked someone.
                val deepSender = id(20_002)
                seed(deepSender, latitudeOffset = 0.18)
                pineappleLike(deepSender, viewerA, note = "From afar")
                dataSource.insertBlock(viewerB, members[50])
                dataSource.insertSwipeAction(viewerA, members[51], SwipeAction.PASS)

                val base = request(limit = 30)
                val uncachedA = service().dealAll(viewerA, base).map { it.view() }
                val uncachedB = service().dealAll(viewerB, base).map { it.view() }
                assertTrue(uncachedA.size > 300, "test data: deck smaller than the fetch (${uncachedA.size})")
                assertEquals(deepSender.toString(), uncachedA.first()[0], "test data: the deep sender should open A's deck")

                val pool = counting()
                val pooledA = service(pool).dealAll(viewerA, base).map { it.view() }
                val pooledB = service(pool).dealAll(viewerB, base).map { it.view() }
                assertEquals(1, pool.misses.get(), "B did not share A's pool")
                assertEquals(uncachedA, pooledA, "A's pooled dense deck differs")
                assertEquals(uncachedB, pooledB, "B's pooled dense deck differs")
            }
        }

        "the pool statement applies the viewer's own swipes: a heavy swiper never falls back to an uncached rank" {
            runBlocking {
                // A dense cell where A already passed on a third of everyone (far more than the 50-row
                // margin inside any window): if the pool statement skipped A's swipes, the live re-rank
                // would drop them and the deck would fall back to an uncached rank (swipe.pool.fallback).
                seed(viewerA)
                val members = (0 until 500).map { id(30_000 + it) }
                members.forEachIndexed { i, member ->
                    seed(member, latitudeOffset = listOf(0.001, 0.035, 0.07, 0.12)[i % 4] + (i % 7) * 0.0002)
                    if (i % 2 == 0) dataSource.insertApprovedProfilePhoto(member)
                    if (i % 3 == 0) dataSource.insertSwipeAction(viewerA, member, SwipeAction.PASS)
                }
                // One old pass on a member A also blocked: still excluded (pair never recycles); one old
                // plain pass: recycled into the deck.
                dataSource.poolTestExec("UPDATE swipe_actions SET created_at = now() - interval '40 days' WHERE actor_user_id = ? AND target_user_id IN (?, ?)", viewerA, members[0], members[3])
                dataSource.insertBlock(viewerA, members[0])

                val base = request(limit = 30)
                val uncached = service().dealAll(viewerA, base).map { it.view() }
                assertTrue(uncached.size > 300, "test data: deck smaller than the window (${uncached.size})")
                assertTrue(uncached.any { it[0] == members[3].toString() }, "an expired plain pass was not recycled")
                assertFalse(uncached.any { it[0] == members[0].toString() }, "a blocked member was recycled")
                assertFalse(uncached.any { it[0] == members[6].toString() }, "a live pass was dealt")

                val profiler = RequestProfiler(enabled = true, slowSpanThresholdMillis = 0.0, poolSnapshotProvider = { null })
                val pool = counting()
                val pooled =
                    withContext(profilerContextElement(profiler)) {
                        service(pool).dealAll(viewerA, base).map { it.view() }
                    }
                assertTrue(pool.loads.get() > 0, "the deck never used the pool")
                assertEquals(0, profiler.countOf("swipe.pool.fallback"), "the pool order ignored the viewer's swipes")
                assertEquals(uncached, pooled)
            }
        }

        "a stale pool past the margin with deep Pineapple senders: the deck falls back and each sender stays Pineapple-only" {
            runBlocking {
                // B warms the pool; then 52 of A's top 250 go invisible (just past the 50-row margin)
                // while three deep Pineapple senders wait for A. Their three re-rank rows must not fill
                // the dropped ordinary slots: A's deck must fall back to an uncached rank and equal it.
                seed(viewerA)
                seed(viewerB)
                val members = (0 until 320).map { id(40_000 + it) }
                members.forEachIndexed { i, member ->
                    seed(member, latitudeOffset = listOf(0.001, 0.035, 0.07, 0.12)[i % 4] + (i % 7) * 0.0002)
                    if (i % 2 == 0) dataSource.insertApprovedProfilePhoto(member)
                }
                val senders = (0 until 3).map { id(41_000 + it) }
                senders.forEachIndexed { i, sender ->
                    seed(sender, latitudeOffset = 0.18 + i * 0.001)
                    pineappleLike(sender, viewerA)
                }
                val base = request(limit = 30)
                val top =
                    service()
                        .dealAll(viewerA, base)
                        .map { it.userId }
                        .filter { it !in senders.map(UUID::toString) }
                        .take(250)
                assertEquals(250, top.size, "test data: A's order is shorter than the fetch")

                val pool = counting()
                service(pool).dealAll(viewerB, base)
                top.shuffled(java.util.Random(7)).take(52).forEach { hidden ->
                    dataSource.poolTestExec("UPDATE discovery_settings SET swipe_visible = false WHERE user_id = ?::uuid", hidden)
                }

                val uncached = service().dealAll(viewerA, base).map { it.view() }
                val profiler = RequestProfiler(enabled = true, slowSpanThresholdMillis = 0.0, poolSnapshotProvider = { null })
                val pooled =
                    withContext(profilerContextElement(profiler)) {
                        service(pool).dealAll(viewerA, base)
                    }
                assertEquals(1, pool.misses.get(), "A was not served from B's cached pool")
                assertTrue(profiler.countOf("swipe.pool.fallback") > 0, "a stale pool past the margin did not fall back")
                assertEquals(uncached, pooled.map { it.view() })
                senders.forEach { sender ->
                    assertEquals(1, pooled.count { it.userId == sender.toString() }, "a Pineapple sender was dealt twice")
                    assertTrue(pooled.single { it.userId == sender.toString() }.pineappleLike)
                }
            }
        }

        "staleness: a profile hidden or deleted, a block either way or a swipe after the pool was cached never ships" {
            runBlocking {
                seed(viewerA)
                seed(viewerB)
                val members = (0 until 30).map { id(1_000 + it) }
                members.forEachIndexed { i, member -> seed(member, latitudeOffset = 0.001 + (i % 3) * 0.03) }
                val pool = counting()
                val warm = service(pool).dealAll(viewerA, request()).map { it.userId }
                assertTrue(members.all { it.toString() in warm })

                dataSource.poolTestExec("UPDATE profiles SET visibility_status = 'hidden' WHERE user_id = ?", members[1])
                dataSource.poolTestExec("UPDATE users SET deleted_at = now() WHERE id = ?", members[2])
                dataSource.insertBlock(viewerB, members[3])
                dataSource.insertBlock(members[4], viewerB)
                dataSource.insertSwipeAction(viewerB, members[5], SwipeAction.PASS)
                dataSource.poolTestExec("UPDATE discovery_settings SET swipe_visible = false WHERE user_id = ?", members[6])

                val pooled = service(pool).dealAll(viewerB, request())
                assertEquals(1, pool.misses.get(), "B was not served from the cached pool")
                val gone = members.subList(1, 7).map { it.toString() }.toSet()
                assertFalse(pooled.any { it.userId in gone }, "a stale pool row shipped")
                assertEquals(service().dealAll(viewerB, request()).map { it.view() }, pooled.map { it.view() })
            }
        }

        "Psync decks never touch the pool" {
            runBlocking {
                seed(viewerA)
                seed(viewerB, latitudeOffset = 1.0)
                (0 until 10).forEach { seed(id(1_000 + it), latitudeOffset = 0.001) }
                val pool = counting()
                val psync = service(pool).queryDeckForPsync(viewerA, viewerB, request(limit = 20)).items
                assertEquals(10, psync.size)
                assertEquals(0, pool.loads.get(), "a Psync deck used the shared pool")
                service(pool).queryDeck(viewerA, request(limit = 20))
                assertEquals(1, pool.loads.get())
            }
        }

        "a Travel-mode viewer is pooled by the cell they travel in and deals exactly their uncached deck" {
            runBlocking {
                seed(viewerA)
                val traveller = id(3)
                // Home in Montreal; travelling where A lives.
                dataSource.insertDiscoverableUser(traveller, "Traveller", 34, -73.57, 45.50)
                dataSource.insertActiveTravelLocation(traveller, "Toronto", 43.65, -79.38)
                (0 until 25).forEach { seed(id(1_000 + it), latitudeOffset = 0.001 + (it % 3) * 0.03) }
                val pool = counting()
                service(pool).dealAll(viewerA, request())
                val pooled = service(pool).dealAll(traveller, request()).map { it.view() }
                assertTrue(pool.loads.get() >= 2, "the Travel deck bypassed the pool")
                assertTrue(pool.keys.all { it.cellLatitude in 4360..4370 }, "a Travel deck was keyed by home: ${pool.keys}")
                assertEquals(service().dealAll(traveller, request()).map { it.view() }, pooled)
            }
        }

        "an oversize pool is not kept: the key ranks uncached and deals the same" {
            runBlocking {
                seed(viewerA)
                seed(viewerB)
                (0 until 20).forEach { seed(id(1_000 + it), latitudeOffset = 0.001 + (it % 3) * 0.03) }
                val pool = counting()
                val a = service(pool, maxRows = 5).dealAll(viewerA, request()).map { it.view() }
                val b = service(pool, maxRows = 5).dealAll(viewerB, request()).map { it.view() }
                // One load: the oversize marker is cached, so the second viewer goes straight to the rank.
                assertEquals(1, pool.misses.get())
                assertEquals(service().dealAll(viewerA, request()).map { it.view() }, a)
                assertEquals(service().dealAll(viewerB, request()).map { it.view() }, b)
            }
        }

        "Redis: a failing Redis falls open to the database; two replicas share one pool" {
            runBlocking {
                seedTwoViewerDeck()
                val uncachedB = service().dealAll(viewerB, request()).map { it.view() }

                val broken =
                    object : SwipePoolStore {
                        override fun get(key: String): String? = throw IllegalStateException("redis down")

                        override fun putWithTtl(
                            key: String,
                            value: String,
                            ttlMillis: Long,
                        ): Unit = throw IllegalStateException("redis down")
                    }
                val failingOpen = counting(RedisSwipeCandidatePoolCache(broken, Duration.ofSeconds(30)))
                assertEquals(uncachedB, service(failingOpen).dealAll(viewerB, request()).map { it.view() })
                assertEquals(1, failingOpen.misses.get())

                val redis = MapSwipePoolStore()
                val replicaOne = counting(RedisSwipeCandidatePoolCache(redis, Duration.ofSeconds(30)))
                val replicaTwo = counting(RedisSwipeCandidatePoolCache(redis, Duration.ofSeconds(30)))
                service(replicaOne).dealAll(viewerA, request())
                assertEquals(uncachedB, service(replicaTwo).dealAll(viewerB, request()).map { it.view() })
                assertEquals(1, replicaOne.misses.get())
                assertEquals(0, replicaTwo.misses.get(), "replica two did not read replica one's pool")
            }
        }

        "relaxed decks: each ladder has its own pool, and every rung deals as uncached" {
            runBlocking {
                // The viewers are outside every age rung, so neither is in the other's strict deck.
                seed(viewerA, age = 50)
                seed(viewerB, age = 50)
                (0 until 2).forEach { seed(id(1_000 + it), age = 33, latitudeOffset = 0.001) }
                (0 until 6).forEach { seed(id(1_100 + it), age = 37, latitudeOffset = 0.001 + it * 0.01) }
                (0 until 3).forEach { seed(id(1_200 + it), age = 40, latitudeOffset = 0.001) }
                dataSource.insertBoostActivation(id(1_101))
                // A may relax age; B holds age as a dealbreaker, so B's ladder is different (here: none).
                val relaxing = request(limit = 4, minimumAge = 30, maximumAge = 35)
                val holding = relaxing.copy(dealbreakers = setOf(SwipeDealbreakerKey.DISTANCE, SwipeDealbreakerKey.AGE))
                val pool = counting()
                val a = service(pool).dealAll(viewerA, relaxing)
                val b = service(pool).dealAll(viewerB, holding)
                assertTrue(a.any { it.outsideYourFilters }, "test data: A's deck did not relax")
                assertTrue(b.none { it.outsideYourFilters })
                assertEquals(2, pool.keys.size, "the strict key and A's ladder: ${pool.keys.size}")
                assertTrue(pool.keys.any { it.relaxation.isNotEmpty() })
                assertEquals(service().dealAll(viewerA, relaxing).map { it.view() }, a.map { it.view() })
                assertEquals(service().dealAll(viewerB, holding).map { it.view() }, b.map { it.view() })
            }
        }

        "S2-4a mutual match: pooled decks equal uncached for viewers of every kind, and a hidden partner never makes a couple" {
            runBlocking {
                fun kinds(vararg kinds: String) = kinds.joinToString(",")

                fun setLookingFor(
                    user: UUID,
                    value: String,
                ) = dataSource.poolTestExec("UPDATE profiles SET looking_for = string_to_array(?, ',')::text[] WHERE user_id = ?", value, user)

                fun setLikesFrom(
                    user: UUID,
                    value: String,
                ) = dataSource.poolTestExec("UPDATE discovery_settings SET likes_from = string_to_array(?, ',')::text[] WHERE user_id = ?", value, user)

                fun setGender(
                    user: UUID,
                    gender: String,
                ) = dataSource.poolTestExec("UPDATE profiles SET gender = ? WHERE user_id = ?", gender, user)

                // Viewers: two plain men (one pool), a picky man, two women looking for couples (one pool;
                // only one is verified, so a verified-only partner shows to her alone), a couple, and a
                // member who has not picked a gender yet (no kind).
                val man = id(1)
                val man2 = id(2)
                val pickyMan = id(3)
                val verifiedWoman = id(4)
                val woman = id(5)
                val coupleViewer = id(6)
                val coupleViewerPartner = id(7)
                val noGender = id(8)
                listOf(man, man2, pickyMan, verifiedWoman, woman, coupleViewer, noGender).forEach { seed(it, latitudeOffset = 0.0005) }
                listOf(man, man2, pickyMan, coupleViewer).forEach { setGender(it, "man") }
                listOf(verifiedWoman, woman).forEach { setGender(it, "woman") }
                setLookingFor(pickyMan, kinds("single_woman", "couple"))
                listOf(verifiedWoman, woman).forEach { setLookingFor(it, kinds("couple")) }
                dataSource.markProfileVerified(verifiedWoman)
                seed(coupleViewerPartner, latitudeOffset = 1.0)
                dataSource.insertActiveProfileLink(coupleViewer, coupleViewerPartner)
                dataSource.insertActiveProfileLink(coupleViewerPartner, coupleViewer)

                // Targets: every gender, looking-for and who-can-like-me, some linked with a public,
                // hidden or verified-only partner (partners far away, never in the deck).
                val genders = listOf("woman", "man", "trans_woman", "trans_man", "non_binary", null, null)
                val lookingFors = listOf("", kinds("couple"), kinds("single_man"), kinds("single_woman", "couple"), "", kinds("single_other"))
                val likesFroms = listOf("", "", kinds("couple"), kinds("single_man", "single_woman"), "", kinds("single_woman"), "")
                val visibilities = listOf("public", "hidden", "verified_only")
                val targets = (0 until 63).map { id(4_000 + it) }
                val hiddenCouples = mutableSetOf<UUID>()
                val verifiedOnlyCouples = mutableSetOf<UUID>()
                targets.forEachIndexed { i, target ->
                    seed(target, latitudeOffset = listOf(0.001, 0.035, 0.07)[i % 3] + (i % 4) * 0.0002)
                    genders[i % genders.size]?.let { setGender(target, it) }
                    setLookingFor(target, lookingFors[i % lookingFors.size])
                    setLikesFrom(target, likesFroms[(i / 2) % likesFroms.size])
                    if (i % 2 == 0) dataSource.insertApprovedProfilePhoto(target)
                    if (i % 3 == 0) dataSource.markProfileVerified(target)
                    if (i % 4 == 1) {
                        val partner = id(6_000 + i)
                        seed(partner, latitudeOffset = 1.0)
                        dataSource.markProfileVerified(partner)
                        dataSource.insertActiveProfileLink(target, partner)
                        dataSource.insertActiveProfileLink(partner, target)
                        if (i % 3 == 0) dataSource.markCoupleVerified(target, partner)
                        // Couples look for anyone (some for single men) and take likes from anyone, so who
                        // counts as a couple decides the women's decks below.
                        setLookingFor(target, if (i % 8 == 5) kinds("single_man") else "")
                        setLikesFrom(target, "")
                        val visibility = visibilities[(i / 4) % visibilities.size]
                        dataSource.poolTestExec("UPDATE discovery_settings SET partner_visibility = ? WHERE user_id = ?", visibility, target)
                        when (visibility) {
                            "hidden" -> hiddenCouples += target
                            "verified_only" -> verifiedOnlyCouples += target
                        }
                    }
                }
                val viewers = listOf(man, man2, pickyMan, verifiedWoman, woman, coupleViewer, noGender)

                listOf(false, true).forEach { everyone ->
                    val base = request().copy(showEveryone = everyone)
                    val uncached = viewers.associateWith { v -> service().dealAll(v, base).map { it.view() } }
                    val pool = counting()
                    viewers.forEach { v ->
                        assertEquals(uncached.getValue(v), service(pool).dealAll(v, base).map { it.view() }, "viewer $v, everyone=$everyone")
                    }
                    // Kinds and looking-for are tiny enumerations: the two plain men share a pool, and so do the
                    // two women (the partner each may see is decided per viewer, after the pool).
                    // (An empty Matches-you first page may also probe an Everyone pool; only this mode's count.)
                    val distinctViewerKeys = if (everyone) 4 else 5
                    assertEquals(distinctViewerKeys, pool.keys.count { it.mutual.showEveryone == everyone }, "pools: ${pool.keys.map { it.mutual }}")
                }

                // Matches you, women looking for couples: a hidden partner never makes a couple, and a
                // verified-only partner does only for the verified viewer.
                val womanDeck = service(counting()).dealAll(woman, request()).mapTo(mutableSetOf()) { UUID.fromString(it.userId) }
                val verifiedDeck = service(counting()).dealAll(verifiedWoman, request()).mapTo(mutableSetOf()) { UUID.fromString(it.userId) }
                assertTrue(womanDeck.none { it in hiddenCouples || it in verifiedOnlyCouples }, "a partner hidden from her counted as a couple")
                assertTrue(verifiedDeck.none { it in hiddenCouples }, "a hidden partner counted as a couple")
                assertTrue(verifiedDeck.any { it in verifiedOnlyCouples }, "test data: no verified-only couple matched her")
                assertTrue(womanDeck.isNotEmpty(), "test data: her deck is empty")
            }
        }
    })

/** Counts pool lookups ([loads]), database loads ([misses]) and the keys asked for. */
internal class CountingPoolCache(
    private val delegate: SwipeCandidatePoolCache,
) : SwipeCandidatePoolCache {
    val loads = AtomicInteger()
    val misses = AtomicInteger()
    val keys: MutableSet<SwipePoolKey> = ConcurrentHashMap.newKeySet()

    override fun isEnabled(): Boolean = delegate.isEnabled()

    override fun load(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool {
        loads.incrementAndGet()
        keys += key
        return delegate.load(key) {
            misses.incrementAndGet()
            loader()
        }
    }
}

private fun DataSource.poolTestExec(
    sql: String,
    vararg args: Any,
) {
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, arg -> s.setObject(i + 1, arg) }
            s.executeUpdate()
        }
    }
}
