package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertMatch
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.messaging.PsyncGroupOpening
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.swipe.JdbcMatchCelebrationRepository
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.JdbcUnmatchLookup
import com.pynapli.server.swipe.MatchCelebrationService
import com.pynapli.server.swipe.MatchSideEffect
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.MatchSideEffectKind
import com.pynapli.server.swipe.SwipeException
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.swipe.dealtRequest
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.UnmatchRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P-8 (founder decision F2; PSYNC_SPEC "Chat Rules", MESSAGING_SPEC "Psync couple group"): a Psync together
 * match opens ONE group conversation holding partner A, partner B and the target T, instead of two 1:1s.
 * Against the real database, through the real resolution, like-back, R2 mirror, delivery, listing, rail,
 * unmatch, block and contact-hide paths:
 *  - made by each of the three paths; idempotent with both MATCH effects in either order or only one; the
 *    same trio matching together again reuses it;
 *  - falls back to the ordinary 1:1s when a block, unmatch or contact hide holds at delivery; an ordinary
 *    (not together) Psync match still opens a 1:1; an existing 1:1 is left alone;
 *  - listed empty for all three, one rail item per person, cleared for all by the first message, durably;
 *  - T blocks A; A unmatches T; T unmatches with the group id (both matches end atomically);
 *  - the match moment and the recap name the group only to its members; all three can message.
 */
class PsyncGroupChatP8IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource
        val tokens = ContactBlockTokens.localDevelopment()

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun messaging() =
            MessagingService(
                JdbcMessagingRepository(dataSource, contactBlockTokens = tokens),
                blockRepository = JdbcBlockRepository(dataSource),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, tokens),
                unmatchLookup = JdbcUnmatchLookup(dataSource),
            )

        fun activity() = ActivityService(JdbcActivityRepository(dataSource, contactBlockTokens = tokens))

        fun delivery(messaging: MessagingService) =
            MatchSideEffectDelivery(
                activity(),
                null,
                messaging.matchConversationOpener,
                JdbcMatchSideEffectLiveness(dataSource),
                psyncGroupOpener = messaging.psyncGroupConversationOpener,
            )

        // No plans wired: nothing metered and every liker revealed (the reveal rules have their own tests).
        fun swipe(messaging: MessagingService) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
                activityService = activity(),
                matchConversationOpener = messaging.matchConversationOpener,
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, tokens),
                psyncGroupConversationOpener = messaging.psyncGroupConversationOpener,
                psyncGroupConversationLookup = messaging.psyncGroupConversationLookup,
            )

        fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id -> dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 + index * 0.001, 43.65) }
            }

        /** Couple A & B (linked) liked T together in one session; T is matched with both, as a together match. */
        fun togetherMatch(
            a: UUID,
            b: UUID,
            t: UUID,
            linkCouple: Boolean = true,
        ): UUID {
            val sessionId = dataSource.p8SeedSession(a, b, t, linkCouple = linkCouple)
            dataSource.insertMatch(a, t)
            dataSource.insertMatch(b, t)
            dataSource.p8Exec(
                "INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id) VALUES (?, ?, ?, 'together', NULL, NULL)",
                UUID.randomUUID(),
                sessionId,
                t,
            )
            return sessionId
        }

        fun matchEffect(
            actor: UUID,
            target: UUID,
        ) = MatchSideEffect(
            id = UUID.randomUUID(),
            kind = MatchSideEffectKind.MATCH,
            actorUserId = actor,
            targetUserId = target,
            matchId = dataSource.p8MatchId(actor, target),
        )

        suspend fun MessagingService.listed(
            viewer: UUID,
            conversationId: String,
        ): Boolean = listConversations(viewer).items.any { it.conversationId == conversationId }

        suspend fun MessagingService.newMatchItems(viewer: UUID): List<String> = listConversations(viewer).items.filter { it.newMatch == true }.map { it.conversationId }

        // ---- Creation: the three paths -------------------------------------------------------------

        "resolution: a together match opens one group of the couple and the target, with no 1:1s, and the recap names it" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                val sessionId = dataSource.p8SeedSession(a, b, t)
                dataSource.p8SetTogetherEnabled(t)
                dataSource.p8Exec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), t, a)
                val messaging = messaging()

                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, b, Instant.now())
                assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(outcome)
                delivery(messaging).deliverNow(outcome.sideEffects.orEmpty()) {}

                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(b, t))
                val group = assertNotNull(messaging.findPsyncGroupConversationId(a, t)).toString()

                val recaps =
                    PsyncSessionService(
                        repository = JdbcPsyncSessionRepository(dataSource),
                        psyncGroupConversationLookup = messaging.psyncGroupConversationLookup,
                    )
                assertEquals(
                    group,
                    recaps
                        .getRecap(sessionId, a)
                        .togetherMatches
                        .single()
                        .conversationId,
                )
                assertEquals(
                    group,
                    recaps
                        .getRecap(sessionId, b)
                        .togetherMatches
                        .single()
                        .conversationId,
                )

                // A leaves (unmatching T from the group): A's recap never names the group again; B's still does.
                swipe(messaging).unmatch(a, UnmatchRequestDto(t.toString(), conversationId = group))
                assertTrue(recaps.getRecap(sessionId, a).togetherMatches.none { it.conversationId == group })
                assertEquals(
                    group,
                    recaps
                        .getRecap(sessionId, b)
                        .togetherMatches
                        .single()
                        .conversationId,
                )
            }
        }

        "like-back: answering the couple's card opens one group and both halves of the response name it" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                val sessionId = dataSource.p8SeedSession(a, b, t)
                val messaging = messaging()
                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, b, Instant.now())
                assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(outcome)
                delivery(messaging).deliverNow(outcome.sideEffects.orEmpty()) {}
                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t), "no match yet, so no group")

                val response = swipe(messaging).likeBack(t, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))

                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t) + dataSource.p8SwipeOneToOnes(b, t))
                val group = assertNotNull(messaging.findPsyncGroupConversationId(t, a)).toString()
                assertEquals(group, response.match?.conversationId)
                assertEquals(group, response.pairMatch?.conversationId)
            }
        }

        "R2: a together-open member liking one partner in Swipe opens one group and the response names it" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                val sessionId = dataSource.p8SeedSession(a, b, t)
                val messaging = messaging()
                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, b, Instant.now())
                assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(outcome)
                delivery(messaging).deliverNow(outcome.sideEffects.orEmpty()) {}
                dataSource.p8SetTogetherEnabled(t)
                val service = swipe(messaging)

                val response = service.submitAction(t, service.dealtRequest(t, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(b.toString(), response.pairMatch?.matchedUserId)
                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t) + dataSource.p8SwipeOneToOnes(b, t))
                val group = assertNotNull(messaging.findPsyncGroupConversationId(t, b)).toString()
                assertEquals(group, response.match?.conversationId)
                assertEquals(group, response.pairMatch?.conversationId)
            }
        }

        // ---- Idempotency ---------------------------------------------------------------------------

        "both MATCH effects in either order, and repeats, make the group once" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()

                val first = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, b))
                assertTrue(first.created)
                val second = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(a, t))
                val repeat = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(b, t))

                assertEquals(first.conversationId, second.conversationId)
                assertEquals(first.conversationId, repeat.conversationId)
                assertTrue(!second.created && !repeat.created)
                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(3, dataSource.p8ActiveParticipants(first.conversationId))
            }
        }

        "only one MATCH effect still makes the whole group of three" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()

                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t) + dataSource.p8SwipeOneToOnes(b, t))
                // The Activity match row (ActivityEventDto.conversationId) names the group to both people.
                val group = assertNotNull(messaging.findPsyncGroupConversationId(t, b)).toString()
                assertEquals(listOf<String?>(group), activity().listActivity(t, tabText = "matches").items.map { it.conversationId })
                assertEquals(listOf<String?>(group), activity().listActivity(b, tabText = "matches").items.map { it.conversationId })
            }
        }

        "the same trio matching together again in a later session reuses its group" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val first = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(a, t))
                // A second session's together row over the same three people (the couple already linked).
                val later = dataSource.p8SeedSession(a, b, t, linkCouple = false)
                dataSource.p8Exec(
                    "INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id) VALUES (?, ?, ?, 'together', NULL, NULL)",
                    UUID.randomUUID(),
                    later,
                    t,
                )

                val again = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, b))

                assertEquals(first.conversationId, again.conversationId)
                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
            }
        }

        // ---- Fallbacks -----------------------------------------------------------------------------

        "a block between the target and a partner at delivery: no group, the other pair gets its 1:1" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                dataSource.p8Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), t, a)
                val messaging = messaging()

                assertIs<PsyncGroupOpening.Refused>(messaging.openPsyncGroupConversation(b, t))
                delivery(messaging).deliver(matchEffect(a, t))
                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(b, t))
                // Whatever the ordinary 1:1 opener does for the blocked pair (as before P-8), T and A never
                // see a conversation with each other.
                assertTrue(
                    messaging
                        .listConversations(t)
                        .items
                        .none { item -> item.participants.any { it.userId == a.toString() } },
                )
            }
        }

        "a pair unmatched before delivery: no group, the still-matched pair gets its 1:1" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                swipe(messaging).unmatch(t, UnmatchRequestDto(a.toString()))

                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t))
            }
        }

        "a contact hide between the target and a partner at delivery: no group, 1:1s instead" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                // T hides from A ("Hide from people you know").
                dataSource.p8Exec(
                    "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID(),
                    t,
                    "email-token-${UUID.randomUUID()}",
                    tokens.targetToken(a),
                )
                val messaging = messaging()

                val refused = assertIs<PsyncGroupOpening.Refused>(messaging.openPsyncGroupConversation(b, t))
                assertEquals(setOf(a to t, b to t), refused.livePairs.toSet())
                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(b, t))
            }
        }

        "an ordinary (not together) Psync match still opens a 1:1" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                dataSource.p8SeedSession(a, b, t)
                dataSource.insertMatch(a, t)
                val messaging = messaging()

                assertEquals(PsyncGroupOpening.NotTogether, messaging.openPsyncGroupConversation(a, t))
                delivery(messaging).deliver(matchEffect(a, t))

                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(a, t))
            }
        }

        "an existing Grid 1:1 between a partner and the target is never touched or moved by the group" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val grid =
                    messaging
                        .createDirectConversation(a, CreateDirectConversationRequestDto(targetUserId = t.toString(), origin = "grid"))
                        .conversation.conversationId
                messaging.sendMessage(a, grid, SendMessageRequestDto(body = "Hey from the Grid"))
                val gridUpdatedAt = dataSource.p8Text("SELECT updated_at::text FROM conversations WHERE id = ?", UUID.fromString(grid))

                delivery(messaging).deliver(matchEffect(a, t))
                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t), "no swipe 1:1 minted")
                assertEquals("grid", dataSource.p8Text("SELECT origin FROM conversations WHERE id = ?", UUID.fromString(grid)))
                assertEquals(gridUpdatedAt, dataSource.p8Text("SELECT updated_at::text FROM conversations WHERE id = ?", UUID.fromString(grid)), "not brought forward")
                assertTrue(messaging.listed(a, grid))
                messaging.sendMessage(t, grid, SendMessageRequestDto(body = "Still here"))
            }
        }

        // ---- Listing and the new-matches rail --------------------------------------------------------

        "the empty group is listed for all three with one rail item each, and the first message clears all three for good" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(a, t)).conversationId.toString()

                for (person in listOf(a, b, t)) {
                    assertTrue(messaging.listed(person, group), "listed for $person while empty")
                    assertEquals(listOf(group), messaging.newMatchItems(person), "one rail item for $person")
                }
                // Opening it empty keeps it on the rail.
                messaging.markConversationRead(t, group)
                assertEquals(listOf(group), messaging.newMatchItems(t))

                messaging.sendMessage(b, group, SendMessageRequestDto(body = "Hi both"))

                for (person in listOf(a, b, t)) {
                    assertTrue(messaging.newMatchItems(person).isEmpty(), "rail cleared for $person")
                }
                // Durable: the message deleted, the rail stays cleared.
                dataSource.p8Exec("DELETE FROM messages WHERE conversation_id = ?", UUID.fromString(group))
                for (person in listOf(a, b, t)) {
                    assertTrue(messaging.newMatchItems(person).isEmpty(), "still cleared for $person")
                }
            }
        }

        "all three can message in the group" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                messaging.sendMessage(a, group, SendMessageRequestDto(body = "one"))
                messaging.sendMessage(b, group, SendMessageRequestDto(body = "two"))
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "three"))

                assertEquals(3, messaging.getConversationDetail(a, group).messages.size)
                assertEquals("group", messaging.getConversationDetail(t, group).conversation.kind)
            }
        }

        // ---- Safety exits ----------------------------------------------------------------------------

        "T blocks A: the group closes for T and A; B still sees it (accepted residual)" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                dataSource.p8Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), t, a)

                assertTrue(!messaging.listed(t, group))
                assertTrue(!messaging.listed(a, group))
                assertFailsWith<MessagingException> { messaging.sendMessage(t, group, SendMessageRequestDto(body = "x")) }
                assertFailsWith<MessagingException> { messaging.sendMessage(a, group, SendMessageRequestDto(body = "x")) }
                // B blocked nobody: the group stays listed for B (T can't read it while the block holds).
                assertTrue(messaging.listed(b, group))
            }
        }

        "A unmatches T from the group: A leaves, B and T keep talking" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                swipe(messaging).unmatch(a, UnmatchRequestDto(t.toString(), conversationId = group))

                assertEquals(0, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", a, t, a, t))
                assertEquals(1, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", b, t, b, t))
                assertTrue(!messaging.listed(a, group))
                assertTrue(messaging.listed(b, group))
                assertTrue(messaging.listed(t, group))
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "Just us"))
                messaging.sendMessage(b, group, SendMessageRequestDto(body = "Yes"))
                assertNull(messaging.findPsyncGroupConversationId(a, t), "A is no longer a member")
                assertEquals(group, messaging.findPsyncGroupConversationId(b, t)?.toString())
            }
        }

        "an older client's per-pair unmatch of A by T: A leaves, B and T keep the group" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                swipe(messaging).unmatch(t, UnmatchRequestDto(a.toString()))

                assertTrue(!messaging.listed(a, group))
                assertTrue(messaging.listed(b, group))
                assertTrue(messaging.listed(t, group))
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "Still on"))
            }
        }

        "T unmatches from the group with its id: both matches end at once and the group is gone for all three" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                messaging.sendMessage(a, group, SendMessageRequestDto(body = "Hi"))

                val response = swipe(messaging).unmatch(t, UnmatchRequestDto(a.toString(), conversationId = group))

                assertTrue(response.unmatched)
                assertEquals(0, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE ? IN (user_a, user_b)", t))
                assertEquals(2, dataSource.p8Count("SELECT COUNT(*) FROM swipe_unmatches WHERE unmatched_by_user_id = ?", t))
                for (person in listOf(a, b, t)) {
                    assertTrue(!messaging.listed(person, group), "gone for $person")
                    assertFailsWith<MessagingException> { messaging.sendMessage(person, group, SendMessageRequestDto(body = "?")) }
                }
                // A repeat is idempotent.
                assertTrue(swipe(messaging).unmatch(t, UnmatchRequestDto(b.toString(), conversationId = group)).unmatched)
            }
        }

        "T's Unmatch counts only partners still in the group: A left, so only B's match ends and A's match and 1:1 stay" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                // With both partners in it, T's Unmatch ends both (the client shows the couple copy, no report).
                assertTrue(messaging.getConversationDetail(t, group).conversation.unmatchEndsPsyncMatch)
                assertTrue(!messaging.getConversationDetail(a, group).conversation.unmatchEndsPsyncMatch, "a partner's Unmatch ends one match")
                val oneToOne =
                    messaging
                        .createDirectConversation(a, CreateDirectConversationRequestDto(targetUserId = t.toString(), origin = "grid"))
                        .conversation.conversationId
                messaging.sendMessage(a, oneToOne, SendMessageRequestDto(body = "Hi from the Grid"))

                // A leaves the group (not an unmatch): A's match with T stands.
                messaging.leaveConversation(a, group)
                val detail = messaging.getConversationDetail(t, group).conversation
                assertEquals(b.toString(), detail.matchedUserId, "only a partner still in the group is named")
                assertTrue(!detail.unmatchEndsPsyncMatch, "one partner left in it: the named copy, which ends one match")

                // Even a stale client naming A ends only the match with B, the partner still in the group.
                assertTrue(swipe(messaging).unmatch(t, UnmatchRequestDto(a.toString(), conversationId = group)).unmatched)

                assertEquals(1, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", a, t, a, t))
                assertEquals(0, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", b, t, b, t))
                assertEquals(0, dataSource.p8Count("SELECT COUNT(*) FROM swipe_unmatches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", a, t, a, t))
                assertTrue(messaging.listed(a, oneToOne), "A's 1:1 with T stays")
                assertTrue(messaging.listed(t, oneToOne))
                messaging.sendMessage(t, oneToOne, SendMessageRequestDto(body = "Still here"))
                assertTrue(!messaging.listed(t, group), "no partner left in the group: gone")
            }
        }

        "someone outside the group passing its id to Unmatch only ends their own pair" {
            runBlocking {
                val (a, b, t, c) = seed("Ava", "Ben", "Tess", "Cleo")
                togetherMatch(a, b, t)
                dataSource.insertMatch(c, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                assertTrue(swipe(messaging).unmatch(c, UnmatchRequestDto(t.toString(), conversationId = group)).unmatched)

                assertEquals(0, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", c, t, c, t))
                assertEquals(2, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE ? IN (user_a, user_b)", t), "A-T and B-T stand")
                assertEquals(3, dataSource.p8ActiveParticipants(UUID.fromString(group)))
                for (person in listOf(a, b, t)) assertTrue(messaging.listed(person, group), "still listed for $person")
                // Nor naming a partner: C has no match with A, so it is C's own (absent) pair, refused as such.
                val refusal = assertFailsWith<SwipeException> { swipe(messaging).unmatch(c, UnmatchRequestDto(a.toString(), conversationId = group)) }
                assertEquals("MATCH_NOT_FOUND", refusal.code)
                assertEquals(2, dataSource.p8Count("SELECT COUNT(*) FROM matches WHERE ? IN (user_a, user_b)", t))
            }
        }

        // ---- Stale trios, unlinked couples, a group still owed ----------------------------------------

        "after A relinks from X to B and matches T together again, A's lookups name the new group, else the old one A is still in" {
            runBlocking {
                val (a, x, t, b) = seed("Ava", "Xan", "Tess", "Ben")
                togetherMatch(a, x, t)
                val messaging = messaging()
                val old = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(x, t)).conversationId
                dataSource.p8Unlink(a, x)
                // The new couple's together match with the same target (A and T are already matched).
                val later = dataSource.p8SeedSession(a, b, t)
                dataSource.insertMatch(b, t)
                dataSource.p8Exec(
                    "INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id) VALUES (?, ?, ?, 'together', NULL, NULL)",
                    UUID.randomUUID(),
                    later,
                    t,
                )

                val fresh = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(b, t))
                assertTrue(fresh.created)
                assertTrue(fresh.conversationId != old)
                assertEquals(fresh.conversationId, messaging.findPsyncGroupConversationId(a, t), "A: the newest live group A is in")
                assertEquals(fresh.conversationId, messaging.findPsyncGroupConversationId(t, a), "T: the same")
                assertEquals(old, messaging.findPsyncGroupConversationId(x, t), "X only ever had the old one")

                // A leaves the new group: A's lookup falls back to the old group A is still in, not a dead trio.
                messaging.leaveConversation(a, fresh.conversationId.toString())
                assertEquals(old, messaging.findPsyncGroupConversationId(a, t))
            }
        }

        "a couple who unlinked before delivery gets the 1:1s, no group; a group made before an unlink stays" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                dataSource.p8Unlink(a, b)
                val messaging = messaging()

                delivery(messaging).deliver(matchEffect(a, t))
                delivery(messaging).deliver(matchEffect(b, t))

                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(a, t))
                assertEquals(1, dataSource.p8SwipeOneToOnes(b, t))

                val (c, d, u) = seed("Cleo", "Dan", "Uma")
                togetherMatch(c, d, u)
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(c, u)).conversationId.toString()
                dataSource.p8Unlink(c, d)
                for (person in listOf(c, d, u)) assertTrue(messaging.listed(person, group), "still listed for $person after the unlink")
            }
        }

        "a lookup makes a group still owed (its MATCH effect undelivered), but never one whose delivery already ran" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val celebrations =
                    MatchCelebrationService(
                        JdbcMatchCelebrationRepository(dataSource),
                        psyncGroupConversationLookup = messaging.psyncGroupConversationLookup,
                    )

                // Delivered already (whatever it decided): the lookup makes nothing.
                val delivered = dataSource.p8OutboxMatch(a, t, delivered = true)
                assertNull(messaging.resolvePsyncGroupConversationId(a, t))
                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))

                // The fast path failed: the effect is still owed. The match moment's lookup opens the group first.
                dataSource.p8Exec("UPDATE match_side_effect_outbox SET delivered_at = NULL WHERE id = ?", delivered)
                val moment = celebrations.listUncelebrated(b).items.single()
                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                val group = assertNotNull(messaging.findPsyncGroupConversationId(b, t)).toString()
                assertEquals(group, moment.conversationId)
                // The drainer then finds it (no 1:1 minted beside it).
                delivery(messaging).deliver(matchEffect(a, t))
                assertEquals(1, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(a, t) + dataSource.p8SwipeOneToOnes(b, t))
            }
        }

        "a still-owed group the gates refuse: the lookup answers null and makes nothing" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                dataSource.p8Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), t, a)
                dataSource.p8OutboxMatch(b, t, delivered = false)
                val messaging = messaging()

                assertNull(messaging.resolvePsyncGroupConversationId(b, t))
                assertEquals(0, dataSource.p8PsyncGroupsOf(a, b, t))
                assertEquals(0, dataSource.p8SwipeOneToOnes(b, t), "the lookup never opens 1:1s; the delivery does")
            }
        }

        "a message from someone hiding from the viewer never clears the viewer's rail item" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                // B hides from T after the group was made.
                dataSource.p8Exec(
                    "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID(),
                    b,
                    "email-token-${UUID.randomUUID()}",
                    tokens.targetToken(t),
                )

                messaging.sendMessage(b, group, SendMessageRequestDto(body = "Hi"))

                assertEquals(listOf(group), messaging.newMatchItems(t), "T can't see B's message: still a new match")
                assertTrue(messaging.newMatchItems(a).isEmpty(), "A sees it")
                assertTrue(messaging.newMatchItems(b).isEmpty(), "the sender's own item clears")
                // Opening it doesn't clear T's item either (nothing T can see was posted).
                messaging.markConversationRead(t, group)
                assertEquals(listOf(group), messaging.newMatchItems(t))

                // A message T can see clears T's item.
                messaging.sendMessage(a, group, SendMessageRequestDto(body = "Hey"))
                assertTrue(messaging.newMatchItems(t).isEmpty())
            }
        }

        // ---- Partner offers --------------------------------------------------------------------------

        "partner offers in the group: neither partner is offered the other; T is offered their own partner" {
            runBlocking {
                val (a, b, t, r) = seed("Ava", "Ben", "Tess", "Rae")
                togetherMatch(a, b, t)
                dataSource.p8Link(t, r)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                assertNull(messaging.markConversationRead(a, group).partnerOffers?.bringPartner)
                assertNull(messaging.markConversationRead(b, group).partnerOffers?.bringPartner)
                assertEquals(
                    r.toString(),
                    messaging
                        .markConversationRead(t, group)
                        .partnerOffers
                        ?.bringPartner
                        ?.partnerUserId,
                )
            }
        }

        // ---- RT-1: a fourth person needs everyone's yes; a joiner reads from when they joined -----------

        "RT-1: T's partner joins the group only after both partners approve, and reads it only from joining" {
            runBlocking {
                val (a, b, t, r) = seed("Ava", "Ben", "Tess", "Rae")
                togetherMatch(a, b, t)
                dataSource.p8Link(t, r)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                messaging.sendMessage(a, group, SendMessageRequestDto(body = "Before Rae"))
                dataSource.p8Exec("UPDATE messages SET created_at = created_at - interval '1 minute' WHERE conversation_id = ?", UUID.fromString(group))

                messaging.inviteLinkedPartnerToConversation(t, group)
                messaging.acceptPartnerInvite(r, group)
                messaging.acceptPartnerInvite(a, group)

                suspend fun statusOfRae(): String =
                    messaging
                        .getConversationDetail(t, group)
                        .conversation.participants
                        .single { it.userId == r.toString() }
                        .status
                assertEquals(ConversationParticipantStatus.INVITED, statusOfRae(), "one partner's yes is not enough")
                assertTrue(messaging.getConversationDetail(r, group).messages.isEmpty(), "an invited person reads nothing")

                messaging.acceptPartnerInvite(b, group)
                assertEquals(ConversationParticipantStatus.ACTIVE, statusOfRae())
                assertTrue(messaging.getConversationDetail(r, group).messages.isEmpty(), "nothing from before Rae joined")
                messaging.sendMessage(b, group, SendMessageRequestDto(body = "Hi Rae"))
                assertEquals(listOf("Hi Rae"), messaging.getConversationDetail(r, group).messages.map { it.body })
                assertEquals(listOf("Before Rae", "Hi Rae"), messaging.getConversationDetail(t, group).messages.map { it.body })
            }
        }

        "RT-1: either partner declining keeps the fourth person out" {
            runBlocking {
                val (a, b, t, r) = seed("Ava", "Ben", "Tess", "Rae")
                togetherMatch(a, b, t)
                dataSource.p8Link(t, r)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()

                messaging.inviteLinkedPartnerToConversation(t, group)
                messaging.acceptPartnerInvite(r, group)
                messaging.acceptPartnerInvite(a, group)
                messaging.declinePartnerInvite(b, group)

                assertTrue(
                    messaging
                        .getConversationDetail(t, group)
                        .conversation.participants
                        .none { it.userId == r.toString() },
                )
            }
        }

        "RT-1 (D2): a partner who left and is re-invited reads the group only from the rejoin" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                val groupId = UUID.fromString(group)
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "Hi both"))
                dataSource.p8Exec("UPDATE messages SET created_at = created_at - interval '1 minute' WHERE conversation_id = ?", groupId)
                messaging.leaveConversation(a, group)
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "While Ava was away"))
                dataSource.p8Exec("UPDATE messages SET created_at = created_at - interval '1 minute' WHERE conversation_id = ?", groupId)

                messaging.inviteLinkedPartnerToConversation(b, group)
                messaging.acceptPartnerInvite(a, group)
                messaging.acceptPartnerInvite(t, group)

                assertTrue(messaging.getConversationDetail(a, group).messages.isEmpty(), "the gap never comes back")
                messaging.sendMessage(t, group, SendMessageRequestDto(body = "Welcome back"))
                assertEquals(listOf("Welcome back"), messaging.getConversationDetail(a, group).messages.map { it.body })
                assertEquals(3, messaging.getConversationDetail(b, group).messages.size, "an original member reads it all")
            }
        }

        // ---- The match moment names the group only to its members ------------------------------------

        "the match moment carries the group id to each member, and not to a member who left" {
            runBlocking {
                val (a, b, t) = seed("Ava", "Ben", "Tess")
                togetherMatch(a, b, t)
                val messaging = messaging()
                val group = assertIs<PsyncGroupOpening.Opened>(messaging.openPsyncGroupConversation(t, a)).conversationId.toString()
                val celebrations =
                    MatchCelebrationService(
                        JdbcMatchCelebrationRepository(dataSource),
                        psyncGroupConversationLookup = messaging.psyncGroupConversationLookup,
                    )

                // T's moment (two matches, folded into one when the together row is found) names the group.
                val targetMoments = celebrations.listUncelebrated(t).items
                assertTrue(targetMoments.isNotEmpty())
                assertTrue(targetMoments.all { it.conversationId == group })
                assertEquals(
                    group,
                    celebrations
                        .listUncelebrated(a)
                        .items
                        .single()
                        .conversationId,
                )
                assertEquals(
                    group,
                    celebrations
                        .listUncelebrated(b)
                        .items
                        .single()
                        .conversationId,
                )

                // A leaves (unmatching T): the lookup no longer names the group to A, only to B and T.
                swipe(messaging).unmatch(a, UnmatchRequestDto(t.toString(), conversationId = group))
                assertNull(messaging.findPsyncGroupConversationId(a, t))
                assertNull(messaging.findPsyncGroupConversationId(a, b), "the couple are never each other's counterpart")
                assertEquals(
                    group,
                    celebrations
                        .listUncelebrated(b)
                        .items
                        .single()
                        .conversationId,
                )
            }
        }
    })

/** An active Psync session of [a] and [b] over one card, [target], liked by both; links the couple first. */
private fun DataSource.p8SeedSession(
    a: UUID,
    b: UUID,
    target: UUID,
    linkCouple: Boolean = true,
): UUID {
    if (linkCouple) p8Link(a, b)
    val linkId = p8Uuid("SELECT id FROM user_profile_links WHERE user_id = ? AND linked_user_id = ?", a, b)
    val sessionId = UUID.randomUUID()
    p8Exec(
        "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
            "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
        sessionId,
        linkId,
        a,
    )
    p8Exec(
        "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
            "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
        sessionId,
        a,
        sessionId,
        b,
    )
    p8Exec(
        "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
            "VALUES (?, ?, 0, ?, ?, '{}'::jsonb)",
        UUID.randomUUID(),
        sessionId,
        target,
        "card-token-hash-$sessionId",
    )
    for (liker in listOf(a, b)) {
        p8Exec(
            "INSERT INTO psync_session_actions (id, session_id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?, 'like')",
            UUID.randomUUID(),
            sessionId,
            liker,
            target,
        )
    }
    return sessionId
}

private fun DataSource.p8Link(
    a: UUID,
    b: UUID,
) = p8Exec(
    """
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES (?, ?, ?, 'active', now()), (?, ?, ?, 'active', now())
    """.trimIndent(),
    UUID.randomUUID(),
    a,
    b,
    UUID.randomUUID(),
    b,
    a,
)

private fun DataSource.p8SetTogetherEnabled(userId: UUID) =
    p8Exec(
        """
        INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true)
        ON CONFLICT (user_id) DO UPDATE SET together_enabled = true
        """.trimIndent(),
        userId,
    )

private fun DataSource.p8MatchId(
    a: UUID,
    b: UUID,
): UUID = p8Uuid("SELECT id FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)", a, b, a, b)

/** Psync couple groups whose participants are exactly [a], [b] and [c]. */
private fun DataSource.p8PsyncGroupsOf(
    a: UUID,
    b: UUID,
    c: UUID,
): Int =
    p8Count(
        """
        SELECT COUNT(*) FROM conversations c
        WHERE c.origin = 'psync' AND c.kind = 'group'
          AND (SELECT COUNT(*) FROM conversation_participants p WHERE p.conversation_id = c.id) = 3
          AND EXISTS (SELECT 1 FROM conversation_participants p WHERE p.conversation_id = c.id AND p.user_id = ?)
          AND EXISTS (SELECT 1 FROM conversation_participants p WHERE p.conversation_id = c.id AND p.user_id = ?)
          AND EXISTS (SELECT 1 FROM conversation_participants p WHERE p.conversation_id = c.id AND p.user_id = ?)
        """.trimIndent(),
        a,
        b,
        c,
    )

/** Swipe-origin conversations both people are in. */
private fun DataSource.p8SwipeOneToOnes(
    a: UUID,
    b: UUID,
): Int =
    p8Count(
        """
        SELECT COUNT(*) FROM conversations c
        WHERE c.origin = 'swipe'
          AND EXISTS (SELECT 1 FROM conversation_participants p WHERE p.conversation_id = c.id AND p.user_id = ?)
          AND EXISTS (SELECT 1 FROM conversation_participants p WHERE p.conversation_id = c.id AND p.user_id = ?)
        """.trimIndent(),
        a,
        b,
    )

private fun DataSource.p8ActiveParticipants(conversationId: UUID): Int =
    p8Count(
        "SELECT COUNT(*) FROM conversation_participants WHERE conversation_id = ? AND left_at IS NULL AND invitation_status = 'active'",
        conversationId,
    )

private fun DataSource.p8Exec(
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

private fun DataSource.p8Count(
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

private fun DataSource.p8Text(
    sql: String,
    vararg params: Any,
): String? =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

private fun DataSource.p8Uuid(
    sql: String,
    vararg params: Any,
): UUID =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getObject(1, UUID::class.java)
            }
        }
    }

/** The couple unlink (both directions of the link end). */
private fun DataSource.p8Unlink(
    a: UUID,
    b: UUID,
) = p8Exec(
    """
    UPDATE user_profile_links SET status = 'unlinked', unlinked_at = now(), updated_at = now()
    WHERE (user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?)
    """.trimIndent(),
    a,
    b,
    b,
    a,
)

/** A MATCH side effect in the outbox for the match of [actor] and [target], delivered or still owed; its id. */
private fun DataSource.p8OutboxMatch(
    actor: UUID,
    target: UUID,
    delivered: Boolean,
): UUID {
    val id = UUID.randomUUID()
    p8Exec(
        """
        INSERT INTO match_side_effect_outbox
            (id, kind, actor_user_id, target_user_id, match_id, created_at, next_attempt_at, delivered_at)
        VALUES (?, 'match', ?, ?, ?, now(), now(), CASE WHEN ? THEN now() ELSE NULL END)
        """.trimIndent(),
        id,
        actor,
        target,
        p8MatchId(actor, target),
        delivered,
    )
    return id
}
