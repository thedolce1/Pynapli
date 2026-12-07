package com.pynapli.server.psync

import com.pynapli.server.account.JdbcAccountDeletionActions
import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.moderation.JdbcAdminRiskRepository
import com.pynapli.server.safety.AccountRiskStateRecord
import com.pynapli.server.safety.RateLimitCounter
import com.pynapli.server.safety.RateLimitRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Psync P-1 (PSYNC_SPEC "Eligibility and enforcement (P-1)"): a dealt card is re-checked against Swipe's
 * eligibility rule and either partner's blocks, hides and reports on deck read, submit and resolution;
 * counts and completion wait only for valid cards; submit has solo's risk and rate-limit checks; a ban,
 * lock or restricted tier cancels live sessions; resolution gates each participant's standing; and a Psync
 * rank writes no solo Swipe deck rows. Each resolution test acts first and flips state by SQL afterwards,
 * so the read and submit guards can't mask the one under test.
 */
class PsyncEligibilityEnforcementIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun service(
            candidates: List<UUID>,
            pineappleInventory: PsyncPineappleInventory? = null,
            riskPolicyService: RiskPolicyService? = null,
            rateLimitService: RateLimitService? = null,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = JdbcPsyncSessionRepository(dataSource),
                deckGenerator =
                    object : PsyncDeckGenerator {
                        override suspend fun rankCandidates(
                            viewerUserId: UUID,
                            filters: SwipeDeckRequestDto,
                            limit: Int,
                        ): List<SwipeCardDto> =
                            candidates.take(limit).map { id ->
                                SwipeCardDto(userId = id.toString(), displayName = "Candidate ${id.toString().take(4)}", rankToken = "rank:$id")
                            }
                    },
                blockRepository =
                    com.pynapli.server.safety
                        .JdbcBlockRepository(dataSource),
                hiddenProfileRepository =
                    com.pynapli.server.safety
                        .JdbcHiddenProfileRepository(dataSource),
                pineappleInventory = pineappleInventory,
                riskPolicyService = riskPolicyService,
                rateLimitService = rateLimitService,
                travelLocationRepository =
                    com.pynapli.server.location
                        .JdbcTravelLocationRepository(dataSource),
            )

        fun seedLinkedPair(): Pair<UUID, UUID> {
            val initiator = UUID.randomUUID()
            val partner = UUID.randomUUID()
            dataSource.p1InsertUser(initiator, "Initiator")
            dataSource.p1InsertUser(partner, "Partner")
            dataSource.p1InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        fun seedTarget(name: String = "Target"): UUID = UUID.randomUUID().also { dataSource.p1InsertUser(it, name) }

        suspend fun PsyncSessionService.activeSession(
            initiator: UUID,
            partner: UUID,
        ): UUID {
            val created = create(initiator, CreatePsyncSessionRequestDto(deckSize = 25))
            val sessionId = UUID.fromString(created.id)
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
        ) = submitAction(sessionId, user, SubmitPsyncActionRequestDto(tokenFor(sessionId, user, target), action))

        // Each way a target stops being swipeable mid-session (Swipe's own rule, SwipeTargetEligibilitySql).
        val ineligibleBy: Map<String, String> =
            mapOf(
                "banned" to "UPDATE users SET status = 'banned' WHERE id = ?",
                "suspended" to "UPDATE users SET status = 'suspended' WHERE id = ?",
                "deleted" to "UPDATE users SET status = 'deleted', deleted_at = now() WHERE id = ?",
                "profile hidden" to "UPDATE profiles SET visibility_status = 'hidden' WHERE user_id = ?",
                "off Swipe" to
                    "INSERT INTO discovery_settings (user_id, swipe_visible) VALUES (?, false) " +
                    "ON CONFLICT (user_id) DO UPDATE SET swipe_visible = false",
                "incognito" to
                    "INSERT INTO discovery_settings (user_id, incognito) VALUES (?, true) " +
                    "ON CONFLICT (user_id) DO UPDATE SET incognito = true",
                "quarantined" to
                    "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, 75, 'quarantine') " +
                    "ON CONFLICT (user_id) DO UPDATE SET tier = 'quarantine', score = 75",
                "terminated" to
                    "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, 95, 'terminate') " +
                    "ON CONFLICT (user_id) DO UPDATE SET tier = 'terminate', score = 95",
            )

        // ---- H1: deck read ---------------------------------------------------------------------------

        "a target who stops being swipeable drops from both partners' decks, whatever the reason" {
            runBlocking {
                for ((reason, sql) in ineligibleBy) {
                    val (initiator, partner) = seedLinkedPair()
                    val keep = seedTarget("Keep")
                    val gone = seedTarget("Gone")
                    val svc = service(listOf(keep, gone))
                    val sessionId = svc.activeSession(initiator, partner)
                    assertEquals(2, svc.getDeck(sessionId, initiator).cards.size, reason)

                    dataSource.p1Exec(sql, gone)

                    for (viewer in listOf(initiator, partner)) {
                        val deck = svc.getDeck(sessionId, viewer)
                        assertEquals(listOf(keep.toString()), deck.cards.map { it.card.userId }, reason)
                        // H3: the dropped card no longer counts toward the deck either.
                        assertEquals(1, deck.deckSize, reason)
                    }
                }
            }
        }

        "a target with no settings row stays on the deck (column defaults), so the rule fails open nowhere else" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                assertEquals(listOf(target.toString()), svc.getDeck(sessionId, initiator).cards.map { it.card.userId })
            }
        }

        "a target either partner reported mid-session drops from both decks" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val keep = seedTarget("Keep")
                val reported = seedTarget("Reported")
                val svc = service(listOf(keep, reported))
                val sessionId = svc.activeSession(initiator, partner)

                // A report row alone (no hide): the deck read must read reports itself.
                dataSource.p1InsertReport(partner, reported)

                assertEquals(listOf(keep.toString()), svc.getDeck(sessionId, initiator).cards.map { it.card.userId })
                assertEquals(listOf(keep.toString()), svc.getDeck(sessionId, partner).cards.map { it.card.userId })
            }
        }

        // ---- H1: submit --------------------------------------------------------------------------------

        "a swipe on a card whose target stopped being swipeable is refused, records nothing and spends nothing" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val filler = seedTarget("Filler")
                val inventory = P1PineappleInventory(dataSource, initiator, quantity = 1)
                val svc = service(listOf(target, filler), pineappleInventory = inventory)
                val sessionId = svc.activeSession(initiator, partner)
                val token = svc.tokenFor(sessionId, initiator, target)

                dataSource.p1Exec(ineligibleBy.getValue("incognito"), target)

                val error =
                    assertFailsWith<PsyncException> {
                        svc.submitAction(sessionId, initiator, SubmitPsyncActionRequestDto(token, "pineapple_like"))
                    }
                assertEquals("PSYNC_INVALID_CARD", error.code)
                assertEquals(0, dataSource.p1CountSessionActions(sessionId, initiator))
                assertEquals(1, inventory.remaining())
            }
        }

        "a swipe on a card the partner hid mid-session is refused" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val filler = seedTarget("Filler")
                val svc = service(listOf(target, filler))
                val sessionId = svc.activeSession(initiator, partner)
                val token = svc.tokenFor(sessionId, initiator, target)

                dataSource.p1InsertHide(partner, target)

                val error =
                    assertFailsWith<PsyncException> {
                        svc.submitAction(sessionId, initiator, SubmitPsyncActionRequestDto(token, "like"))
                    }
                assertEquals("PSYNC_INVALID_CARD", error.code)
                assertEquals(0, dataSource.p1CountSessionActions(sessionId, initiator))
            }
        }

        // ---- M7: submit risk + rate limit ----------------------------------------------------------------

        "a Psync swipe from a member in a restricted risk tier is refused with RISK_RESTRICTED" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                var restricted = false
                val policy =
                    RiskPolicyService(loadRiskState = { userId ->
                        if (restricted && userId == initiator) {
                            AccountRiskStateRecord(userId, 75, "quarantine", null, null, Instant.now())
                        } else {
                            null
                        }
                    })
                val svc = service(listOf(target), riskPolicyService = policy)
                val sessionId = svc.activeSession(initiator, partner)
                val token = svc.tokenFor(sessionId, initiator, target)

                restricted = true
                val error =
                    assertFailsWith<PsyncException> {
                        svc.submitAction(sessionId, initiator, SubmitPsyncActionRequestDto(token, "like"))
                    }
                assertEquals("RISK_RESTRICTED", error.code)
                assertEquals(0, dataSource.p1CountSessionActions(sessionId, initiator))
            }
        }

        "a Psync swipe over the SWIPE_ACTION limit is refused with RATE_LIMITED" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target), rateLimitService = swipeActionExhaustedLimiter())
                val sessionId = svc.activeSession(initiator, partner)
                val token = svc.tokenFor(sessionId, initiator, target)

                val error =
                    assertFailsWith<PsyncException> {
                        svc.submitAction(sessionId, initiator, SubmitPsyncActionRequestDto(token, "like"))
                    }
                assertEquals("RATE_LIMITED", error.code)
                assertEquals(0, dataSource.p1CountSessionActions(sessionId, initiator))
            }
        }

        // ---- H1 / H4: resolution -------------------------------------------------------------------------

        "a target who stopped being swipeable after both liked is skipped at resolution and the Pineapple Like refunded" {
            runBlocking {
                for (reason in listOf("banned", "incognito", "quarantined", "off Swipe")) {
                    val (initiator, partner) = seedLinkedPair()
                    val target = seedTarget()
                    val filler = seedTarget("Filler")
                    dataSource.p1SetTogetherEnabled(target)
                    dataSource.p1InsertSwipeLike(target, initiator)
                    val inventory = P1PineappleInventory(dataSource, initiator, quantity = 1)
                    val svc = service(listOf(target, filler), pineappleInventory = inventory)
                    val sessionId = svc.activeSession(initiator, partner)
                    svc.actOn(sessionId, initiator, target, "pineapple_like")
                    svc.actOn(sessionId, partner, target, "like")

                    dataSource.p1Exec(ineligibleBy.getValue(reason), target)
                    svc.complete(sessionId, initiator)

                    assertEquals(0, dataSource.p1CountMatchesFor(target), reason)
                    assertEquals(0, dataSource.p1PsyncSwipeActions(sessionId, target), reason)
                    assertEquals(1, inventory.remaining(), reason)
                }
            }
        }

        "a target either partner hid or reported mid-session is never liked or matched, and the Pineapple Like is refunded" {
            runBlocking {
                for (how in listOf("hide", "report")) {
                    val (initiator, partner) = seedLinkedPair()
                    val target = seedTarget()
                    val filler = seedTarget("Filler")
                    dataSource.p1SetTogetherEnabled(target)
                    dataSource.p1InsertSwipeLike(target, initiator)
                    val inventory = P1PineappleInventory(dataSource, initiator, quantity = 1)
                    val svc = service(listOf(target, filler), pineappleInventory = inventory)
                    val sessionId = svc.activeSession(initiator, partner)
                    svc.actOn(sessionId, initiator, target, "pineapple_like")
                    svc.actOn(sessionId, partner, target, "like")

                    // The OTHER partner (not the liker who paid) hides or reports, with no block.
                    if (how == "hide") dataSource.p1InsertHide(partner, target) else dataSource.p1InsertReport(partner, target)
                    svc.complete(sessionId, initiator)

                    assertEquals(0, dataSource.p1CountMatchesFor(target), how)
                    assertEquals(0, dataSource.p1PsyncSwipeActions(sessionId, target), how)
                    assertEquals(1, inventory.remaining(), how)
                }
            }
        }

        "a like from a partner the target unmatched mid-session is never delivered, which leaves the other's like lone: nothing (P-3)" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val filler = seedTarget("Filler")
                dataSource.p1SetTogetherEnabled(target)
                dataSource.p1InsertSwipeLike(target, initiator)
                dataSource.p1InsertSwipeLike(target, partner)
                val inventory = P1PineappleInventory(dataSource, initiator, quantity = 1)
                val svc = service(listOf(target, filler), pineappleInventory = inventory)
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, target, "pineapple_like")
                svc.actOn(sessionId, partner, target, "like")

                // The target unmatches the initiator after both swiped (S2-1 stores the pair in canonical order).
                dataSource.p1Exec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    initiator,
                    target,
                    initiator,
                    target,
                    target,
                )
                svc.complete(sessionId, initiator)

                assertEquals(0, dataSource.p1PsyncSwipeActionsBy(sessionId, initiator))
                assertEquals(0, dataSource.p1CountMatchesBetween(initiator, target))
                assertEquals(1, inventory.remaining())
                // P-3 (F1): the partner's like is now lone. It stays private: not delivered and no match,
                // even though the target already likes them.
                assertEquals(0, dataSource.p1PsyncSwipeActionsBy(sessionId, partner))
                assertEquals(0, dataSource.p1CountMatchesBetween(partner, target))
                assertEquals(0, svc.getRecap(sessionId, initiator).togetherMatchCount)
            }
        }

        // ---- H2 / M7: participant standing at resolution ---------------------------------------------------

        "a participant who fell out of good standing has no likes delivered, which leaves the other's like lone: nothing (P-3)" {
            runBlocking {
                for (sql in listOf(
                    "UPDATE users SET status = 'suspended' WHERE id = ?",
                    "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, 75, 'quarantine')",
                )) {
                    val (initiator, partner) = seedLinkedPair()
                    val target = seedTarget()
                    val filler = seedTarget("Filler")
                    dataSource.p1SetTogetherEnabled(target)
                    // The target likes both, so without the gate this is a together match with both.
                    dataSource.p1InsertSwipeLike(target, initiator)
                    dataSource.p1InsertSwipeLike(target, partner)
                    val svc = service(listOf(target, filler))
                    val sessionId = svc.activeSession(initiator, partner)
                    svc.actOn(sessionId, initiator, target, "like")
                    svc.actOn(sessionId, partner, target, "like")

                    // By SQL, not the admin action, so the session is not cancelled first.
                    dataSource.p1Exec(sql, partner)
                    svc.complete(sessionId, initiator)

                    assertEquals(0, dataSource.p1PsyncSwipeActionsBy(sessionId, partner), sql)
                    assertEquals(0, dataSource.p1CountMatchesBetween(partner, target), sql)
                    assertEquals(0, svc.getRecap(sessionId, initiator).togetherMatchCount, sql)
                    // P-3 (F1): the initiator's like is now lone. It stays private: not delivered and no match,
                    // even though the target already likes them.
                    assertEquals(0, dataSource.p1PsyncSwipeActionsBy(sessionId, initiator), sql)
                    assertEquals(0, dataSource.p1CountMatchesBetween(initiator, target), sql)
                }
            }
        }

        "admin ban, lock and a restricted tier cancel the member's live session; a milder tier does not" {
            runBlocking {
                val admin = JdbcAdminRiskRepository(dataSource)

                suspend fun act(
                    name: String,
                    user: UUID,
                ) = when (name) {
                    "ban" -> admin.banAccount(user, "moderator-1", "confirmed abuse")
                    "lock" -> admin.lockAccount(user, "moderator-1", "confirmed scam")
                    else -> admin.setRiskTier(user, name, "moderator-1", "review")
                }
                for (name in listOf("ban", "lock", "quarantine", "terminate")) {
                    val (initiator, partner) = seedLinkedPair()
                    val target = seedTarget()
                    val filler = seedTarget("Filler")
                    val inventory = P1PineappleInventory(dataSource, initiator, quantity = 1)
                    val svc = service(listOf(target, filler), pineappleInventory = inventory)
                    val sessionId = svc.activeSession(initiator, partner)
                    // The innocent partner's Pineapple Like is never delivered and comes back.
                    svc.actOn(sessionId, initiator, target, "pineapple_like")

                    assertNotNull(act(name, partner), name)

                    assertEquals("cancelled", dataSource.p1StatusOf(sessionId), name)
                    svc.expireStale()
                    assertEquals(0, dataSource.p1PsyncSwipeActions(sessionId, target), name)
                    assertEquals(1, inventory.remaining(), name)
                }

                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                assertNotNull(admin.setRiskTier(partner, "friction", "moderator-1", "first look"))
                assertEquals("active", dataSource.p1StatusOf(sessionId))
            }
        }

        "a ban or deletion waiting on a session row a completion holds lets that completion's FK inserts through" {
            runBlocking {
                for (how in listOf("ban", "delete")) {
                    val (initiator, partner) = seedLinkedPair()
                    val target = seedTarget()
                    val svc = service(listOf(target))
                    val sessionId = svc.activeSession(initiator, partner)

                    dataSource.connection.use { holder ->
                        // Stands in for a completion: it holds the session row first.
                        holder.autoCommit = false
                        holder.prepareStatement("SELECT id FROM psync_sessions WHERE id = ? FOR UPDATE").use { statement ->
                            statement.setObject(1, sessionId)
                            statement.executeQuery().close()
                        }
                        val enforcement =
                            async(Dispatchers.IO) {
                                when (how) {
                                    "ban" -> JdbcAdminRiskRepository(dataSource).banAccount(partner, "moderator-1", "confirmed abuse")
                                    else ->
                                        JdbcAccountDeletionActions(
                                            dataSource,
                                            ContactBlockTokens.localDevelopment(),
                                            metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                                        ).deleteAccount(partner)
                                }
                            }
                        // The ban or deletion now holds its users row lock and waits on the session row.
                        dataSource.p1AwaitBlockedOnPsyncCancel(how)
                        // The completion's FK insert takes FOR KEY SHARE on the member's users row. With a
                        // key-strength lock held there by the waiter, Postgres would abort one side (40P01).
                        holder
                            .prepareStatement("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')")
                            .use { statement ->
                                statement.setObject(1, UUID.randomUUID())
                                statement.setObject(2, partner)
                                statement.setObject(3, target)
                                statement.executeUpdate()
                            }
                        holder.commit()
                        assertNotNull(enforcement.await(), how)
                    }
                    assertEquals("cancelled", dataSource.p1StatusOf(sessionId), how)
                }
            }
        }

        // ---- H3: counts and completion over valid cards only ----------------------------------------------

        "the deck auto-completes on the last swipe when another card dropped first" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val keep = seedTarget("Keep")
                val gone = seedTarget("Gone")
                val svc = service(listOf(keep, gone))
                val sessionId = svc.activeSession(initiator, partner)

                dataSource.p1Exec(ineligibleBy.getValue("banned"), gone)

                assertFalse(svc.actOn(sessionId, initiator, keep, "pass").sessionCompleted)
                assertTrue(svc.actOn(sessionId, partner, keep, "pass").sessionCompleted)
                assertEquals("completed", dataSource.p1StatusOf(sessionId))
            }
        }

        "a session whose last owed card dropped resolves on the next deck read, whatever dropped it" {
            runBlocking {
                for (how in listOf("block", "hide", "report", "ineligible")) {
                    val (initiator, partner) = seedLinkedPair()
                    val keep = seedTarget("Keep")
                    val gone = seedTarget("Gone")
                    val svc = service(listOf(keep, gone))
                    val sessionId = svc.activeSession(initiator, partner)
                    svc.actOn(sessionId, initiator, keep, "pass")
                    svc.actOn(sessionId, partner, keep, "pass")
                    assertEquals("active", dataSource.p1StatusOf(sessionId), how)

                    when (how) {
                        "block" -> dataSource.p1InsertBlock(gone, partner)
                        "hide" -> dataSource.p1InsertHide(initiator, gone)
                        "report" -> dataSource.p1InsertReport(partner, gone)
                        else -> dataSource.p1Exec(ineligibleBy.getValue("suspended"), gone)
                    }
                    svc.getDeck(sessionId, initiator)

                    assertEquals("completed", dataSource.p1StatusOf(sessionId), how)
                }
            }
        }

        "a refused swipe on the last owed card resolves the session" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val keep = seedTarget("Keep")
                val gone = seedTarget("Gone")
                val svc = service(listOf(keep, gone))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, keep, "pass")
                svc.actOn(sessionId, initiator, gone, "pass")
                val token = svc.tokenFor(sessionId, partner, gone)
                svc.actOn(sessionId, partner, keep, "pass")

                dataSource.p1Exec(ineligibleBy.getValue("banned"), gone)
                assertFailsWith<PsyncException> {
                    svc.submitAction(sessionId, partner, SubmitPsyncActionRequestDto(token, "like"))
                }

                assertEquals("completed", dataSource.p1StatusOf(sessionId))
            }
        }

        "P-5 M8: a dropped card one partner already answered comes off both decks, and nobody finishes early" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val a = seedTarget("A")
                val b = seedTarget("B")
                val gone = seedTarget("Gone")
                val svc = service(listOf(a, b, gone))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, gone, "pass")

                dataSource.p1Exec(ineligibleBy.getValue("banned"), gone)

                // One drop set for the couple: the card is gone for both, answered or not, so the two deck sizes
                // are the same and comparing them reveals nothing (before P-5 the initiator's said 3).
                assertEquals(2, svc.getDeck(sessionId, partner).deckSize)
                assertEquals(2, svc.getDeck(sessionId, initiator).deckSize)
                svc.actOn(sessionId, partner, a, "pass")
                svc.actOn(sessionId, partner, b, "pass")
                val answer = svc.actOn(sessionId, initiator, a, "pass")
                assertFalse(answer.sessionCompleted)
                // The answer on the dropped card no longer counts either: 1 of 2, never 2 of 2.
                assertEquals(1, answer.actedCount)
                assertEquals(2, answer.deckSize)
                assertEquals("active", dataSource.p1StatusOf(sessionId))
                assertTrue(svc.actOn(sessionId, initiator, b, "pass").sessionCompleted)
            }
        }

        "an ended session's deck size is frozen at completion: a target turning incognito later changes nothing" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val a = seedTarget("A")
                val b = seedTarget("B")
                val gone = seedTarget("Gone")
                val svc = service(listOf(a, b, gone))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, a, "pass")
                svc.actOn(sessionId, partner, a, "pass")
                dataSource.p1Exec(ineligibleBy.getValue("banned"), gone)
                assertEquals(2, svc.get(sessionId, partner).deckSize)

                // Ended early: b is unanswered by both and still valid, gone dropped while unanswered.
                svc.complete(sessionId, initiator)
                assertEquals("completed", dataSource.p1StatusOf(sessionId))
                assertEquals(2, svc.get(sessionId, partner).deckSize)
                assertEquals(2, svc.get(sessionId, initiator).deckSize)

                // A live count would drop b now and say 1, telling the couple what b did after the session.
                dataSource.p1Exec(ineligibleBy.getValue("incognito"), b)
                assertEquals(2, svc.get(sessionId, partner).deckSize)
                assertEquals(2, svc.get(sessionId, initiator).deckSize)
            }
        }

        "a cancelled session's deck size is never live: it stays the dealt size whatever its targets do" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val b = seedTarget("B")
                val gone = seedTarget("Gone")
                val svc = service(listOf(b, gone))
                val sessionId = svc.activeSession(initiator, partner)
                dataSource.p1Exec(ineligibleBy.getValue("banned"), gone)
                assertEquals(1, svc.get(sessionId, initiator).deckSize)

                assertNotNull(JdbcAdminRiskRepository(dataSource).banAccount(partner, "moderator-1", "confirmed abuse"))
                assertEquals("cancelled", dataSource.p1StatusOf(sessionId))
                assertEquals(2, svc.get(sessionId, initiator).deckSize)

                dataSource.p1Exec(ineligibleBy.getValue("incognito"), b)
                assertEquals(2, svc.get(sessionId, initiator).deckSize)
            }
        }

        // ---- L6: a Psync rank writes no solo Swipe deck rows ---------------------------------------------

        "ranking a Psync deck writes no solo Swipe deck session or cards for the initiator" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val initiator = UUID.randomUUID()
                val partner = UUID.randomUUID()
                val target = UUID.randomUUID()
                dataSource.insertDiscoverableUser(initiator, "Initiator", 35, longitude = -79.38, latitude = 43.65)
                dataSource.insertDiscoverableUser(partner, "Partner", 34, longitude = -79.381, latitude = 43.65)
                dataSource.insertDiscoverableUser(target, "Target", 33, longitude = -79.382, latitude = 43.651)
                dataSource.insertActiveProfileLink(userId = initiator, linkedUserId = partner)
                val request = SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20)

                val psync = graph.swipe.queryDeckForPsync(initiator, partner, request)
                assertTrue(target.toString() in psync.items.map { it.userId })
                assertEquals(null, psync.nextCursor)
                assertEquals(0, dataSource.p1CountSoloDeckRows(initiator))

                // Control: the solo deck of the same viewer does write them.
                graph.swipe.queryDeck(initiator, request)
                assertTrue(dataSource.p1CountSoloDeckRows(initiator) > 0)
            }
        }
    })

/** SWIPE_ACTION always over its limit; every other action under it. */
private fun swipeActionExhaustedLimiter(): RateLimitService =
    RateLimitService(
        object : RateLimitRepository {
            override suspend fun increment(
                key: String,
                windowSeconds: Long,
            ): RateLimitCounter = RateLimitCounter(count = if (":swipe_action:" in key) 1_000_000L else 1L, ttlSeconds = windowSeconds)

            override suspend fun current(key: String): RateLimitCounter? = null
        },
    )

private class P1PineappleInventory(
    private val dataSource: DataSource,
    private val ownerUserId: UUID,
    quantity: Int,
) : PsyncPineappleInventory {
    val inventoryId: UUID = UUID.randomUUID()

    init {
        dataSource.p1Exec(
            "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, 'pineapple_like', ?, 'dev')",
            inventoryId,
            ownerUserId,
            quantity,
        )
    }

    override suspend fun consume(userId: UUID): UUID? =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE premium_inventory SET quantity = quantity - 1 WHERE id = ? AND user_id = ? AND quantity > 0",
                ).use { statement ->
                    statement.setObject(1, inventoryId)
                    statement.setObject(2, userId)
                    if (statement.executeUpdate() > 0) inventoryId else null
                }
        }

    override suspend fun refund(inventoryId: UUID) {
        dataSource.p1Exec("UPDATE premium_inventory SET quantity = quantity + 1 WHERE id = ?", inventoryId)
    }

    fun remaining(): Int = dataSource.p1Count("SELECT quantity FROM premium_inventory WHERE id = ?", inventoryId)
}

private fun DataSource.p1Exec(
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

private fun DataSource.p1Count(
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

private fun DataSource.p1InsertUser(
    userId: UUID,
    displayName: String,
) {
    p1Exec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
    p1Exec(
        """
        INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
        VALUES (?, ?, 30, 'single', 'approved', 'visible')
        """.trimIndent(),
        userId,
        displayName,
    )
}

private fun DataSource.p1InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p1Exec(
    "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
    UUID.randomUUID(),
    userId,
    linkedUserId,
)

private fun DataSource.p1InsertBlock(
    blockerUserId: UUID,
    blockedUserId: UUID,
) = p1Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), blockerUserId, blockedUserId)

private fun DataSource.p1InsertHide(
    hiderUserId: UUID,
    hiddenUserId: UUID,
) = p1Exec("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), hiderUserId, hiddenUserId)

private fun DataSource.p1InsertReport(
    reporterUserId: UUID,
    reportedUserId: UUID,
) = p1Exec(
    "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, category) VALUES (?, ?, ?, 'profile', 'harassment_or_threats')",
    UUID.randomUUID(),
    reporterUserId,
    reportedUserId,
)

private fun DataSource.p1SetTogetherEnabled(userId: UUID) =
    p1Exec(
        "INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true) ON CONFLICT (user_id) DO UPDATE SET together_enabled = true",
        userId,
    )

private fun DataSource.p1InsertSwipeLike(
    actorUserId: UUID,
    targetUserId: UUID,
) = p1Exec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), actorUserId, targetUserId)

private fun DataSource.p1CountSessionActions(
    sessionId: UUID,
    actorUserId: UUID,
): Int = p1Count("SELECT COUNT(*) FROM psync_session_actions WHERE session_id = ? AND actor_user_id = ?", sessionId, actorUserId)

/** Likes this session delivered to [targetUserId], from either partner. */
private fun DataSource.p1PsyncSwipeActions(
    sessionId: UUID,
    targetUserId: UUID,
): Int = p1Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND target_user_id = ?", sessionId, targetUserId)

/** Likes this session delivered from [actorUserId], to anyone. */
private fun DataSource.p1PsyncSwipeActionsBy(
    sessionId: UUID,
    actorUserId: UUID,
): Int = p1Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND actor_user_id = ?", sessionId, actorUserId)

private fun DataSource.p1CountMatchesFor(userId: UUID): Int = p1Count("SELECT COUNT(*) FROM matches WHERE user_a = ? OR user_b = ?", userId, userId)

private fun DataSource.p1CountMatchesBetween(
    userOne: UUID,
    userTwo: UUID,
): Int =
    p1Count(
        "SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)",
        userOne,
        userTwo,
        userTwo,
        userOne,
    )

private fun DataSource.p1CountSoloDeckRows(viewerUserId: UUID): Int =
    p1Count(
        "SELECT (SELECT COUNT(*) FROM swipe_deck_sessions WHERE viewer_user_id = ?) + (SELECT COUNT(*) FROM swipe_deck_cards WHERE viewer_user_id = ?)",
        viewerUserId,
        viewerUserId,
    )

/** Waits until some backend is blocked on a lock in cancelLivePsyncSessionsOf's UPDATE (10 s at most). */
private suspend fun DataSource.p1AwaitBlockedOnPsyncCancel(label: String) {
    repeat(200) {
        val blocked =
            p1Count(
                """
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database()
                  AND wait_event_type = 'Lock'
                  AND query LIKE '%UPDATE psync_sessions%SET status = ''cancelled''%'
                """.trimIndent(),
            )
        if (blocked > 0) return
        delay(50)
    }
    error("$label never waited on the Psync session row")
}

private fun DataSource.p1StatusOf(sessionId: UUID): String? =
    connection.use { connection ->
        connection.prepareStatement("SELECT status FROM psync_sessions WHERE id = ?").use { statement ->
            statement.setObject(1, sessionId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }
