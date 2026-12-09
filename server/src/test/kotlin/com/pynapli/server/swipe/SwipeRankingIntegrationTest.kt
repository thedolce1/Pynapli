package com.pynapli.server.swipe

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertApprovedProfilePhoto
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertBoostActivation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSwipeAction
import com.pynapli.server.grid.markCoupleVerified
import com.pynapli.server.grid.markProfileVerified
import com.pynapli.server.grid.setLastActive
import com.pynapli.server.grid.setUserCreatedDaysAgo
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S2-3 Swipe ranking (SWIPE_IMPLEMENTATION_SPEC "Ranking (S2-3)"): Grid tiers, the per-viewer daily
 * rotation, ordinary likes never touching the order (founder decision 2026-12-02: Likes You is a paid
 * list, so the deck must not tell a Free member who liked them; a Pineapple Like is the disclosed
 * exception, SwipePineappleFrontIntegrationTest), the pairwise invariance of the order within a
 * day, couple-verified in "Prefer verified", pass recycling after 30 days, and the relaxation ladder with
 * its `outsideYourFilters` marks and the Boost cap across it.
 *
 * Each deck ranks for its viewer (later pages of a session re-rank its stored natural order). S2-5: every
 * case runs twice, uncached and through the shared, viewer-free candidate pool, which must deal the same.
 */
class SwipeRankingIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val today: Instant = Instant.parse("2026-12-02T12:00:00Z")

        fun id(n: Int) = UUID.fromString("00000000-0000-0000-0000-00000%07d".format(n))

        val viewer = id(1)
        val otherViewer = id(2)

        // S2-5: every case runs twice, uncached and through one shared candidate pool for the whole case
        // (so later deals in a case, other viewers' included, are served from a pool an earlier deal loaded).
        var poolCache: SwipeCandidatePoolCache = DisabledSwipeCandidatePoolCache

        // [poolable]: the case's decks may use the shared pool, so the pool mode must prove it ran (a
        // case that silently bypassed the pool would otherwise pass "shared pool" without testing it).
        fun bothModes(
            name: String,
            poolable: Boolean = true,
            body: suspend () -> Unit,
        ) {
            name {
                poolCache = DisabledSwipeCandidatePoolCache
                body()
            }
            "$name (shared pool)" {
                val counting = CountingPoolCache(InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 64))
                poolCache = counting
                body()
                if (poolable) check(counting.loads.get() > 0) { "the shared pool never served a deck" }
            }
        }

        fun service(at: Instant = today) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource, candidatePoolCache = poolCache),
                blockRepository = JdbcBlockRepository(dataSource),
                clock = Clock.fixed(at, ZoneOffset.UTC),
            )

        fun request(
            limit: Int = 10,
            cursor: String? = null,
            minimumAge: Int? = null,
            maximumAge: Int? = null,
            verifiedPreferred: Boolean = false,
            dealbreakers: Set<String> = setOf(SwipeDealbreakerKey.DISTANCE),
        ) = SwipeDeckRequestDto(
            radiusMeters = 25_000,
            limit = limit,
            cursor = cursor,
            minimumAge = minimumAge,
            maximumAge = maximumAge,
            verifiedPreferred = verifiedPreferred,
            dealbreakers = dealbreakers,
        )

        // Latitude offset 0.001 is about 110 m: the "1 km" band (everything under 2 km). 0.035 is about
        // 4 km, 0.07 about 8 km, 0.18 about 20 km: each its own public band.
        fun seed(
            userId: UUID,
            age: Int = 30,
            latitudeOffset: Double = 0.0,
            longitudeOffset: Double = 0.0,
        ) = dataSource.insertDiscoverableUser(userId, "Member", age, -79.38 + longitudeOffset, 43.65 + latitudeOffset)

        suspend fun SwipeService.dealAll(
            deckViewer: UUID,
            base: SwipeDeckRequestDto,
        ): List<SwipeCardDto> {
            val dealt = mutableListOf<SwipeCardDto>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = queryDeck(deckViewer, base.copy(cursor = cursor))
                dealt += page.items
                cursor = page.nextCursor
                pages++
            } while (cursor != null && pages < 30)
            return dealt
        }

        // A mixed deck: two tiers (photo or not), three public bands plus hidden-distance members, a
        // "Prefer verified" score split, ordinary likes spread across every group (only when [withLikes])
        // and two boosted members. Pineapple Likes are left out: they are the disclosed exception (S2-3b)
        // that opens the deck by design. Fixed ids, so two seedings are the same data.
        fun seedMixedDeck(withLikes: Boolean): MixedDeck {
            seed(viewer)
            val boosted = mutableSetOf<String>()
            val likers = mutableSetOf<String>()
            val members = mutableListOf<UUID>()
            var n = 2_000
            listOf(0.001, 0.035, 0.07).forEach { offset ->
                listOf(true, false).forEach { photo ->
                    repeat(8) { i ->
                        val member = id(n++)
                        members += member
                        seed(member, latitudeOffset = offset + (i % 3) * 0.0002)
                        if (photo) dataSource.insertApprovedProfilePhoto(member)
                        if (i % 3 == 0) dataSource.markProfileVerified(member)
                        // Hides their distance: ordered in a keyed pseudo-band, shown no distance.
                        if (i % 4 == 2) dataSource.exec("UPDATE discovery_settings SET show_distance = false WHERE user_id = ?", member)
                        if (withLikes && i % 3 == 1) {
                            dataSource.insertSwipeAction(member, viewer, SwipeAction.LIKE)
                            likers += member.toString()
                        }
                    }
                }
            }
            listOf(members[5], members[30]).forEach {
                dataSource.insertBoostActivation(it)
                boosted += it.toString()
            }
            return MixedDeck(members.map { it.toString() }, boosted, likers)
        }

        fun assertSameRelativeOrder(
            a: List<String>,
            b: List<String>,
            boosted: Set<String>,
            label: String,
        ) {
            val common = a.toSet().intersect(b.toSet()) - boosted
            assertTrue(common.size >= 10, "too little overlap to compare ($label)")
            assertEquals(a.filter { it in common }, b.filter { it in common }, "two cards swapped order between deals: $label")
        }

        bothModes("tiers: boosted, then active with a photo, then dormant or photo-less") {
            runBlocking {
                seed(viewer)
                val boosted = id(10)
                val activePhoto = id(11)
                val dormant = id(12)
                val photoLess = id(13)
                // Distance order alone would be: dormant, photo-less, active-with-photo, boosted.
                seed(dormant, latitudeOffset = 0.001)
                seed(photoLess, latitudeOffset = 0.035)
                seed(activePhoto, latitudeOffset = 0.1)
                seed(boosted, latitudeOffset = 0.18)
                listOf(dormant, activePhoto, boosted).forEach { dataSource.insertApprovedProfilePhoto(it) }
                dataSource.setUserCreatedDaysAgo(dormant, 90)
                dataSource.setLastActive(dormant, Instant.now().minus(Duration.ofDays(45)))
                dataSource.insertBoostActivation(boosted)

                val order = service().queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                assertEquals(listOf(boosted, activePhoto, dormant, photoLess), order, "tier order")
            }
        }

        bothModes("rotation: two viewers in one cell get different orders; one viewer pages stably; the next day differs") {
            runBlocking {
                seed(viewer)
                seed(otherViewer)
                // Thirty people in one spot: one tier, one score, one band, so only the tiebreak orders them.
                val people = (0 until 30).map { id(100 + it) }
                people.forEach { seed(it, latitudeOffset = 0.002) }

                // Each viewer's whole deck: the thirty, plus the other viewer (also in this cell).
                val mine = service().queryDeck(viewer, request(limit = 40)).items.map { it.userId }
                val theirs = service().queryDeck(otherViewer, request(limit = 40)).items.map { it.userId }
                assertEquals(31, mine.size)
                assertEquals(31, theirs.size)
                assertNotEquals(
                    mine.filter { UUID.fromString(it) in people },
                    theirs.filter { UUID.fromString(it) in people },
                    "two viewers in one cell share an order",
                )

                // Same viewer, same day: two pages of ten are the first twenty of one deck (the second
                // page re-ranks the session's stored order).
                val deck = service()
                val first = deck.queryDeck(viewer, request(limit = 10))
                val second = deck.queryDeck(viewer, request(limit = 10, cursor = first.nextCursor))
                val paged = (first.items + second.items).map { it.userId }
                assertEquals(mine.take(20), paged, "paging changed the order")
                assertEquals(mine, service().queryDeck(viewer, request(limit = 40)).items.map { it.userId }, "not stable within the day")

                val tomorrow = service(at = today.plus(Duration.ofDays(1))).queryDeck(viewer, request(limit = 40)).items.map { it.userId }
                assertEquals(mine.toSet(), tomorrow.toSet())
                assertNotEquals(mine, tomorrow, "the order did not rotate the next day")
            }
        }

        bothModes("pairwise invariance: two cards keep one relative order in every deal of the day") {
            runBlocking {
                val deck = seedMixedDeck(withLikes = true)
                val members = deck.members.toSet()
                val base = request(verifiedPreferred = true)

                // Page sizes 5, 7 and 10 (each a fresh session, later pages from the stored order), a
                // second fresh session, and one fresh rank of the whole deck on a single page.
                val deals =
                    mutableListOf(
                        "page 5" to service().dealAll(viewer, base.copy(limit = 5)).map { it.userId },
                        "page 7" to service().dealAll(viewer, base.copy(limit = 7)).map { it.userId },
                        "page 10" to service().dealAll(viewer, base.copy(limit = 10)).map { it.userId },
                        "fresh session" to service().dealAll(viewer, base.copy(limit = 10)).map { it.userId },
                        "one page" to service().queryDeck(viewer, base.copy(limit = 60)).items.map { it.userId },
                    )
                deals.forEach { (label, dealt) ->
                    assertEquals(members, dealt.toSet(), "every member dealt ($label)")
                    assertEquals(dealt.size, dealt.toSet().size, "a member dealt twice ($label)")
                }

                // Swipe a subset that includes the front of the deck, then deal again.
                val front = deals.first().second
                val swiped = (front.take(3) + front.filterIndexed { index, _ -> index % 5 == 4 }).toSet()
                swiped.forEach { dataSource.insertSwipeAction(viewer, UUID.fromString(it), SwipeAction.PASS) }
                val afterSwipes = service().dealAll(viewer, base.copy(limit = 7)).map { it.userId }
                assertEquals(members - swiped, afterSwipes.toSet(), "after swipes")
                deals += "after swipes" to afterSwipes

                deals.forEachIndexed { x, (labelA, a) ->
                    deals.drop(x + 1).forEach { (labelB, b) ->
                        assertSameRelativeOrder(a, b, deck.boosted, "$labelA vs $labelB")
                    }
                }
            }
        }

        bothModes("no signal: ordinary likes leave the deck order exactly as it is without them") {
            runBlocking {
                val base = request(verifiedPreferred = true)
                val withLikes = seedMixedDeck(withLikes = true)
                assertTrue(withLikes.likers.size >= 12, "test data: too few likers")
                val likedPagedCards = service().dealAll(viewer, base.copy(limit = 7))
                val likedOnePageCards = service().queryDeck(viewer, base.copy(limit = 60)).items
                // S2-3b: only a Pineapple Like is ever disclosed; a plain like leaves no mark on any card.
                assertFalse((likedPagedCards + likedOnePageCards).any { it.pineappleLike || it.pineappleNote != null }, "a plain like marked a card")
                val likedPaged = likedPagedCards.map { it.userId }
                val likedOnePage = likedOnePageCards.map { it.userId }

                // The same data again, on a fresh database, without a single like.
                PynapliTestDatabase.reset()
                val withoutLikes = seedMixedDeck(withLikes = false)
                assertTrue(withoutLikes.likers.isEmpty())
                val plainPaged = service().dealAll(viewer, base.copy(limit = 7)).map { it.userId }
                val plainOnePage = service().queryDeck(viewer, base.copy(limit = 60)).items.map { it.userId }

                assertEquals(withoutLikes.members.toSet(), plainOnePage.toSet(), "control deck")
                assertEquals(plainPaged, likedPaged, "likes changed the paged deck")
                assertEquals(plainOnePage, likedOnePage, "likes changed the one-page deck")
            }
        }

        bothModes("a liker's card is exactly a non-liker's card; a Pineapple liker is openly first; blocked and unmatched likers never come") {
            runBlocking {
                seed(viewer)
                // Everyone in the "1 km" band, photo-less: one visible group.
                val locals = (0 until 20).map { id(200 + it) }
                locals.forEach { seed(it, latitudeOffset = 0.001) }
                val liker = id(300)
                val pineappleLiker = id(301)
                val blockedLiker = id(320)
                val unmatchedLiker = id(321)
                listOf(liker, pineappleLiker, blockedLiker, unmatchedLiker).forEach { seed(it, latitudeOffset = 0.001) }
                listOf(liker, blockedLiker, unmatchedLiker).forEach { dataSource.insertSwipeAction(it, viewer, SwipeAction.LIKE) }
                dataSource.insertSwipeAction(pineappleLiker, viewer, SwipeAction.PINEAPPLE_LIKE)
                dataSource.insertBlock(viewer, blockedLiker)
                dataSource.exec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    viewer,
                    unmatchedLiker,
                    viewer,
                    unmatchedLiker,
                    viewer,
                )

                val dealt = service().dealAll(viewer, request(limit = 10))
                val other = dealt.first { it.userId == locals.last().toString() }
                val card = dealt.first { it.userId == liker.toString() }
                assertEquals(
                    other.copy(userId = "", rankToken = "", distanceLabel = null, distanceMeters = null),
                    card.copy(userId = "", rankToken = "", distanceLabel = null, distanceMeters = null),
                    "a liker card differs",
                )
                assertEquals(other.distanceMeters, card.distanceMeters, "a liker is not in the same band")
                // S2-3b: the Pineapple liker chose to be seen: first, and badged.
                assertEquals(pineappleLiker.toString(), dealt.first().userId)
                assertTrue(dealt.first().pineappleLike)
                assertEquals(22, dealt.size)
                assertFalse(dealt.any { it.userId == blockedLiker.toString() }, "a blocked liker was dealt")
                assertFalse(dealt.any { it.userId == unmatchedLiker.toString() }, "an unmatched liker was dealt")
            }
        }

        bothModes("B1: on every page of a mixed deck the visible keys never go backwards, likers included") {
            runBlocking {
                seed(viewer)
                // Groups by tier (photo or not) and public band; likers in every group, including far ones a
                // naive lift would pull forward.
                val groups =
                    listOf(
                        Triple(0.001, true, 18),
                        Triple(0.035, true, 12),
                        Triple(0.07, true, 10),
                        Triple(0.18, true, 8),
                        Triple(0.001, false, 10),
                        Triple(0.035, false, 6),
                    )
                val withPhoto = mutableSetOf<String>()
                var n = 1_000
                val likerIds = mutableSetOf<UUID>()
                groups.forEach { (offset, photo, size) ->
                    repeat(size) { i ->
                        val member = id(n++)
                        seed(member, latitudeOffset = offset + (i % 3) * 0.0002)
                        if (photo) {
                            dataSource.insertApprovedProfilePhoto(member)
                            withPhoto += member.toString()
                        }
                        // Roughly one in four likes the viewer.
                        if (i % 4 == 1) likerIds += member
                    }
                }
                // Ordinary likes only: a Pineapple Like opens the page by design (S2-3b).
                likerIds.forEach { liker -> dataSource.insertSwipeAction(liker, viewer, SwipeAction.LIKE) }

                // Page by page: tier (photo first), then the public band, never decreasing.
                listOf(5, 7, 10).forEach { pageSize ->
                    val deck = service()
                    var cursor: String? = null
                    val dealt = mutableListOf<SwipeCardDto>()
                    var pages = 0
                    do {
                        val page = deck.queryDeck(viewer, request(limit = pageSize, cursor = cursor))
                        val keys = page.items.map { (if (it.userId in withPhoto) 1 else 2) to (it.distanceMeters ?: -1) }
                        keys.zipWithNext().forEach { (a, b) ->
                            assertTrue(compareValuesBy(a, b, { it.first }, { it.second }) <= 0, "visible keys go backwards on a page: $keys (page size $pageSize)")
                        }
                        dealt += page.items
                        cursor = page.nextCursor
                        pages++
                    } while (cursor != null && pages < 40)
                    val allKeys = dealt.map { (if (it.userId in withPhoto) 1 else 2) to (it.distanceMeters ?: -1) }
                    allKeys.zipWithNext().forEach { (a, b) ->
                        assertTrue(compareValuesBy(a, b, { it.first }, { it.second }) <= 0, "visible keys go backwards across pages (page size $pageSize)")
                    }
                    assertEquals(groups.sumOf { it.third }, dealt.map { it.userId }.toSet().size, "every member dealt once (page size $pageSize)")
                }
            }
        }

        bothModes("prefer verified counts couple-verified above verified") {
            runBlocking {
                seed(viewer)
                val plain = id(400)
                val verified = id(401)
                val couple = id(402)
                val partner = id(403)
                seed(plain, latitudeOffset = 0.001)
                seed(verified, latitudeOffset = 0.05)
                seed(couple, latitudeOffset = 0.15)
                // The partner lives outside the radius; only their verification and visibility count.
                seed(partner, latitudeOffset = 1.0)
                listOf(verified, couple, partner).forEach { dataSource.markProfileVerified(it) }
                dataSource.insertActiveProfileLink(couple, partner)
                dataSource.insertActiveProfileLink(partner, couple)
                dataSource.markCoupleVerified(couple, partner)

                val order = service().queryDeck(viewer, request(verifiedPreferred = true)).items.map { UUID.fromString(it.userId) }
                assertEquals(listOf(couple, verified, plain), order, "prefer verified order")
                val off = service().queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                assertEquals(listOf(plain, verified, couple), off, "distance order without the preference")
            }
        }

        bothModes("a pass recycles after 30 days; likes, unmatched and reported pairs never do") {
            runBlocking {
                seed(viewer)
                val oldPass = id(500)
                val recentPass = id(501)
                val oldLike = id(502)
                val unmatched = id(503)
                val reported = id(504)
                listOf(oldPass, recentPass, oldLike, unmatched, reported).forEach { seed(it, latitudeOffset = 0.001) }
                dataSource.insertSwipeAction(viewer, oldPass, SwipeAction.PASS)
                dataSource.insertSwipeAction(viewer, recentPass, SwipeAction.PASS)
                dataSource.insertSwipeAction(viewer, oldLike, SwipeAction.LIKE)
                dataSource.insertSwipeAction(viewer, unmatched, SwipeAction.PASS)
                dataSource.insertSwipeAction(viewer, reported, SwipeAction.PASS)
                dataSource.backdateDecision(viewer, oldPass, days = 31)
                dataSource.backdateDecision(viewer, recentPass, days = 10)
                dataSource.backdateDecision(viewer, oldLike, days = 40)
                dataSource.backdateDecision(viewer, unmatched, days = 40)
                dataSource.backdateDecision(viewer, reported, days = 40)
                dataSource.exec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    viewer,
                    unmatched,
                    viewer,
                    unmatched,
                    unmatched,
                )
                dataSource.exec(
                    "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, category) VALUES (?, ?, ?, 'profile', 'harassment_or_threats')",
                    UUID.randomUUID(),
                    reported,
                    viewer,
                )

                val dealt = service().queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                assertEquals(listOf(oldPass), dealt, "only the 31-day-old pass recycles")
                val repository = JdbcSwipeRepository(dataSource)
                assertTrue(repository.isActionTargetEligible(viewer, oldPass, 25_000))
                assertFalse(repository.isActionTargetEligible(viewer, recentPass, 25_000))
                assertFalse(repository.isActionTargetEligible(viewer, reported, 25_000))

                // A new decision on the recycled person replaces the expired pass instead of conflicting,
                // and the old pass is kept as "expired", not as a rewind (N2, V146).
                val again = repository.recordSwipeAction(UUID.randomUUID(), viewer, oldPass, SwipeAction.PASS)
                assertTrue(again.recorded && again.newlyRecorded)
                assertEquals(1, dataSource.countLive(viewer, oldPass))
                assertEquals(
                    1,
                    dataSource.countWhere(
                        "SELECT count(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND retired_reason = 'pass_expired' AND rewound_at IS NOT NULL",
                        viewer,
                        oldPass,
                    ),
                )
                dataSource.clearDeckSessions()
                assertTrue(service().queryDeck(viewer, request()).items.isEmpty(), "a fresh pass excludes again")
            }
        }

        bothModes("a pass never recycles for a pair with a block either way or a report by the viewer") {
            runBlocking {
                seed(viewer)
                val blockedByViewer = id(510)
                val blockedViewer = id(511)
                val reportedByViewer = id(512)
                val control = id(513)
                listOf(blockedByViewer, blockedViewer, reportedByViewer, control).forEach {
                    seed(it, latitudeOffset = 0.001)
                    dataSource.insertSwipeAction(viewer, it, SwipeAction.PASS)
                    dataSource.backdateDecision(viewer, it, days = 45)
                }
                dataSource.insertBlock(viewer, blockedByViewer)
                dataSource.insertBlock(blockedViewer, viewer)
                dataSource.exec(
                    "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, category) VALUES (?, ?, ?, 'profile', 'harassment_or_threats')",
                    UUID.randomUUID(),
                    viewer,
                    reportedByViewer,
                )

                // The recycling predicate itself: only the control's pass has expired.
                listOf(blockedByViewer, blockedViewer, reportedByViewer).forEach { target ->
                    assertEquals(0, dataSource.countExpiredPasses(viewer, target), "a pass recycled for $target")
                }
                assertEquals(1, dataSource.countExpiredPasses(viewer, control))

                assertEquals(listOf(control.toString()), service().queryDeck(viewer, request()).items.map { it.userId })
                val repository = JdbcSwipeRepository(dataSource)
                assertFalse(repository.isActionTargetEligible(viewer, reportedByViewer, 25_000))
                // Even after the block is lifted, the report keeps the pass in force; the unblocked pair recycles.
                dataSource.exec("DELETE FROM user_blocks WHERE blocker_user_id = ? AND blocked_user_id = ?", viewer, blockedByViewer)
                assertEquals(0, dataSource.countExpiredPasses(viewer, reportedByViewer))
                assertEquals(1, dataSource.countExpiredPasses(viewer, blockedByViewer))
            }
        }

        bothModes("relaxation widens age one rung at a time and marks every relaxed card") {
            runBlocking {
                seed(viewer)
                val inRange = id(700)
                val plusThree = id(701)
                val plusSix = id(702)
                val farOutside = id(703)
                seed(inRange, age = 33, latitudeOffset = 0.001)
                seed(plusThree, age = 37, latitudeOffset = 0.001)
                seed(plusSix, age = 40, latitudeOffset = 0.001)
                seed(farOutside, age = 50, latitudeOffset = 0.001)

                val items = service().queryDeck(viewer, request(minimumAge = 30, maximumAge = 35)).items
                assertEquals(listOf(inRange, plusThree, plusSix).map { it.toString() }, items.map { it.userId }, "rung order")
                assertEquals(listOf(false, true, true), items.map { it.outsideYourFilters }, "relaxed marks")
            }
        }

        bothModes("a Pineapple Like sender from a later rung still comes after every earlier rung, unbadged") {
            runBlocking {
                seed(viewer)
                // Two in-filter people (age 33): a thin deck that relaxes; a second-rung member (age 40)
                // Pineapple-liked the viewer, which changes nothing about where they come: the front
                // placement and badge are for the viewer's own filters only (S2-3b).
                val inFilter = (0 until 2).map { id(720 + it) }
                inFilter.forEach { seed(it, age = 33, latitudeOffset = 0.001) }
                val rungOne = (0 until 6).map { id(730 + it) }
                rungOne.forEach { seed(it, age = 37, latitudeOffset = 0.001) }
                val rungTwoLiker = id(740)
                seed(rungTwoLiker, age = 40, latitudeOffset = 0.001)
                dataSource.insertSwipeAction(rungTwoLiker, viewer, SwipeAction.PINEAPPLE_LIKE)

                val items = service().dealAll(viewer, request(limit = 4, minimumAge = 30, maximumAge = 35))
                val ages = items.map { it.displayAge }
                assertEquals(ages.sortedBy { it ?: 0 }, ages, "a rung jumped ahead: $ages")
                assertEquals(rungTwoLiker.toString(), items.last().userId)
                assertFalse(items.last().pineappleLike, "a relaxed card carried the Pineapple badge")
            }
        }

        bothModes("the Boost cap holds across the relaxed append") {
            runBlocking {
                seed(viewer)
                val strictBoosted = id(800)
                val strictRegular = id(801)
                val relaxedBoosted = (0 until 3).map { id(810 + it) }
                val relaxedRegular = (0 until 8).map { id(820 + it) }
                seed(strictBoosted, age = 33, latitudeOffset = 0.001)
                seed(strictRegular, age = 33, latitudeOffset = 0.001)
                relaxedBoosted.forEach { seed(it, age = 37, latitudeOffset = 0.001) }
                relaxedRegular.forEach { seed(it, age = 37, latitudeOffset = 0.001) }
                (relaxedBoosted + strictBoosted).forEach { dataSource.insertBoostActivation(it) }
                val boosted = (relaxedBoosted + strictBoosted).map { it.toString() }.toSet()

                val page = service().queryDeck(viewer, request(limit = 12, minimumAge = 30, maximumAge = 35)).items
                val positions = page.indices.filter { page[it].userId in boosted }
                assertEquals(listOf(0, 4, 8), positions, "boosted cards outside the one-in-four slots: $positions")
                assertEquals(strictBoosted.toString(), page[0].userId)
                assertEquals(strictRegular.toString(), page[1].userId, "a relaxed card jumped an in-filter one")
            }
        }
    })

private class MixedDeck(
    val members: List<String>,
    val boosted: Set<String>,
    val likers: Set<String>,
)

private fun DataSource.exec(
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

private fun DataSource.countWhere(
    sql: String,
    vararg args: Any,
): Int =
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, arg -> s.setObject(i + 1, arg) }
            s.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

// Deck sessions (and their dealt cards) gone: the next deal starts a fresh session.
private fun DataSource.clearDeckSessions() = exec("DELETE FROM swipe_deck_sessions WHERE id IS NOT NULL")

private fun DataSource.backdateDecision(
    actor: UUID,
    target: UUID,
    days: Int,
) = exec(
    "UPDATE swipe_actions SET created_at = now() - make_interval(days => ?) WHERE actor_user_id = ? AND target_user_id = ?",
    days,
    actor,
    target,
)

private fun DataSource.countLive(
    actor: UUID,
    target: UUID,
): Int = countWhere("SELECT count(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL", actor, target)

private fun DataSource.countExpiredPasses(
    actor: UUID,
    target: UUID,
): Int =
    countWhere(
        "SELECT count(*) FROM swipe_actions sa WHERE sa.actor_user_id = ? AND sa.target_user_id = ? AND sa.rewound_at IS NULL AND ${SwipePassRecycling.expiredPass("sa")}",
        actor,
        target,
    )
