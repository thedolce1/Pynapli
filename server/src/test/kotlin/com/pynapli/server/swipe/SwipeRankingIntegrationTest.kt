package com.pynapli.server.swipe

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertApprovedProfilePhoto
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertBoostActivation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSwipeAction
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
 * rotation, the bounded "they liked you" mix, couple-verified in "Prefer verified", pass recycling after
 * 30 days, and the relaxation ladder with its `outsideYourFilters` marks and the Boost cap across it.
 * Every case runs uncached and through the per-viewer rank cache.
 */
class SwipeRankingIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val ttls = listOf(Duration.ZERO, Duration.ofMinutes(5))
        val today: Instant = Instant.parse("2026-12-02T12:00:00Z")

        fun id(n: Int) = UUID.fromString("00000000-0000-0000-0000-00000%07d".format(n))

        val viewer = id(1)
        val otherViewer = id(2)

        fun service(
            ttl: Duration,
            at: Instant = today,
        ) = SwipeService(
            repository = JdbcSwipeRepository(dataSource, rankCacheTtl = ttl),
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

        // Latitude offset 0.001 is about 110 m: same km bucket. 0.18 is about 20 km.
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
            } while (cursor != null && pages < 20)
            return dealt
        }

        "tiers: boosted, then active with a photo, then dormant or photo-less" {
            runBlocking {
                seed(viewer)
                val boosted = id(10)
                val activePhoto = id(11)
                val dormant = id(12)
                val photoLess = id(13)
                // Distance order alone would be: dormant, photo-less, active-with-photo, boosted.
                seed(dormant, latitudeOffset = 0.001)
                seed(photoLess, latitudeOffset = 0.02)
                seed(activePhoto, latitudeOffset = 0.1)
                seed(boosted, latitudeOffset = 0.18)
                listOf(dormant, activePhoto, boosted).forEach { dataSource.insertApprovedProfilePhoto(it) }
                dataSource.setUserCreatedDaysAgo(dormant, 90)
                dataSource.setLastActive(dormant, Instant.now().minus(Duration.ofDays(45)))
                dataSource.insertBoostActivation(boosted)

                ttls.forEach { ttl ->
                    val order = service(ttl).queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                    assertEquals(listOf(boosted, activePhoto, dormant, photoLess), order, "tier order (ttl=$ttl)")
                }
            }
        }

        "rotation: two viewers in one cell get different orders; one viewer pages stably; the next day differs" {
            runBlocking {
                seed(viewer)
                seed(otherViewer)
                // Thirty people in one spot: one tier, one score, one km bucket, so only the tiebreak orders them.
                val people = (0 until 30).map { id(100 + it) }
                people.forEach { seed(it, latitudeOffset = 0.002) }

                ttls.forEach { ttl ->
                    // Each viewer's whole deck: the thirty, plus the other viewer (also in this cell).
                    val mine = service(ttl).queryDeck(viewer, request(limit = 40)).items.map { it.userId }
                    val theirs = service(ttl).queryDeck(otherViewer, request(limit = 40)).items.map { it.userId }
                    assertEquals(31, mine.size)
                    assertEquals(31, theirs.size)
                    assertNotEquals(
                        mine.filter { UUID.fromString(it) in people },
                        theirs.filter { UUID.fromString(it) in people },
                        "two viewers in one cell share an order (ttl=$ttl)",
                    )

                    // Same viewer, same day: two pages of ten are the first twenty of one deck.
                    val deck = service(ttl)
                    val first = deck.queryDeck(viewer, request(limit = 10))
                    val second = deck.queryDeck(viewer, request(limit = 10, cursor = first.nextCursor))
                    val paged = (first.items + second.items).map { it.userId }
                    assertEquals(mine.take(20), paged, "paging changed the order (ttl=$ttl)")
                    assertEquals(mine, service(ttl).queryDeck(viewer, request(limit = 40)).items.map { it.userId }, "not stable within the day")

                    val tomorrow = service(ttl, at = today.plus(Duration.ofDays(1))).queryDeck(viewer, request(limit = 40)).items.map { it.userId }
                    assertEquals(mine.toSet(), tomorrow.toSet())
                    assertNotEquals(mine, tomorrow, "the order did not rotate the next day (ttl=$ttl)")
                }
            }
        }

        "likers are mixed in at most one in five, Pineapple first, with nothing on the card" {
            runBlocking {
                seed(viewer)
                // Forty people within a few hundred metres, then the likers about 20 km away: in natural
                // order every liker is pages away.
                val locals = (0 until 40).map { id(200 + it) }
                locals.forEachIndexed { i, local -> seed(local, latitudeOffset = (i % 8) * 0.0005, longitudeOffset = (i / 8) * 0.0005) }
                val likers = (0 until 4).map { id(300 + it) }
                val pineappleLikers = (0 until 2).map { id(310 + it) }
                val blockedLiker = id(320)
                val unmatchedLiker = id(321)
                val control = id(330)
                (likers + pineappleLikers + blockedLiker + unmatchedLiker + control).forEach { seed(it, latitudeOffset = 0.18) }
                (likers + blockedLiker + unmatchedLiker).forEach { dataSource.insertSwipeAction(it, viewer, SwipeAction.LIKE) }
                pineappleLikers.forEach { dataSource.insertSwipeAction(it, viewer, SwipeAction.PINEAPPLE_LIKE) }
                dataSource.insertBlock(viewer, blockedLiker)
                dataSource.exec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    viewer,
                    unmatchedLiker,
                    viewer,
                    unmatchedLiker,
                    viewer,
                )
                val allLikers = (likers + pineappleLikers).map { it.toString() }.toSet()

                ttls.forEach { ttl ->
                    val page = service(ttl).queryDeck(viewer, request(limit = 20)).items
                    val positions = page.indices.filter { page[it].userId in allLikers }
                    assertTrue(positions.isNotEmpty(), "no liker lifted onto the first page (ttl=$ttl)")
                    positions.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 5, "two likers within five cards: $positions (ttl=$ttl)") }
                    assertTrue(page[positions.first()].userId in pineappleLikers.map { it.toString() }, "a Pineapple Like sender is not first (ttl=$ttl)")

                    // Across pages too: page after page while locals remain, likers stay five apart.
                    val paging = service(ttl)
                    val first = paging.queryDeck(viewer, request(limit = 10))
                    val second = paging.queryDeck(viewer, request(limit = 10, cursor = first.nextCursor))
                    val third = paging.queryDeck(viewer, request(limit = 10, cursor = second.nextCursor))
                    val threePages = first.items + second.items + third.items
                    val pagedPositions = threePages.indices.filter { threePages[it].userId in allLikers }
                    assertTrue(pagedPositions.size >= 2, "too few likers over three pages: $pagedPositions (ttl=$ttl)")
                    pagedPositions.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 5, "likers within five cards across pages: $pagedPositions (ttl=$ttl)") }

                    // A lifted liker looks exactly like anyone else at that distance.
                    val dealt = service(ttl).dealAll(viewer, request(limit = 20))
                    val liker = dealt.first { it.userId in allLikers }
                    val other = dealt.first { it.userId == control.toString() }
                    assertEquals(other.copy(userId = "", rankToken = ""), liker.copy(userId = "", rankToken = ""), "a liker card differs (ttl=$ttl)")
                    assertFalse(dealt.any { it.userId == blockedLiker.toString() }, "a blocked liker was dealt (ttl=$ttl)")
                    assertFalse(dealt.any { it.userId == unmatchedLiker.toString() }, "an unmatched liker was dealt (ttl=$ttl)")
                }
            }
        }

        "prefer verified counts couple-verified above verified" {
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

                ttls.forEach { ttl ->
                    val order = service(ttl).queryDeck(viewer, request(verifiedPreferred = true)).items.map { UUID.fromString(it.userId) }
                    assertEquals(listOf(couple, verified, plain), order, "prefer verified order (ttl=$ttl)")
                    val off = service(ttl).queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                    assertEquals(listOf(plain, verified, couple), off, "distance order without the preference (ttl=$ttl)")
                }
            }
        }

        "a pass recycles after 30 days; likes, unmatched and reported pairs never do" {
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

                ttls.forEach { ttl ->
                    val dealt = service(ttl).queryDeck(viewer, request()).items.map { UUID.fromString(it.userId) }
                    assertEquals(listOf(oldPass), dealt, "only the 31-day-old pass recycles (ttl=$ttl)")
                }
                val repository = JdbcSwipeRepository(dataSource)
                assertTrue(repository.isActionTargetEligible(viewer, oldPass, 25_000))
                assertFalse(repository.isActionTargetEligible(viewer, recentPass, 25_000))
                assertFalse(repository.isActionTargetEligible(viewer, reported, 25_000))

                // A new decision on the recycled person replaces the expired pass instead of conflicting.
                val again = repository.recordSwipeAction(UUID.randomUUID(), viewer, oldPass, SwipeAction.PASS)
                assertTrue(again.recorded && again.newlyRecorded)
                assertEquals(1, dataSource.countLive(viewer, oldPass))
                ttls.forEach { ttl ->
                    assertTrue(service(ttl).queryDeck(viewer, request()).items.isEmpty(), "a fresh pass excludes again (ttl=$ttl)")
                }
            }
        }

        "relaxation widens age one rung at a time and marks every relaxed card" {
            runBlocking {
                seed(viewer)
                val inRange = id(600)
                val plusThree = id(601)
                val plusSix = id(602)
                val farOutside = id(603)
                seed(inRange, age = 33, latitudeOffset = 0.001)
                seed(plusThree, age = 37, latitudeOffset = 0.001)
                seed(plusSix, age = 40, latitudeOffset = 0.001)
                seed(farOutside, age = 50, latitudeOffset = 0.001)

                ttls.forEach { ttl ->
                    val items = service(ttl).queryDeck(viewer, request(minimumAge = 30, maximumAge = 35)).items
                    assertEquals(listOf(inRange, plusThree, plusSix).map { it.toString() }, items.map { it.userId }, "rung order (ttl=$ttl)")
                    assertEquals(listOf(false, true, true), items.map { it.outsideYourFilters }, "relaxed marks (ttl=$ttl)")
                }
            }
        }

        "the Boost cap holds across the relaxed append" {
            runBlocking {
                seed(viewer)
                val strictBoosted = id(700)
                val strictRegular = id(701)
                val relaxedBoosted = (0 until 3).map { id(710 + it) }
                val relaxedRegular = (0 until 8).map { id(720 + it) }
                seed(strictBoosted, age = 33, latitudeOffset = 0.001)
                seed(strictRegular, age = 33, latitudeOffset = 0.001)
                relaxedBoosted.forEach { seed(it, age = 37, latitudeOffset = 0.001) }
                relaxedRegular.forEach { seed(it, age = 37, latitudeOffset = 0.001) }
                (relaxedBoosted + strictBoosted).forEach { dataSource.insertBoostActivation(it) }
                val boosted = (relaxedBoosted + strictBoosted).map { it.toString() }.toSet()

                ttls.forEach { ttl ->
                    val page = service(ttl).queryDeck(viewer, request(limit = 12, minimumAge = 30, maximumAge = 35)).items
                    val positions = page.indices.filter { page[it].userId in boosted }
                    assertEquals(listOf(0, 4, 8), positions, "boosted cards outside the one-in-four slots: $positions (ttl=$ttl)")
                    assertEquals(strictBoosted.toString(), page[0].userId)
                    assertEquals(strictRegular.toString(), page[1].userId, "a relaxed card jumped an in-filter one (ttl=$ttl)")
                }
            }
        }
    })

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
): Int =
    connection.use { c ->
        c
            .prepareStatement("SELECT count(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL")
            .use { s ->
                s.setObject(1, actor)
                s.setObject(2, target)
                s.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
    }
