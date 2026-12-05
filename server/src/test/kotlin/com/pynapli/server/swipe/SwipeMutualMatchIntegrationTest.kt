package com.pynapli.server.swipe

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSwipeAction
import com.pynapli.server.grid.markProfileVerified
import com.pynapli.server.grid.setProfileGender
import com.pynapli.server.psync.targetAdmitsLikeFrom
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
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
import kotlin.test.assertTrue

/**
 * S2-4a Swipe mutual match (SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)"): member kinds derived
 * server-side, "Matches you" (default) vs "Everyone" in both directions, "Who can like me" on the deck,
 * the like, the Pineapple Like, rewind and Psync, no like-back exemption on the deck (no "did X like me"
 * oracle), a hidden partner never making anyone a couple (a target's side, and the liker's side: a linked
 * member is a couple to a target only when their partner is shown to it), and the empty-state signal.
 * Deck tests run uncached and through the shared pool.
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

        val contactTokens = ContactBlockTokens.localDevelopment()
        val contactBlocks = JdbcContactBlockVisibility(dataSource, contactTokens)

        fun service(subscriptions: SubscriptionService? = null) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource, candidatePoolCache = poolCache),
                blockRepository = JdbcBlockRepository(dataSource),
                subscriptionService = subscriptions,
                clock = Clock.fixed(today, ZoneOffset.UTC),
                contactBlockVisibility = contactBlocks,
            )

        /** [blocker] hides from [target] ("Hide from people you know"): a bound row, or an exempt one. */
        fun hidesFrom(
            blocker: UUID,
            target: UUID,
            exempt: Boolean = false,
        ) {
            val emailToken = contactTokens.emailToken("member-$target@example.test")
            dataSource.mmExec("UPDATE users SET contact_token = ? WHERE id = ?", contactTokens.memberToken(emailToken), target)
            dataSource.mmExec(
                "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(),
                blocker,
                emailToken,
                if (exempt) contactTokens.exemptToken(target) else contactTokens.targetToken(target),
            )
        }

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
            // A retired key (gender self_describe, S2-4c) an older replica could still write: no kind.
            val legacyKey = id(14)
            val noGender = id(15)
            val linkedOneWay = id(16)
            val linkedPartner = id(17)
            val deletedPartnerOf = id(18)
            val deletedPartner = id(19)
            seed(man, "man")
            seed(transWoman, "trans_woman")
            seed(transMan, "trans_man")
            seed(nonBinary, "non_binary")
            seed(legacyKey, "self_describe")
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
                assertEquals(emptySet(), kinds(legacyKey))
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
                // Has not picked a gender yet (S2-4c): no kind, so dealt only where nobody's kind is asked.
                val noGender = id(25)
                seed(woman, "woman")
                seed(manTarget, "man")
                seed(womanWantsCouples, "woman")
                lookingFor(womanWantsCouples, "couple")
                seed(womanWantsMen, "woman")
                lookingFor(womanWantsMen, "single_man", "couple")
                seed(transWoman, "trans_woman")
                seed(noGender)

                val matches = dealt()
                assertEquals(setOf(woman, womanWantsMen, transWoman), matches, "Matches you")
                // A thin deck relaxes (radius unlocked here: nobody else exists), yet never relaxes Matches
                // you, and nobody is marked outside the filters for it: they are simply not dealt.
                val relaxable = service().queryDeck(viewer, request().copy(dealbreakers = emptySet()))
                assertEquals(matches, relaxable.items.mapTo(mutableSetOf()) { UUID.fromString(it.userId) })
                assertFalse(relaxable.items.any { it.outsideYourFilters })

                val everyone = dealt(request(showEveryone = true))
                assertEquals(setOf(woman, manTarget, womanWantsCouples, womanWantsMen, transWoman, noGender), everyone, "Everyone")

                // Looking for anyone: only the targets' side remains.
                lookingFor(viewer)
                assertEquals(setOf(woman, manTarget, womanWantsMen, transWoman, noGender), dealt(), "viewer looks for anyone")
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

        "no like-back exemption: toward someone who excludes the viewer, a like, a Pineapple Like and a noted one answer the same whether or not they like the viewer" {
            runBlocking {
                seed(viewer, "man")
                val liker = id(60)
                val nonLiker = id(61)
                val control = id(62)
                seed(liker, "woman")
                seed(nonLiker, "woman")
                seed(control, "woman")
                dataSource.insertSwipeAction(liker, viewer, SwipeAction.LIKE)
                // Free viewer, no Pineapple Likes to spend, and notes off everywhere: without the likes_from
                // refusal these would answer PINEAPPLE_LIKE_INVENTORY_REQUIRED / PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED.
                val subscriptions = SubscriptionService(JdbcSubscriptionRepository(dataSource))
                val deck = service(subscriptions).queryDeck(viewer, request())
                listOf(liker, nonLiker, control).forEach { dataSource.mmExec("UPDATE discovery_settings SET allow_intro_notes = false WHERE user_id = ?", it) }
                // Dealt before both restricted likes (stale cards).
                likesFrom(liker, "couple")
                likesFrom(nonLiker, "couple")

                fun req(
                    to: UUID,
                    action: String,
                    note: String? = null,
                ): SwipeActionRequestDto =
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = deck.deckSessionId,
                        cardToken = deck.items.single { it.userId == to.toString() }.rankToken,
                        targetUserId = to.toString(),
                        action = action,
                        noteText = note,
                    )

                suspend fun code(request: SwipeActionRequestDto): String = assertFailsWith<SwipeException> { service(subscriptions).submitAction(viewer, request) }.code

                // The control target shows the later checks are live for this viewer.
                assertEquals("PINEAPPLE_LIKE_INVENTORY_REQUIRED", code(req(control, SwipeAction.PINEAPPLE_LIKE)))
                assertEquals("PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED", code(req(control, SwipeAction.PINEAPPLE_LIKE, note = "Hi there")))
                listOf(liker, nonLiker).forEach { target ->
                    assertEquals("INVALID_SWIPE_TARGET", code(req(target, SwipeAction.LIKE)), "like")
                    assertEquals("INVALID_SWIPE_TARGET", code(req(target, SwipeAction.PINEAPPLE_LIKE)), "Pineapple Like, no inventory")
                    assertEquals("INVALID_SWIPE_TARGET", code(req(target, SwipeAction.PINEAPPLE_LIKE, note = "Hi there")), "noted, notes off")
                    assertEquals(0, dataSource.countSwipeActionsBetween(viewer, target))
                }

                // The deck never deals such a liker either (dealing them would say who liked the viewer).
                val freshLiker = id(63)
                seed(freshLiker, "woman")
                dataSource.insertSwipeAction(freshLiker, viewer, SwipeAction.LIKE)
                likesFrom(freshLiker, "couple")
                assertFalse(freshLiker in dealt(request(showEveryone = true)))
            }
        }

        "at 0 likes, a like toward someone who does not take likes from the viewer answers OUT_OF_LIKES like any other (S2-6a review)" {
            runBlocking {
                seed(viewer, "man")
                val excluding = id(80)
                val open = id(81)
                seed(excluding, "woman")
                seed(open, "woman")
                val subscriptions = SubscriptionService(JdbcSubscriptionRepository(dataSource))
                val deck = service(subscriptions).queryDeck(viewer, request())
                // Dealt before the restriction (a stale card), and the Free viewer's likes are used up.
                likesFrom(excluding, "couple")
                dataSource.setLikeWindow(viewer, today.minus(Duration.ofHours(1)), used = 50)

                for (target in listOf(excluding, open)) {
                    val like =
                        SwipeActionRequestDto(
                            actionId = UUID.randomUUID().toString(),
                            deckSessionId = deck.deckSessionId,
                            cardToken = deck.items.single { it.userId == target.toString() }.rankToken,
                            targetUserId = target.toString(),
                            action = SwipeAction.LIKE,
                        )
                    val refused = assertFailsWith<SwipeException> { service(subscriptions).submitAction(viewer, like) }
                    // Nothing about what the target allows can be probed without spending a like.
                    assertEquals("OUT_OF_LIKES", refused.code, "toward $target")
                }
            }
        }

        "rewind never re-deals someone the deck would not deal: a pass or a like, whether or not they like the viewer" {
            runBlocking {
                seed(viewer, "man")
                val passed = id(70)
                val liked = id(71)
                seed(passed, "woman")
                seed(liked, "woman")
                // Both like the viewer (raw rows: no match is made).
                dataSource.insertSwipeAction(passed, viewer, SwipeAction.LIKE)
                val deck = service().queryDeck(viewer, request())

                fun req(
                    to: UUID,
                    action: String,
                ) = SwipeActionRequestDto(
                    actionId = UUID.randomUUID().toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single { it.userId == to.toString() }.rankToken,
                    targetUserId = to.toString(),
                    action = action,
                )

                fun rewindable(): UUID? = dataSource.connection.use { it.findLatestRewindableAction(viewer, SWIPE_MAX_RADIUS_METERS) }?.targetUserId

                // A pass on a liker.
                service().submitAction(viewer, req(passed, SwipeAction.PASS))
                assertEquals(passed, rewindable())
                likesFrom(passed, "single_woman")
                assertEquals(null, rewindable())

                // A like on someone who likes the viewer afterwards (no match row: their like is raw).
                assertTrue(service().submitAction(viewer, req(liked, SwipeAction.LIKE)).recorded)
                dataSource.insertSwipeAction(liked, viewer, SwipeAction.LIKE)
                assertEquals(liked, rewindable())
                likesFrom(liked, "couple")
                assertEquals(null, rewindable())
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
                    // Both partners liked: read as the couple (the delivered likes name each other).
                    assertFalse(c.targetAdmitsLikeFrom(singlesOnly, viewer, together = true))
                    assertTrue(c.targetAdmitsLikeFrom(couplesWelcome, partner, together = true))
                    // A lone partner's like: solo Swipe's rule. Partner public, so still a couple.
                    assertTrue(c.targetAdmitsLikeFrom(couplesWelcome, viewer, together = false))
                    // No exemption in the gate itself: a target who already likes a partner is the match
                    // path of resolveMatches (PsyncSessionServiceIntegrationTest), not an admitted like.
                    dataSource.insertSwipeAction(singlesOnly, partner, SwipeAction.LIKE)
                    assertFalse(c.targetAdmitsLikeFrom(singlesOnly, partner, together = true))
                }
                // The viewer hides their partner: their LONE like reads as a single man, so couples-only
                // refuses it (and never learns of the partner), while singles-only admits it. Together,
                // the pair is named anyway, so they stay a couple.
                dataSource.mmExec("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", viewer)
                dataSource.connection.use { c ->
                    assertFalse(c.targetAdmitsLikeFrom(couplesWelcome, viewer, together = false))
                    assertTrue(c.targetAdmitsLikeFrom(singlesOnly, viewer, together = false))
                    assertTrue(c.targetAdmitsLikeFrom(couplesWelcome, viewer, together = true))
                }
            }
        }

        bothModes("Who can like me: a linked viewer is a couple to a target only when their partner is shown to that target") {
            runBlocking {
                val partner = id(100)
                couple(viewer, partner, gender = "man", partnerVisibility = "public")
                val couplesOnly = id(101)
                val menOnly = id(102)
                val anyone = id(103)
                seed(couplesOnly, "woman")
                likesFrom(couplesOnly, "couple")
                seed(menOnly, "woman")
                likesFrom(menOnly, "single_man")
                seed(anyone, "woman")

                fun visibility(value: String) = dataSource.mmExec("UPDATE discovery_settings SET partner_visibility = ? WHERE user_id = ?", value, viewer)

                // Public partner: a couple to everyone.
                assertEquals(setOf(couplesOnly, anyone), dealt(request(showEveryone = true)), "public")
                // Hidden partner: a single man to everyone, so couples-only never tells them about it.
                visibility("hidden")
                assertEquals(setOf(menOnly, anyone), dealt(request(showEveryone = true)), "hidden")
                // Verified only: a couple only to verified targets.
                visibility("verified_only")
                assertEquals(setOf(menOnly, anyone), dealt(request(showEveryone = true)), "verified only, nobody verified")
                dataSource.markProfileVerified(couplesOnly)
                assertEquals(setOf(couplesOnly, menOnly, anyone), dealt(request(showEveryone = true)), "verified only, couples-only verified")
                dataSource.markProfileVerified(menOnly)
                assertEquals(setOf(couplesOnly, anyone), dealt(request(showEveryone = true)), "verified only, both verified")
                // Public again. The partner's contact blocks are deliberately never read for this gate (reading
                // them would let a couple confirm whose address a block names by watching this deck): a bound
                // block toward couples-only changes nothing, the viewer is still a couple to everyone.
                visibility("public")
                hidesFrom(partner, couplesOnly)
                hidesFrom(partner, menOnly, exempt = true)
                assertEquals(setOf(couplesOnly, anyone), dealt(request(showEveryone = true)), "contact block not read")
                // Matches you applies the same rule.
                assertEquals(setOf(couplesOnly, anyone), dealt(request(showEveryone = false)), "Matches you")
            }
        }

        "Who can like me on a like: a linked liker whose partner the target cannot see is read as their single kind" {
            runBlocking {
                val partner = id(110)
                couple(viewer, partner, gender = "man", partnerVisibility = "hidden")
                val couplesOnly = id(111)
                val menOnly = id(112)
                seed(couplesOnly, "woman")
                seed(menOnly, "woman")
                val deck = service().queryDeck(viewer, request(showEveryone = true))
                // Set after the deal (stale cards): the like is the authority.
                likesFrom(couplesOnly, "couple")
                likesFrom(menOnly, "single_man")

                fun req(to: UUID) =
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = deck.deckSessionId,
                        cardToken = deck.items.single { it.userId == to.toString() }.rankToken,
                        targetUserId = to.toString(),
                        action = SwipeAction.LIKE,
                    )
                assertEquals("INVALID_SWIPE_TARGET", assertFailsWith<SwipeException> { service().submitAction(viewer, req(couplesOnly)) }.code)
                assertTrue(service().submitAction(viewer, req(menOnly)).recorded)
            }
        }

        "the shared pool's per-viewer selection applies the exact Who can like me rule (selectFromSwipePool)" {
            runBlocking {
                val partner = id(120)
                couple(viewer, partner, gender = "man", partnerVisibility = "public")
                val couplesOnly = id(121)
                val menOnly = id(122)
                val anyone = id(123)
                listOf(couplesOnly, menOnly, anyone).forEach { seed(it, "woman") }

                fun poolRow(
                    user: UUID,
                    admitsSingle: Boolean,
                    admitsCouple: Boolean,
                ) = SwipePoolRow(user, 0, 1, 0, 1_000, false, false, false, true, admitsSingle, admitsCouple)
                val pool =
                    listOf(
                        poolRow(couplesOnly, admitsSingle = false, admitsCouple = true),
                        poolRow(menOnly, admitsSingle = true, admitsCouple = false),
                        poolRow(anyone, admitsSingle = true, admitsCouple = true),
                    )

                suspend fun selected(): Set<UUID> =
                    dataSource.connection.use { c ->
                        val mutual = c.loadSwipeMutualMatch(viewer, showEveryone = true)
                        assertTrue(mutual.likerLinked)
                        assertEquals(setOf("single_man"), mutual.likerKinds)
                        c
                            .selectFromSwipePool(
                                pool = pool,
                                viewerUserId = viewer,
                                excludedTargetUserIds = emptySet(),
                                hiddenFromViewerIds = emptySet(),
                                rotationSeed = "seed",
                                unboostedFetch = 10,
                                boostedFetch = 10,
                                pineappleLikes = false,
                                mutual = mutual,
                                likerPartnerHidesFrom = emptySet(),
                            ).ids
                    }
                assertEquals(setOf(couplesOnly, anyone), selected(), "public")
                dataSource.mmExec("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", viewer)
                assertEquals(setOf(menOnly, anyone), selected(), "hidden")
                dataSource.mmExec("UPDATE discovery_settings SET partner_visibility = 'public' WHERE user_id = ?", viewer)
                // Contact blocks are deliberately never read for this gate: a bound block changes nothing.
                hidesFrom(partner, menOnly)
                assertEquals(setOf(couplesOnly, anyone), selected(), "contact block not read")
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
