package com.pynapli.server.swipe

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSwipeAction
import com.pynapli.server.grid.markProfileVerified
import com.pynapli.server.grid.setProfileGender
import com.pynapli.server.psync.targetAdmitsLikeFrom
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeActionRequestDto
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * S2-4a Swipe mutual match (SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)"): member kinds derived
 * server-side, "Matches you" (default) vs "Everyone" in both directions, "Who can like me" on the deck,
 * the like, the Pineapple Like, rewind and Psync, the like-back exemption, a hidden partner never making
 * anyone a couple, and the empty-state signal. Deck tests run uncached and through the shared pool.
 */
class SwipeMutualMatchIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        var poolCache: SwipeCandidatePoolCache = DisabledSwipeCandidatePoolCache

        beforeTest {
            PynapliTestDatabase.reset()
            // A pool cached by the previous test would outlive the reset (single-mode tests run uncached).
            poolCache = DisabledSwipeCandidatePoolCache
        }

        val today: Instant = Instant.parse("2026-12-03T12:00:00Z")

        fun id(n: Int) = UUID.fromString("00000000-0000-0000-0000-00000%07d".format(n))

        val viewer = id(1)

        fun bothModes(
            name: String,
            body: suspend () -> Unit,
        ) {
            name {
                poolCache = DisabledSwipeCandidatePoolCache
                body()
            }
            "$name (shared pool)" {
                poolCache = CountingPoolCache(InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 64))
                body()
            }
        }

        fun service() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource, candidatePoolCache = poolCache),
                blockRepository = JdbcBlockRepository(dataSource),
                clock = Clock.fixed(today, ZoneOffset.UTC),
            )

        // Distance locked, so a thin deck never relaxes its radius to the far partners seeded below.
        fun request(showEveryone: Boolean = false) = SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20, showEveryone = showEveryone, dealbreakers = setOf(SwipeDealbreakerKey.DISTANCE))

        fun seed(
            userId: UUID,
            gender: String? = null,
            latitudeOffset: Double = 0.001,
        ) {
            dataSource.insertDiscoverableUser(userId, "Member", 30, -79.38, 43.65 + latitudeOffset)
            if (gender != null) dataSource.setProfileGender(userId, gender)
        }

        fun lookingFor(
            userId: UUID,
            vararg kinds: String,
        ) = dataSource.mmExec("UPDATE profiles SET looking_for = ?::text[] WHERE user_id = ?", kinds.toList(), userId)

        fun likesFrom(
            userId: UUID,
            vararg kinds: String,
        ) = dataSource.mmExec("UPDATE discovery_settings SET likes_from = ?::text[] WHERE user_id = ?", kinds.toList(), userId)

        /** A couple: [member] (near) linked both ways to [partner] (far, never in the deck). */
        fun couple(
            member: UUID,
            partner: UUID,
            gender: String = "man",
            partnerVisibility: String = "public",
        ) {
            seed(member, gender)
            seed(partner, "woman", latitudeOffset = 1.0)
            dataSource.insertActiveProfileLink(member, partner)
            dataSource.insertActiveProfileLink(partner, member)
            dataSource.mmExec("UPDATE discovery_settings SET partner_visibility = ? WHERE user_id = ?", partnerVisibility, member)
        }

        suspend fun dealt(req: SwipeDeckRequestDto = request()): Set<UUID> = service().queryDeck(viewer, req).items.mapTo(mutableSetOf()) { UUID.fromString(it.userId) }

        "member kinds: own kinds from the link (either direction, active partner) or the gender; Everyone blanks looking-for" {
            val man = id(10)
            val transWoman = id(11)
            val transMan = id(12)
            val nonBinary = id(13)
            val selfDescribe = id(14)
            val noGender = id(15)
            val linkedOneWay = id(16)
            val linkedPartner = id(17)
            val deletedPartnerOf = id(18)
            val deletedPartner = id(19)
            seed(man, "man")
            seed(transWoman, "trans_woman")
            seed(transMan, "trans_man")
            seed(nonBinary, "non_binary")
            seed(selfDescribe, "self_describe")
            seed(noGender)
            seed(linkedOneWay, "woman")
            seed(linkedPartner, "man")
            // Only the partner's row points at the member: the member is still a couple.
            dataSource.insertActiveProfileLink(linkedPartner, linkedOneWay)
            seed(deletedPartnerOf, "woman")
            seed(deletedPartner, "man")
            dataSource.insertActiveProfileLink(deletedPartnerOf, deletedPartner)
            dataSource.mmExec("UPDATE users SET status = 'deleted', deleted_at = now() WHERE id = ?", deletedPartner)
            lookingFor(man, "single_woman", "couple")

            dataSource.connection.use { c ->
                fun kinds(user: UUID) = c.loadSwipeMutualMatch(user, showEveryone = false).viewerKinds
                assertEquals(setOf("single_man"), kinds(man))
                assertEquals(setOf("single_woman", "single_other"), kinds(transWoman))
                assertEquals(setOf("single_man", "single_other"), kinds(transMan))
                assertEquals(setOf("single_other"), kinds(nonBinary))
                assertEquals(emptySet(), kinds(selfDescribe))
                assertEquals(emptySet(), kinds(noGender))
                assertEquals(setOf("couple"), kinds(linkedOneWay))
                assertEquals(setOf("couple"), kinds(linkedPartner))
                // A partner who left does not make a couple.
                assertEquals(setOf("single_woman"), kinds(deletedPartnerOf))
                assertEquals(setOf("couple", "single_woman"), c.loadSwipeMutualMatch(man, showEveryone = false).viewerLookingFor)
                assertEquals(emptySet(), c.loadSwipeMutualMatch(man, showEveryone = true).viewerLookingFor)
            }
        }

        bothModes("Matches you holds both directions; Everyone drops it; a thin deck never relaxes it") {
            runBlocking {
                seed(viewer, "man")
                lookingFor(viewer, "single_woman")
                val woman = id(20)
                val manTarget = id(21)
                val womanWantsCouples = id(22)
                val womanWantsMen = id(23)
                val transWoman = id(24)
                val selfDescribe = id(25)
                seed(woman, "woman")
                seed(manTarget, "man")
                seed(womanWantsCouples, "woman")
                lookingFor(womanWantsCouples, "couple")
                seed(womanWantsMen, "woman")
                lookingFor(womanWantsMen, "single_man", "couple")
                seed(transWoman, "trans_woman")
                seed(selfDescribe, "self_describe")

                val matches = dealt()
                assertEquals(setOf(woman, womanWantsMen, transWoman), matches, "Matches you")
                // A thin deck relaxes (radius unlocked here: nobody else exists), yet never relaxes Matches
                // you, and nobody is marked outside the filters for it: they are simply not dealt.
                val relaxable = service().queryDeck(viewer, request().copy(dealbreakers = emptySet()))
                assertEquals(matches, relaxable.items.mapTo(mutableSetOf()) { UUID.fromString(it.userId) })
                assertFalse(relaxable.items.any { it.outsideYourFilters })

                val everyone = dealt(request(showEveryone = true))
                assertEquals(setOf(woman, manTarget, womanWantsCouples, womanWantsMen, transWoman, selfDescribe), everyone, "Everyone")

                // Looking for anyone: only the targets' side remains.
                lookingFor(viewer)
                assertEquals(setOf(woman, manTarget, womanWantsMen, transWoman, selfDescribe), dealt(), "viewer looks for anyone")
            }
        }

        bothModes("Who can like me hides the target in Matches you and Everyone, by the viewer's own kind") {
            runBlocking {
                seed(viewer, "man")
                val couplesOnly = id(30)
                val menWelcome = id(31)
                val anyone = id(32)
                seed(couplesOnly, "woman")
                likesFrom(couplesOnly, "couple")
                seed(menWelcome, "woman")
                likesFrom(menWelcome, "single_man", "single_woman")
                seed(anyone, "woman")

                assertEquals(setOf(menWelcome, anyone), dealt())
                assertEquals(setOf(menWelcome, anyone), dealt(request(showEveryone = true)))

                // The same viewer as part of a couple: now couples-only admits them, men-only does not.
                val partner = id(33)
                seed(partner, "woman", latitudeOffset = 1.0)
                dataSource.insertActiveProfileLink(viewer, partner)
                dataSource.insertActiveProfileLink(partner, viewer)
                assertEquals(setOf(couplesOnly, anyone), dealt(request(showEveryone = true)))
            }
        }

        bothModes("a hidden partner never makes a target count as a couple") {
            runBlocking {
                seed(viewer, "woman")
                val hiddenCouple = id(40)
                val visibleCouple = id(42)
                val verifiedOnlyCouple = id(44)
                couple(hiddenCouple, id(41), partnerVisibility = "hidden")
                couple(visibleCouple, id(43))
                couple(verifiedOnlyCouple, id(45), partnerVisibility = "verified_only")

                lookingFor(viewer, "couple")
                // Only the couple whose partner this (unverified) viewer can see counts as a couple.
                assertEquals(setOf(visibleCouple), dealt())
                lookingFor(viewer, "single_man")
                // ...and the others are, to this viewer, single men.
                assertEquals(setOf(hiddenCouple, verifiedOnlyCouple), dealt())
                // A verified viewer sees the verified-only partner.
                dataSource.markProfileVerified(viewer)
                assertEquals(setOf(hiddenCouple), dealt())
                lookingFor(viewer, "couple")
                assertEquals(setOf(visibleCouple, verifiedOnlyCouple), dealt())
            }
        }

        "a like or Pineapple Like toward someone who does not take likes from the viewer is INVALID_SWIPE_TARGET; a pass is not refused" {
            runBlocking {
                seed(viewer, "man")
                val target = id(50)
                val other = id(51)
                seed(target, "woman")
                seed(other, "woman")
                val deck = service().queryDeck(viewer, request())
                // Dealt before the target restricted likes (a stale card).
                likesFrom(target, "couple")
                likesFrom(other, "couple")

                fun req(
                    to: UUID,
                    action: String,
                ): SwipeActionRequestDto =
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = deck.deckSessionId,
                        cardToken = deck.items.single { it.userId == to.toString() }.rankToken,
                        targetUserId = to.toString(),
                        action = action,
                    )
                assertEquals("INVALID_SWIPE_TARGET", assertFailsWith<SwipeException> { service().submitAction(viewer, req(target, SwipeAction.LIKE)) }.code)
                assertEquals(
                    "INVALID_SWIPE_TARGET",
                    assertFailsWith<SwipeException> { service().submitAction(viewer, req(target, SwipeAction.PINEAPPLE_LIKE)) }.code,
                )
                assertEquals(0, dataSource.countSwipeActionsBetween(viewer, target))
                // A pass is just a pass.
                assertTrue(service().submitAction(viewer, req(other, SwipeAction.PASS)).recorded)
            }
        }

        "like-back exemption: a target who already likes the viewer may be liked back, and it matches" {
            runBlocking {
                seed(viewer, "man")
                val target = id(60)
                seed(target, "woman")
                dataSource.insertSwipeAction(target, viewer, SwipeAction.LIKE)
                val deck = service().queryDeck(viewer, request())
                likesFrom(target, "couple")
                val response =
                    service().submitAction(
                        viewer,
                        SwipeActionRequestDto(
                            actionId = UUID.randomUUID().toString(),
                            deckSessionId = deck.deckSessionId,
                            cardToken = deck.items.single { it.userId == target.toString() }.rankToken,
                            targetUserId = target.toString(),
                            action = SwipeAction.LIKE,
                        ),
                    )
                assertTrue(response.recorded)
                assertNotNull(response.match)

                // Even so, the deck never deals such a liker (dealing them would say who liked the viewer).
                val liker = id(61)
                seed(liker, "woman")
                dataSource.insertSwipeAction(liker, viewer, SwipeAction.LIKE)
                likesFrom(liker, "couple")
                assertFalse(liker in dealt(request(showEveryone = true)))
            }
        }

        "rewind does not re-deal someone who no longer takes likes from the viewer" {
            runBlocking {
                seed(viewer, "man")
                val target = id(70)
                seed(target, "woman")
                val deck = service().queryDeck(viewer, request())
                service().submitAction(
                    viewer,
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = deck.deckSessionId,
                        cardToken = deck.items.single { it.userId == target.toString() }.rankToken,
                        targetUserId = target.toString(),
                        action = SwipeAction.PASS,
                    ),
                )
                likesFrom(target, "single_woman")
                assertFalse(service().rewind(viewer).rewound)
            }
        }

        "Psync: the couple's deck and the delivered likes respect Who can like me" {
            runBlocking {
                val partner = id(80)
                seed(viewer, "man")
                seed(partner, "woman")
                dataSource.insertActiveProfileLink(viewer, partner)
                dataSource.insertActiveProfileLink(partner, viewer)
                val singlesOnly = id(81)
                val couplesWelcome = id(82)
                val wantsSingles = id(83)
                seed(singlesOnly, "woman")
                likesFrom(singlesOnly, "single_man", "single_woman")
                seed(couplesWelcome, "woman")
                likesFrom(couplesWelcome, "couple")
                // Looking for singles only: a Psync deck is dealt as Everyone (who-can-like-me only).
                seed(wantsSingles, "woman")
                lookingFor(wantsSingles, "single_man")

                val psyncDeck =
                    service()
                        .queryDeckForPsync(viewer, partner, SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20))
                        .items
                        .mapTo(mutableSetOf()) { UUID.fromString(it.userId) }
                assertFalse(singlesOnly in psyncDeck)
                assertTrue(couplesWelcome in psyncDeck)
                assertTrue(wantsSingles in psyncDeck)

                dataSource.connection.use { c ->
                    assertFalse(c.targetAdmitsLikeFrom(singlesOnly, viewer))
                    assertTrue(c.targetAdmitsLikeFrom(couplesWelcome, partner))
                    // Liking back is always allowed.
                    dataSource.insertSwipeAction(singlesOnly, partner, SwipeAction.LIKE)
                    assertTrue(c.targetAdmitsLikeFrom(singlesOnly, partner))
                }
            }
        }

        bothModes("empty Matches you page: everyoneWouldShowMore only when Everyone would deal someone") {
            runBlocking {
                seed(viewer, "man")
                lookingFor(viewer, "couple")
                val single = id(90)
                seed(single, "woman")
                val matchesPage = service().queryDeck(viewer, request())
                assertTrue(matchesPage.items.isEmpty())
                assertTrue(matchesPage.everyoneWouldShowMore)
                val everyonePage = service().queryDeck(viewer, request(showEveryone = true))
                assertEquals(listOf(single.toString()), everyonePage.items.map { it.userId })
                assertFalse(everyonePage.everyoneWouldShowMore)

                // Who can like me still applies to the probe: nobody to show, so no button.
                likesFrom(single, "couple")
                val empty = service().queryDeck(viewer, request())
                assertTrue(empty.items.isEmpty())
                assertFalse(empty.everyoneWouldShowMore)
            }
        }
    })

private fun DataSource.mmExec(
    sql: String,
    vararg args: Any?,
) {
    connection.use { c ->
        c.prepareStatement(sql).use { statement ->
            args.forEachIndexed { i, arg ->
                when (arg) {
                    is List<*> -> statement.setArray(i + 1, c.createArrayOf("text", arg.map { it as String }.toTypedArray()))
                    else -> statement.setObject(i + 1, arg)
                }
            }
            statement.executeUpdate()
        }
    }
}

private fun DataSource.countSwipeActionsBetween(
    actor: UUID,
    target: UUID,
): Int =
    connection.use { c ->
        c.prepareStatement("SELECT count(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?").use { statement ->
            statement.setObject(1, actor)
            statement.setObject(2, target)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }
