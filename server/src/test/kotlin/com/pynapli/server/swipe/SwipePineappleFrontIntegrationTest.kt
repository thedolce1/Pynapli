package com.pynapli.server.swipe

import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertClearedTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertHiddenProfile
import com.pynapli.server.grid.insertSwipeAction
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-3b (SWIPE_IMPLEMENTATION_SPEC "Super Like / Pineapple Like"): a live Pineapple Like puts its sender
 * at the front of the recipient's Swipe deck, openly badged with its note, at most three a page, newest
 * first; only inside the viewer's strict deck; never after a rewind; never on a Psync deck. Ordinary
 * likes stay invisible (SwipeRankingIntegrationTest "no signal").
 */
class SwipePineappleFrontIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val today: Instant = Instant.parse("2026-12-02T12:00:00Z")

        fun id(n: Int) = UUID.fromString("00000000-0000-0000-0000-00000%07d".format(n))

        val viewer = id(1)

        // S2-5: every case runs twice, uncached and through one shared candidate pool for the whole case
        // (so later deals in a case are served from the pool an earlier deal loaded).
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

        fun service() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource, candidatePoolCache = poolCache),
                blockRepository = JdbcBlockRepository(dataSource),
                clock = Clock.fixed(today, ZoneOffset.UTC),
            )

        fun request(
            limit: Int = 10,
            minimumAge: Int? = null,
            maximumAge: Int? = null,
        ) = SwipeDeckRequestDto(
            radiusMeters = 25_000,
            limit = limit,
            minimumAge = minimumAge,
            maximumAge = maximumAge,
            dealbreakers = setOf(SwipeDealbreakerKey.DISTANCE),
        )

        fun seed(
            userId: UUID,
            age: Int = 30,
            latitudeOffset: Double = 0.001,
        ) = dataSource.insertDiscoverableUser(userId, "Member", age, -79.38, 43.65 + latitudeOffset)

        // A live Pineapple Like from [sender] on the viewer, sent [minutesAgo] minutes ago.
        fun pineappleLike(
            sender: UUID,
            minutesAgo: Int,
            note: String? = null,
            travelLocationId: UUID? = null,
        ) {
            dataSource.insertSwipeAction(sender, viewer, SwipeAction.PINEAPPLE_LIKE, travelLocationId)
            dataSource.exec(
                "UPDATE swipe_actions SET created_at = now() - make_interval(mins => ?) WHERE actor_user_id = ? AND target_user_id = ?",
                minutesAgo,
                sender,
                viewer,
            )
            if (note != null) {
                dataSource.exec("UPDATE swipe_actions SET note_text = ? WHERE actor_user_id = ? AND target_user_id = ?", note, sender, viewer)
            }
        }

        suspend fun SwipeService.pages(base: SwipeDeckRequestDto): List<List<SwipeCardDto>> {
            val pages = mutableListOf<List<SwipeCardDto>>()
            var cursor: String? = null
            do {
                val page = queryDeck(viewer, base.copy(cursor = cursor))
                pages += page.items
                cursor = page.nextCursor
            } while (cursor != null && pages.size < 30)
            return pages
        }

        // Every page of one session, following the cursor (a deck of a few hundred at [base]'s limit).
        suspend fun SwipeService.allPages(
            base: SwipeDeckRequestDto,
            afterPage: (Int) -> Unit = {},
        ): List<List<SwipeCardDto>> {
            val pages = mutableListOf<List<SwipeCardDto>>()
            var cursor: String? = null
            do {
                val page = queryDeck(viewer, base.copy(cursor = cursor))
                pages += page.items
                afterPage(pages.size)
                cursor = page.nextCursor
            } while (cursor != null && pages.size < 60)
            return pages
        }

        // S2-3b review: more members in the "1 km" band than the session's stored window (200), and
        // [deep] Pineapple likers about 8 km away, so their natural place is past the window: the session
        // stores them only for their Pineapple Like. Sender i liked the viewer i + 1 minutes ago, so
        // index 0 is the newest.
        fun seedDeepDeck(deep: Int): Pair<List<UUID>, List<UUID>> {
            seed(viewer, latitudeOffset = 0.0)
            val locals = (0 until 210).map { id(600 + it) }
            locals.forEach { seed(it) }
            val senders = (0 until deep).map { id(900 + it) }
            senders.forEachIndexed { i, sender ->
                seed(sender, latitudeOffset = 0.07)
                pineappleLike(sender, minutesAgo = i + 1)
            }
            return locals to senders
        }

        // Fourteen locals in the "1 km" band, then five members about 8 km away (a later band, so naturally
        // the last five cards) who, with [withPineapples], Pineapple-liked the viewer (one with a note).
        // The senders are members 2, 5, 9, 13 and 17.
        fun seedDeck(withPineapples: Boolean): List<UUID> {
            seed(viewer, latitudeOffset = 0.0)
            val members = (0 until 19).map { id(100 + it) }
            val senderIndexes = setOf(2, 5, 9, 13, 17)
            members.forEachIndexed { i, member -> seed(member, latitudeOffset = if (i in senderIndexes) 0.07 else 0.001) }
            if (withPineapples) {
                pineappleLike(members[2], minutesAgo = 50)
                pineappleLike(members[17], minutesAgo = 10, note = "Loved your travel photos")
                pineappleLike(members[9], minutesAgo = 30)
                pineappleLike(members[5], minutesAgo = 20)
                pineappleLike(members[13], minutesAgo = 40)
            }
            return members
        }

        bothModes("Pineapple likers open the deck, newest first, three a page, badged with the note; no card twice or skipped") {
            runBlocking {
                val members = seedDeck(withPineapples = true)
                val newestFirst = listOf(members[17], members[5], members[9], members[13], members[2]).map { it.toString() }

                val pages = service().pages(request(limit = 5))
                val dealt = pages.flatten()
                assertEquals(members.map { it.toString() }.toSet(), dealt.map { it.userId }.toSet(), "every member dealt")
                assertEquals(dealt.size, dealt.map { it.userId }.toSet().size, "a member dealt twice")

                // Page 1: the three newest. Page 2 (re-ranked from the session's stored order): the other two.
                assertEquals(newestFirst.take(3), pages[0].take(3).map { it.userId })
                assertTrue(pages[0].take(3).all { it.pineappleLike })
                assertFalse(pages[0].drop(3).any { it.pineappleLike }, "more than three Pineapple cards opened page 1")
                assertEquals(newestFirst.drop(3), pages[1].take(2).map { it.userId })
                assertTrue(pages[1].take(2).all { it.pineappleLike })

                // Badged wherever dealt, and only the senders.
                assertEquals(newestFirst.toSet(), dealt.filter { it.pineappleLike }.map { it.userId }.toSet())
                assertEquals("Loved your travel photos", dealt.first { it.userId == members[17].toString() }.pineappleNote)
                assertTrue(dealt.filter { it.userId != members[17].toString() }.all { it.pineappleNote == null })
            }
        }

        bothModes("past the three front slots, the other Pineapple cards keep their natural place") {
            runBlocking {
                val members = seedDeck(withPineapples = false)
                val natural = service().queryDeck(viewer, request(limit = 30)).items.map { it.userId }
                assertEquals(members.size, natural.size)

                PynapliTestDatabase.reset()
                seedDeck(withPineapples = true)
                val onePage = service().queryDeck(viewer, request(limit = 30)).items
                val front = listOf(members[17], members[5], members[9]).map { it.toString() }
                assertEquals(front, onePage.take(3).map { it.userId })
                // Everyone else, the two older Pineapple cards included, in exactly the natural order.
                assertEquals(natural.filterNot { it in front }, onePage.drop(3).map { it.userId })
                assertTrue(onePage.filter { it.userId == members[13].toString() || it.userId == members[2].toString() }.all { it.pineappleLike })
            }
        }

        bothModes("a Pineapple liker the viewer would not otherwise be dealt is never dealt") {
            runBlocking {
                seed(viewer, latitudeOffset = 0.0)
                // A full in-filter deck (ages 30..35), so nothing relaxes.
                val locals = (0 until 30).map { id(200 + it) }
                locals.forEach { seed(it, age = 32) }
                val tooOld = id(300)
                val tooFar = id(301)
                val blocked = id(302)
                val blockedViewer = id(303)
                val hidden = id(304)
                val unmatched = id(305)
                val passed = id(306)
                seed(tooOld, age = 50)
                // About 110 km away: outside the 25 km radius.
                seed(tooFar, age = 32, latitudeOffset = 1.0)
                listOf(blocked, blockedViewer, hidden, unmatched, passed).forEach { seed(it, age = 32) }
                val senders = listOf(tooOld, tooFar, blocked, blockedViewer, hidden, unmatched, passed)
                senders.forEachIndexed { i, sender -> pineappleLike(sender, minutesAgo = i + 1) }
                dataSource.insertBlock(viewer, blocked)
                dataSource.insertBlock(blockedViewer, viewer)
                dataSource.insertHiddenProfile(viewer, hidden)
                dataSource.exec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    viewer,
                    unmatched,
                    viewer,
                    unmatched,
                    viewer,
                )
                dataSource.insertSwipeAction(viewer, passed, SwipeAction.PASS)

                val dealt = service().pages(request(limit = 10, minimumAge = 30, maximumAge = 35)).flatten()
                assertEquals(locals.map { it.toString() }.toSet(), dealt.map { it.userId }.toSet())
                assertFalse(dealt.any { it.pineappleLike }, "an excluded Pineapple liker was dealt")
            }
        }

        bothModes("a rewound Pineapple Like leaves no badge and no front placement") {
            runBlocking {
                seed(viewer, latitudeOffset = 0.0)
                val near = (0 until 8).map { id(400 + it) }
                near.forEach { seed(it) }
                // About 20 km: naturally the last card.
                val rewound = id(410)
                seed(rewound, latitudeOffset = 0.18)
                pineappleLike(rewound, minutesAgo = 5, note = "Hi")
                dataSource.exec("UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ? AND target_user_id = ?", rewound, viewer)

                val items = service().queryDeck(viewer, request(limit = 20)).items
                assertEquals(rewound.toString(), items.last().userId)
                assertFalse(items.last().pineappleLike)
                assertNull(items.last().pineappleNote)
            }
        }

        bothModes("a Pineapple liker past the stored window opens a later page, badged, when its turn comes") {
            runBlocking {
                // Four newer likers and the deep one (the oldest), all past the window.
                val (locals, senders) = seedDeepDeck(deep = 5)
                val deepOne = senders.last()

                val pages = service().allPages(request(limit = 30))
                val dealt = pages.flatten()
                assertEquals((locals + senders).map { it.toString() }.toSet(), dealt.map { it.userId }.toSet(), "every member dealt")
                assertEquals(dealt.size, dealt.map { it.userId }.toSet().size, "a member dealt twice")

                // Page 1: the three newest. Page 2 (the stored order): the fourth, then the deep one.
                assertEquals(senders.take(3).map { it.toString() }, pages[0].take(3).map { it.userId })
                assertEquals(listOf(senders[3], deepOne).map { it.toString() }, pages[1].take(2).map { it.userId })
                assertTrue(pages[1].take(2).all { it.pineappleLike })
                assertFalse(pages[1].drop(2).any { it.pineappleLike })
            }
        }

        bothModes("a deep Pineapple Like rewound mid-session comes back only in its natural band, unbadged") {
            runBlocking {
                // Thirteen deep likers: the three newest open page 1; the other ten are rewound after it.
                val (locals, senders) = seedDeepDeck(deep = 13)
                val rewound = senders.drop(3)

                val pages =
                    service().allPages(request(limit = 30)) { pageCount ->
                        if (pageCount == 1) {
                            rewound.forEach {
                                dataSource.exec(
                                    "UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ? AND target_user_id = ?",
                                    it,
                                    viewer,
                                )
                            }
                        }
                    }
                val dealt = pages.flatten().map { it.userId }
                assertEquals(senders.take(3).map { it.toString() }, pages[0].take(3).map { it.userId })
                assertEquals((locals + senders).map { it.toString() }.toSet(), dealt.toSet(), "every member dealt")
                assertEquals(dealt.size, dealt.toSet().size, "a member dealt twice")

                // Never ahead of a nearer card: every rewound sender comes after every local.
                val lastLocal = locals.maxOf { dealt.indexOf(it.toString()) }
                val firstRewound = rewound.minOf { dealt.indexOf(it.toString()) }
                assertTrue(firstRewound > lastLocal, "a rewound Pineapple liker was dealt ahead of a nearer card")
                assertFalse(pages.flatten().any { it.userId in rewound.map { r -> r.toString() } && (it.pineappleLike || it.pineappleNote != null) })
            }
        }

        bothModes("a Pineapple Like sent in Travel mode is placed only within 24 h after the trip ended") {
            runBlocking {
                seed(viewer, latitudeOffset = 0.0)
                val near = (0 until 8).map { id(700 + it) }
                near.forEach { seed(it) }
                // About 20 km: naturally the last cards.
                val stale = id(710)
                val inTail = id(711)
                seed(stale, latitudeOffset = 0.18)
                seed(inTail, latitudeOffset = 0.18)
                val staleTrip = dataSource.insertClearedTravelLocation(stale, "Montreal", 45.50, -73.57, clearedHoursAgo = 36)
                val tailTrip = dataSource.insertClearedTravelLocation(inTail, "Montreal", 45.50, -73.57, clearedHoursAgo = 12)
                pineappleLike(stale, minutesAgo = 37 * 60, note = "From the trip", travelLocationId = staleTrip)
                pineappleLike(inTail, minutesAgo = 13 * 60, note = "Still in the tail", travelLocationId = tailTrip)

                val items = service().queryDeck(viewer, request(limit = 20)).items
                assertEquals(inTail.toString(), items.first().userId)
                assertTrue(items.first().pineappleLike)
                assertEquals("Still in the tail", items.first().pineappleNote)
                val staleCard = items.single { it.userId == stale.toString() }
                assertEquals(stale.toString(), items.last().userId)
                assertFalse(staleCard.pineappleLike)
                assertNull(staleCard.pineappleNote)
            }
        }

        bothModes("a Psync deck is unaffected: no badge, no front placement") {
            runBlocking {
                seed(viewer, latitudeOffset = 0.0)
                // The partner lives outside the radius, so they are not in the deck themselves.
                val partner = id(2)
                seed(partner, latitudeOffset = 1.0)
                val near = (0 until 8).map { id(500 + it) }
                near.forEach { seed(it) }
                val liker = id(510)
                seed(liker, latitudeOffset = 0.18)
                pineappleLike(liker, minutesAgo = 5, note = "Hi")

                val items = service().queryDeckForPsync(viewer, partner, request(limit = 20)).items
                assertEquals(liker.toString(), items.last().userId)
                assertFalse(items.any { it.pineappleLike || it.pineappleNote != null })

                // Control: the viewer's own deck deals the same liker first, badged.
                val own = service().queryDeck(viewer, request(limit = 20)).items
                assertEquals(liker.toString(), own.first().userId)
                assertTrue(own.first().pineappleLike)
                assertEquals("Hi", own.first().pineappleNote)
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
