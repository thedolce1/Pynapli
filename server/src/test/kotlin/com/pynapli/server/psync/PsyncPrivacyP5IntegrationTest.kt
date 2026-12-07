package com.pynapli.server.psync

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.retention.DataRetentionService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.swipe.JdbcMatchCelebrationRepository
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.MatchCelebrationService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Psync P-5 (PSYNC_SPEC "Privacy and retention (P-5)"), through the real deck, resolution, recap, Activity,
 * match-moment, retention and account-deletion paths:
 *  - M8: one drop set for the couple: a card dropped for either partner (a block, a contact hide) is off both
 *    decks, answered or not, so the two deck sizes, acted counts and frozen counts never differ;
 *  - M11: card snapshots are cut to the target id 7 days after a session ends and cards and decisions are
 *    deleted after 90 (never while a Pineapple Like is still owed back); the recap keeps its frozen counts;
 *    account deletion takes the member out of every deck history and deletes their decisions;
 *  - L8: the recap re-filters its listed matches on every read, per viewer (that viewer's own relationships
 *    and the target's global state, never the other partner's); counts never shrink;
 *  - L9a on P-3b: R2's mirror and a cached pairSessionId follow partner_visibility;
 *  - V163 backfill: legacy dropped counts equalised to the larger, legacy reviewed capped at the deck size;
 *  - L9a: partner_visibility on the deck's partner mini (and its presence dot), the couple card in Activity
 *    and the together-match moment;
 *  - L9b: an unlink mid-session delivers nothing and refunds Pineapple Likes.
 */
class PsyncPrivacyP5IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val homeLat = 43.65
        val homeLon = -79.38
        var offset = 0.0

        fun person(name: String): UUID {
            offset += 0.0005
            return UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, name, 33, longitude = homeLon, latitude = homeLat + offset) }
        }

        fun linkedCouple(): Pair<UUID, UUID> {
            val initiator = person("Ivy")
            val partner = person("Pat")
            dataSource.p5InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        fun activity() = ActivityService(JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()))

        fun service(
            graph: ContactBlockTestGraph,
            candidates: List<UUID>,
            partnerMinis: Map<UUID, UUID> = emptyMap(),
            pineappleInventory: PsyncPineappleInventory? = null,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = JdbcPsyncSessionRepository(dataSource),
                deckGenerator = P5Ranker(candidates, partnerMinis),
                blockRepository = JdbcBlockRepository(dataSource),
                hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource),
                activityService = activity(),
                notificationPublisher = NotificationService(JdbcNotificationRepository(dataSource)),
                pineappleInventory = pineappleInventory,
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = graph.visibility,
            )

        suspend fun PsyncSessionService.dealt(
            initiator: UUID,
            partner: UUID,
        ): UUID {
            val sessionId = UUID.fromString(create(initiator, CreatePsyncSessionRequestDto(deckSize = 10)).id)
            accept(sessionId, partner)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.tokenFor(
            sessionId: UUID,
            user: UUID,
            target: UUID,
        ): String = getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken

        suspend fun PsyncSessionService.actOn(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ): PsyncActionResponseDto = submitAction(sessionId, user, SubmitPsyncActionRequestDto(tokenFor(sessionId, user, target), action))

        suspend fun PsyncSessionService.deckIds(
            sessionId: UUID,
            user: UUID,
        ): List<UUID> = getDeck(sessionId, user).cards.map { UUID.fromString(it.card.userId) }

        fun matchesBetween(
            one: UUID,
            two: UUID,
        ): Int = dataSource.p5Count("SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)", one, two, two, one)

        fun frozenDropped(sessionId: UUID): List<Int> = dataSource.p5Ints("SELECT final_dropped_unanswered FROM psync_session_participants WHERE session_id = ? ORDER BY user_id", sessionId)

        /** The parts of a recap that must not move once the session has ended (endedAt is moved by the tests). */
        fun PsyncRecapDto.frozenParts() = listOf(profilesReviewed, bothLikedCount, togetherMatchCount, togetherMatches.map { it.targetUserId })

        // A together match: the target is together-open and already liked the initiator, both partners like them.
        fun togetherOpenTarget(
            name: String,
            likedAlready: UUID,
        ): UUID =
            person(name).also { target ->
                dataSource.p5Exec("UPDATE discovery_settings SET together_enabled = true WHERE user_id = ?", target)
                dataSource.p5Exec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), target, likedAlready)
            }

        // ---- M8: one drop set for the couple -----------------------------------------------------------------

        "M8: a card one partner blocks after the other answered it is off both decks, with the same sizes and frozen counts" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val a = person("A")
                val b = person("B")
                val c = person("C")
                val svc = service(graph, listOf(a, b, c))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, a, "pass")

                dataSource.p5Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), partner, a)

                for (viewer in listOf(initiator, partner)) {
                    assertEquals(listOf(b, c), svc.deckIds(sessionId, viewer))
                    assertEquals(2, svc.getDeck(sessionId, viewer).deckSize, "the initiator's answer on A no longer counts")
                    assertEquals(2, svc.get(sessionId, viewer).deckSize)
                }
                val answer = svc.actOn(sessionId, initiator, b, "like")
                assertEquals(1, answer.actedCount, "1 of 2, never 2 of 2")
                assertEquals(2, answer.deckSize)

                svc.complete(sessionId, initiator)
                assertEquals(listOf(1, 1), frozenDropped(sessionId), "one frozen dropped count, on both rows")
                assertEquals(2, svc.get(sessionId, initiator).deckSize)
                assertEquals(2, svc.get(sessionId, partner).deckSize)
                assertEquals(1, svc.getRecap(sessionId, initiator).profilesReviewed, "the answer on the dropped card is not counted")
            }
        }

        "M8: a contact hide landing on one partner mid-session drops the card for both, and a shared like on it is never delivered" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (x, q) = linkedCouple()
                val a = person("A")
                val other = person("Other")
                graph.verifyAddress(x, X_ADDRESS)
                val svc = service(graph, listOf(a, other))
                val sessionId = svc.dealt(x, q)
                svc.actOn(sessionId, x, a, "like")
                val qTokenForA = svc.tokenFor(sessionId, q, a)
                svc.actOn(sessionId, q, a, "like")

                // A binds X's address: neither like was delivered, so the bind holds and A hides from X.
                graph.contactBlocks.add(a, X_ADDRESS)
                graph.resolver.resolveRecent()
                assertEquals(setOf(a), graph.visibility.hiddenFrom(x))

                for (viewer in listOf(x, q)) {
                    assertEquals(listOf(other), svc.deckIds(sessionId, viewer), "A is off the deck for X's partner too")
                    assertEquals(1, svc.getDeck(sessionId, viewer).deckSize)
                }
                assertEquals(
                    "PSYNC_INVALID_CARD",
                    assertFailsWith<PsyncException> { svc.submitAction(sessionId, q, SubmitPsyncActionRequestDto(qTokenForA, "pass")) }.code,
                )

                svc.actOn(sessionId, q, other, "pass")
                assertTrue(svc.actOn(sessionId, x, other, "pass").sessionCompleted)

                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId), "nothing about A delivered")
                assertEquals(setOf(a), graph.visibility.hiddenFrom(x), "still bound")
                assertEquals(listOf(1, 1), frozenDropped(sessionId))
                assertEquals(0, svc.getRecap(sessionId, x).bothLikedCount)
                assertEquals(0, svc.getRecap(sessionId, q).bothLikedCount)
                assertEquals(1, svc.getRecap(sessionId, q).profilesReviewed)
            }
        }

        // ---- L8: the recap re-filters on every read ----------------------------------------------------------

        "L8: a together match one partner later blocks leaves only THAT partner's recap list; the other's keeps it, counts unchanged" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")
                assertEquals("completed", svc.get(sessionId, initiator).status)
                for (viewer in listOf(initiator, partner)) {
                    assertEquals(listOf(target.toString()), svc.getRecap(sessionId, viewer).togetherMatches.map { it.targetUserId })
                }

                // The partner blocks the target: the partner's own match ends, the initiator's stands (Matches).
                dataSource.p5Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), partner, target)

                val blockersRecap = svc.getRecap(sessionId, partner)
                assertTrue(blockersRecap.togetherMatches.isEmpty(), "gone from the blocker's list")
                val othersRecap = svc.getRecap(sessionId, initiator)
                assertEquals(
                    listOf(target.toString()),
                    othersRecap.togetherMatches.map { it.targetUserId },
                    "the other partner's list never says what the blocker did",
                )
                for (recap in listOf(blockersRecap, othersRecap)) {
                    assertEquals(1, recap.togetherMatchCount, "the count never shrinks")
                    assertEquals(1, recap.bothLikedCount, "frozen")
                    assertEquals(1, recap.profilesReviewed, "frozen")
                }
            }
        }

        "L9a: resolution never pairs a couple for a target the pair is hidden from; the liked partner matches alone" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                dataSource.p5Exec(
                    """
                    INSERT INTO discovery_settings (user_id, partner_visibility) VALUES (?, 'hidden')
                    ON CONFLICT (user_id) DO UPDATE SET partner_visibility = EXCLUDED.partner_visibility
                    """.trimIndent(),
                    partner,
                )
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")
                assertEquals("completed", svc.get(sessionId, initiator).status)

                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ?", sessionId), "no together row")
                assertEquals(1, matchesBetween(initiator, target), "the partner the target liked matches through the delivered like")
                assertEquals(0, matchesBetween(partner, target), "nothing pairs the hidden partner with the couple")
            }
        }

        "L9a: a matches_only partner the target already likes is matched first, so resolution pairs the couple as R2 would" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                dataSource.p5Exec(
                    """
                    INSERT INTO discovery_settings (user_id, partner_visibility) VALUES (?, 'matches_only')
                    ON CONFLICT (user_id) DO UPDATE SET partner_visibility = EXCLUDED.partner_visibility
                    """.trimIndent(),
                    initiator,
                )
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ? AND kind = 'together'", sessionId))
                assertEquals(1, matchesBetween(initiator, target))
                assertEquals(1, matchesBetween(partner, target))
            }
        }

        "L8: a target who hides the viewer's profile stays on the viewer's recap list (a hide is one-way)" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                dataSource.p5Exec("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), target, initiator)
                assertEquals(listOf(target.toString()), svc.getRecap(sessionId, initiator).togetherMatches.map { it.targetUserId })
            }
        }

        "L8: a together match whose account is deleted leaves both recaps' lists" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                dataSource.p5Exec("UPDATE users SET deleted_at = now() WHERE id = ?", target)

                for (viewer in listOf(initiator, partner)) {
                    val recap = svc.getRecap(sessionId, viewer)
                    assertTrue(recap.togetherMatches.isEmpty(), "a global removal leaves every list")
                    assertEquals(1, recap.togetherMatchCount)
                }
            }
        }

        "L8: a together match who turns incognito leaves both recaps' lists" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                dataSource.p5Exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", target)

                for (viewer in listOf(initiator, partner)) {
                    assertTrue(svc.getRecap(sessionId, viewer).togetherMatches.isEmpty())
                    assertEquals(1, svc.getRecap(sessionId, viewer).togetherMatchCount)
                }
            }
        }

        // ---- L9a: partner_visibility on Psync surfaces -------------------------------------------------------

        "L9a: a partner mini shows only while the target's partner_visibility allows BOTH partners, presence dot included" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = person("Tess")
                val mini = person("Max")
                dataSource.p5InsertActiveLink(target, mini)
                val svc = service(graph, listOf(target), partnerMinis = mapOf(target to mini))
                val lookup = PsyncPresenceWatchLookup(dataSource, graph.visibility)
                val sessionId = svc.dealt(initiator, partner)
                for (viewer in listOf(initiator, partner)) {
                    val card =
                        svc
                            .getDeck(sessionId, viewer)
                            .cards
                            .single()
                            .card
                    assertEquals(mini.toString(), card.linkedPartner?.userId)
                    assertTrue(card.coupleVerified)
                }
                assertEquals(setOf(target, mini), lookup.liveDeckAmong(partner, setOf(target, mini)))

                // Matches only, and the target matched the initiator alone: the partner may not see the mini, so
                // neither partner does (the two cards never differ).
                dataSource.p5Exec("UPDATE discovery_settings SET partner_visibility = 'matches_only' WHERE user_id = ?", target)
                val (first, second) = if (initiator.toString() < target.toString()) initiator to target else target to initiator
                dataSource.p5Exec("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)", UUID.randomUUID(), first, second)

                for (viewer in listOf(initiator, partner)) {
                    val card =
                        svc
                            .getDeck(sessionId, viewer)
                            .cards
                            .single()
                            .card
                    assertNull(card.linkedPartner, "no mini for either partner")
                    assertFalse(card.coupleVerified)
                }
                assertEquals(setOf(target), lookup.liveDeckAmong(partner, setOf(target, mini)), "no dot for the hidden partner")
                assertEquals(setOf(target), lookup.liveDeckAmong(initiator, setOf(target, mini)))
            }
        }

        "L9a: a partner mini comes off once the target unlinks" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = person("Tess")
                val mini = person("Max")
                dataSource.p5InsertActiveLink(target, mini)
                val svc = service(graph, listOf(target), partnerMinis = mapOf(target to mini))
                val sessionId = svc.dealt(initiator, partner)

                JdbcProfileLinkRepository(dataSource).unlinkCurrent(target)

                for (viewer in listOf(initiator, partner)) {
                    assertNull(
                        svc
                            .getDeck(sessionId, viewer)
                            .cards
                            .single()
                            .card.linkedPartner,
                    )
                }
            }
        }

        "L9a: a partner hiding their partner turns the couple card and the together moment back into separate ones" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val liked = person("Lou")
                val matched = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(liked, matched))
                val sessionId = svc.dealt(initiator, partner)
                for (target in listOf(liked, matched)) {
                    svc.actOn(sessionId, initiator, target, "like")
                    svc.actOn(sessionId, partner, target, "like")
                }
                assertEquals("completed", svc.get(sessionId, initiator).status)
                val celebrations = MatchCelebrationService(JdbcMatchCelebrationRepository(dataSource))

                val coupleCard = activity().listActivity(liked, tabText = "flirts").items
                assertEquals(1, coupleCard.size, "one couple card while both show their partner")
                assertNotNull(coupleCard.single().pairUserId)
                assertNotNull(
                    celebrations
                        .listUncelebrated(matched)
                        .items
                        .single()
                        .pairUserId,
                )

                dataSource.p5Exec("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", partner)

                val likes = activity().listActivity(liked, tabText = "flirts").items
                assertEquals(setOf(initiator.toString(), partner.toString()), likes.mapTo(HashSet()) { it.actorUserId })
                assertTrue(likes.all { it.pairUserId == null }, "no row names the couple")
                val moments = celebrations.listUncelebrated(matched).items
                assertEquals(2, moments.size, "each match is its own moment")
                assertTrue(moments.all { it.pairUserId == null })
            }
        }

        // ---- L9b: an unlink mid-session ----------------------------------------------------------------------

        "L9b: an unlink mid-session delivers nothing, not even a like both made, and refunds the Pineapple Like" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val later = person("Later")
                val inventory = P5PineappleInventory(dataSource, initiator, quantity = 1)
                val svc = service(graph, listOf(target, later), pineappleInventory = inventory)
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "pineapple_like")
                svc.actOn(sessionId, partner, target, "like")
                assertEquals(0, inventory.remaining())

                JdbcProfileLinkRepository(dataSource).unlinkCurrent(initiator)
                svc.expireStale()

                assertEquals("completed", dataSource.p5Strings("SELECT status FROM psync_sessions WHERE id = ?", sessionId).single())
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId))
                assertEquals(0, matchesBetween(initiator, target))
                assertEquals(0, matchesBetween(partner, target))
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ?", sessionId))
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM activity_events WHERE recipient_user_id = ?", target), "the target hears nothing")
                assertEquals(1, inventory.remaining(), "refunded: nothing left the couple")
                assertEquals(0, svc.getRecap(sessionId, initiator).togetherMatchCount)
            }
        }

        // ---- M11: retention and account deletion -------------------------------------------------------------

        "M11: snapshots are minimised after 7 days and cards and decisions deleted after 90; the recap never changes" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val passed = person("Pia")
                val svc = service(graph, listOf(target, passed))
                val sessionId = svc.dealt(initiator, partner)
                for (viewer in listOf(initiator, partner)) {
                    svc.actOn(sessionId, viewer, target, "like")
                    svc.actOn(sessionId, viewer, passed, "pass")
                }
                assertEquals("completed", svc.get(sessionId, initiator).status)
                val before = listOf(initiator, partner).associateWith { svc.getRecap(sessionId, it).frozenParts() }
                assertEquals(listOf(2, 1, 1, listOf(target.toString())), before.getValue(initiator))

                // Six days: nothing yet.
                dataSource.p5Exec("UPDATE psync_sessions SET ended_at = now() - interval '6 days' WHERE id = ?", sessionId)
                assertEquals(0, DataRetentionService(dataSource).runOnce().psyncSnapshotSessions)

                dataSource.p5Exec("UPDATE psync_sessions SET ended_at = now() - interval '8 days' WHERE id = ?", sessionId)
                val first = DataRetentionService(dataSource).runOnce()
                assertEquals(1, first.psyncSnapshotSessions)
                assertEquals(0, first.psyncDecisionSessions)
                assertEquals(
                    2,
                    dataSource.p5Count(
                        "SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ? AND card_snapshot = jsonb_build_object('userId', target_user_id::text, 'displayName', '')",
                        sessionId,
                    ),
                    "every card cut down to the target id",
                )
                assertTrue(JdbcPsyncSessionRepository(dataSource).listDeckCards(sessionId).all { it.snapshot.displayName.isEmpty() }, "still readable")
                assertEquals(0, DataRetentionService(dataSource).runOnce().psyncSnapshotSessions, "idempotent")
                for (viewer in listOf(initiator, partner)) assertEquals(before.getValue(viewer), svc.getRecap(sessionId, viewer).frozenParts())

                dataSource.p5Exec("UPDATE psync_sessions SET ended_at = now() - interval '91 days' WHERE id = ?", sessionId)
                assertEquals(1, DataRetentionService(dataSource).runOnce().psyncDecisionSessions)
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_actions WHERE session_id = ?", sessionId))
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ?", sessionId))
                assertEquals(0, DataRetentionService(dataSource).runOnce().psyncDecisionSessions, "idempotent")

                // Kept: the matches, the together row, and the recap exactly as it read before.
                assertEquals(1, matchesBetween(initiator, target))
                assertEquals(1, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ?", sessionId))
                for (viewer in listOf(initiator, partner)) assertEquals(before.getValue(viewer), svc.getRecap(sessionId, viewer).frozenParts())
                assertEquals(2, svc.get(sessionId, initiator).deckSize)
            }
        }

        "M11: a session still owing a Pineapple Like back keeps its decisions until the refund sweep claims it" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = person("Tess")
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "pass")
                assertEquals("completed", svc.get(sessionId, initiator).status)
                // A lone Pineapple Like the refund sweep has not reached yet.
                val inventoryId = UUID.randomUUID()
                dataSource.p5Exec(
                    "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, 'pineapple_like', 0, 'dev')",
                    inventoryId,
                    initiator,
                )
                dataSource.p5Exec(
                    "UPDATE psync_session_actions SET consumed_inventory_id = ? WHERE session_id = ? AND actor_user_id = ?",
                    inventoryId,
                    sessionId,
                    initiator,
                )
                dataSource.p5Exec("UPDATE psync_sessions SET ended_at = now() - interval '91 days' WHERE id = ?", sessionId)

                assertEquals(0, DataRetentionService(dataSource).runOnce().psyncDecisionSessions)
                assertEquals(2, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_actions WHERE session_id = ?", sessionId))

                assertEquals(listOf(inventoryId), JdbcPsyncSessionRepository(dataSource).claimUndeliveredPineappleRefunds())
                assertEquals(1, DataRetentionService(dataSource).runOnce().psyncDecisionSessions)
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_actions WHERE session_id = ?", sessionId))
            }
        }

        "M11: account deletion takes the member out of every deck history and deletes their own decisions" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = person("Tess")
                val other = person("Owen")
                val mini = person("Max")
                dataSource.p5InsertActiveLink(other, mini)
                val svc = service(graph, listOf(target, other), partnerMinis = mapOf(other to mini))
                val sessionId = svc.dealt(initiator, partner)
                for (viewer in listOf(initiator, partner)) {
                    svc.actOn(sessionId, viewer, target, "like")
                    svc.actOn(sessionId, viewer, other, "pass")
                }
                assertEquals("completed", svc.get(sessionId, initiator).status)
                val initiatorRecap = svc.getRecap(sessionId, initiator).frozenParts()
                val accounts =
                    JdbcAccountLifecycleRepository(
                        dataSource,
                        ContactBlockTokens.localDevelopment(),
                        metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                    )

                assertNotNull(accounts.deleteAccount(target))
                assertEquals(
                    1,
                    dataSource.p5Count(
                        "SELECT COUNT(*) FROM psync_session_cards WHERE target_user_id = ? AND card_snapshot = jsonb_build_object('userId', target_user_id::text, 'displayName', '')",
                        target,
                    ),
                    "the deleted target's card keeps only the id",
                )

                assertNotNull(accounts.deleteAccount(mini))
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_cards WHERE (card_snapshot -> 'linkedPartner' ->> 'userId') = ?", mini.toString()))
                assertEquals(
                    1,
                    dataSource.p5Count(
                        "SELECT COUNT(*) FROM psync_session_cards WHERE target_user_id = ? AND card_snapshot ->> 'displayName' <> '' AND (card_snapshot ->> 'coupleVerified')::boolean = false",
                        other,
                    ),
                    "the other card keeps its owner, loses the deleted mini and the couple badge",
                )

                assertNotNull(accounts.deleteAccount(partner))
                assertEquals(0, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_actions WHERE actor_user_id = ?", partner), "their decisions are gone")
                assertEquals(2, dataSource.p5Count("SELECT COUNT(*) FROM psync_session_actions WHERE actor_user_id = ?", initiator), "the partner's own stay")
                assertEquals(initiatorRecap, svc.getRecap(sessionId, initiator).frozenParts(), "the remaining partner's recap reads its frozen counts")
            }
        }

        // ---- V163 backfill -----------------------------------------------------------------------------------

        "V163: a legacy completed session reads safely with NULL counts, then the backfill equalises dropped (the larger) and caps reviewed at the deck" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val liked = person("Lou")
                val passed = person("Pia")
                val svc = service(graph, listOf(liked, passed))
                val sessionId = svc.dealt(initiator, partner)
                for (viewer in listOf(initiator, partner)) {
                    svc.actOn(sessionId, viewer, liked, "like")
                    svc.actOn(sessionId, viewer, passed, "pass")
                }
                assertEquals("completed", svc.get(sessionId, initiator).status)
                val deckSize = dataSource.p5Ints("SELECT deck_size FROM psync_sessions WHERE id = ?", sessionId).single()
                assertEquals(2, deckSize, "the dealt count")

                // Legacy shape: per-viewer dropped counts that differ, no frozen recap counts (completed before
                // V163, or by an older replica during a deploy).
                dataSource.p5Exec(
                    """
                    UPDATE psync_session_participants
                    SET final_reviewed = NULL, final_both_liked = NULL,
                        final_dropped_unanswered = CASE WHEN user_id = ? THEN 0 ELSE 1 END
                    WHERE session_id = ?
                    """.trimIndent(),
                    initiator,
                    sessionId,
                )
                // NULL counts read safely: the recap counts the stored decisions.
                val legacy = svc.getRecap(sessionId, initiator)
                assertEquals(2, legacy.profilesReviewed)
                assertEquals(1, legacy.bothLikedCount)

                val statements = v163BackfillStatements()
                assertEquals(2, statements.size, "the MAX equalisation and the recap freeze")
                dataSource.connection.use { connection ->
                    statements.forEach { sql -> connection.createStatement().use { it.executeUpdate(sql) } }
                }

                assertEquals(listOf(1, 1), frozenDropped(sessionId), "equal on both rows: the larger")
                assertEquals(
                    listOf(1, 1),
                    dataSource.p5Ints("SELECT final_reviewed FROM psync_session_participants WHERE session_id = ? ORDER BY user_id", sessionId),
                    "two answers each, capped at the equalised deck size (2 dealt - 1 dropped)",
                )
                assertEquals(
                    listOf(1, 1),
                    dataSource.p5Ints("SELECT final_both_liked FROM psync_session_participants WHERE session_id = ? ORDER BY user_id", sessionId),
                )
                for (viewer in listOf(initiator, partner)) {
                    assertEquals(1, svc.get(sessionId, viewer).deckSize, "the same deck size for both")
                    assertEquals(1, svc.getRecap(sessionId, viewer).profilesReviewed)
                }
            }
        }
    })

/**
 * V163's two backfill UPDATEs on psync_session_participants, read from the migration itself (comment lines
 * dropped, then split on ';'), so the test runs exactly what Flyway ran.
 */
private fun v163BackfillStatements(): List<String> {
    val text =
        checkNotNull(P5Ranker::class.java.classLoader.getResource("db/migration/V163__psync_p5_privacy_retention.sql")) { "V163 not on the classpath" }
            .readText()
    return text
        .lineSequence()
        .filterNot { it.trimStart().startsWith("--") }
        .joinToString("\n")
        .split(';')
        .map { it.trim() }
        .filter { it.startsWith("UPDATE psync_session_participants") }
}

private const val X_ADDRESS = "x.p5@example.com"

/** Deals [candidates] in order, each with its [partnerMinis] mini (and couple badge) when it has one. */
private class P5Ranker(
    private val candidates: List<UUID>,
    private val partnerMinis: Map<UUID, UUID>,
) : PsyncDeckGenerator {
    override suspend fun rankCandidates(
        viewerUserId: UUID,
        filters: SwipeDeckRequestDto,
        limit: Int,
    ): List<SwipeCardDto> =
        candidates.take(limit).map { id ->
            val mini = partnerMinis[id]
            SwipeCardDto(
                userId = id.toString(),
                displayName = "Candidate ${id.toString().take(4)}",
                rankToken = "rank:$id",
                linkedPartner = mini?.let { LinkedPartnerMiniDto(userId = it.toString(), displayName = "Mini") },
                coupleVerified = mini != null,
            )
        }
}

/** Pineapple inventory backed by a real `premium_inventory` row, so the balance after a refund can be read. */
private class P5PineappleInventory(
    private val dataSource: DataSource,
    ownerUserId: UUID,
    quantity: Int,
) : PsyncPineappleInventory {
    val inventoryId: UUID = UUID.randomUUID()

    init {
        dataSource.p5Exec(
            "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, 'pineapple_like', ?, 'dev')",
            inventoryId,
            ownerUserId,
            quantity,
        )
    }

    override suspend fun consume(userId: UUID): UUID? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE premium_inventory SET quantity = quantity - 1 WHERE id = ? AND user_id = ? AND quantity > 0").use { statement ->
                statement.setObject(1, inventoryId)
                statement.setObject(2, userId)
                if (statement.executeUpdate() > 0) inventoryId else null
            }
        }

    override suspend fun refund(inventoryId: UUID) {
        dataSource.p5Exec("UPDATE premium_inventory SET quantity = quantity + 1 WHERE id = ?", inventoryId)
    }

    fun remaining(): Int = dataSource.p5Count("SELECT quantity FROM premium_inventory WHERE id = ?", inventoryId)
}

private fun DataSource.p5Exec(
    sql: String,
    vararg params: Any,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private fun DataSource.p5Count(
    sql: String,
    vararg params: Any,
): Int =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

private fun DataSource.p5Ints(
    sql: String,
    vararg params: Any,
): List<Int> =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
        }
    }

private fun DataSource.p5Strings(
    sql: String,
    vararg params: Any,
): List<String> =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

/** An active link as production leaves it: one row each way, accepted at the same instant. */
private fun DataSource.p5InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p5Exec(
    """
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES (?, ?, ?, 'active', now()), (?, ?, ?, 'active', now())
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    linkedUserId,
    UUID.randomUUID(),
    linkedUserId,
    userId,
)
