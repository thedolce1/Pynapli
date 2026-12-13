package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.insertLiveSession
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Psync P-3 (PSYNC_SPEC "Resolution and notifications (P-3)"), end to end through the real match
 * side-effect path and the real notification outbox:
 *  - F1: only a like both partners made is delivered; a lone like is private (no row, no match, no push)
 *    and a lone Pineapple Like is refunded;
 *  - M6: a live Swipe pass by either partner means not shared; a live Swipe like stands for that partner's;
 *  - "You both liked": viewer-scoped, only on the second like, never for a lone like or a pass;
 *  - M4: one push to the target per couple (like or match); M5: the session pushes, once each.
 */
class PsyncResolutionP3IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val notifications by lazy { NotificationService(JdbcNotificationRepository(dataSource)) }

        fun service(
            candidates: List<UUID>,
            broadcaster: PsyncBroadcaster? = null,
            pineappleInventory: PsyncPineappleInventory? = null,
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
                activityService =
                    ActivityService(
                        JdbcActivityRepository(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                        ),
                    ),
                notificationPublisher = notifications,
                broadcaster = broadcaster,
                pineappleInventory = pineappleInventory,
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
            )

        // A push row is only written for someone with a device.
        suspend fun seedUser(name: String): UUID =
            UUID.randomUUID().also { id ->
                dataSource.p3InsertUser(id, name)
                notifications.registerPushDevice(
                    id,
                    RegisterPushDeviceRequestDto(platform = "android", deviceToken = "fcm-p3-$id"),
                    dataSource.insertLiveSession(id),
                )
            }

        suspend fun seedLinkedPair(): Pair<UUID, UUID> {
            val initiator = seedUser("Ivy")
            val partner = seedUser("Pat")
            dataSource.p3InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        // The initiator taps Start first, so the partner's Start deals the deck.
        suspend fun PsyncSessionService.activeSession(
            initiator: UUID,
            partner: UUID,
        ): UUID {
            val sessionId = UUID.fromString(create(initiator, CreatePsyncSessionRequestDto(deckSize = 25)).id)
            accept(sessionId, partner)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.actOn(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ): PsyncActionResponseDto =
            submitAction(
                sessionId,
                user,
                SubmitPsyncActionRequestDto(getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken, action),
            )

        suspend fun PsyncSessionService.bothLikedFor(
            sessionId: UUID,
            viewer: UUID,
            target: UUID,
        ): Boolean = getDeck(sessionId, viewer).cards.first { it.card.userId == target.toString() }.bothLiked

        fun psyncLikesBy(
            sessionId: UUID,
            actor: UUID,
        ): Int = dataSource.p3Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND actor_user_id = ?", sessionId, actor)

        fun matchesBetween(
            one: UUID,
            two: UUID,
        ): Int = dataSource.p3Count("SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)", one, two, two, one)

        fun pushKeysTo(recipient: UUID): List<String> = dataSource.p3Strings("SELECT idempotency_key FROM notification_outbox WHERE recipient_user_id = ?", recipient)

        fun psyncTargetKey(
            sessionId: UUID,
            target: UUID,
        ): String = "psync_target:$sessionId:$target"

        fun pushesTo(recipient: UUID): Int = dataSource.p3Count("SELECT COUNT(*) FROM notification_outbox WHERE recipient_user_id = ?", recipient)

        fun pushesTo(
            recipient: UUID,
            kind: String,
        ): Int = dataSource.p3Count("SELECT COUNT(*) FROM notification_outbox WHERE recipient_user_id = ? AND kind = ?", recipient, kind)

        // ---- F1: lone likes stay private ---------------------------------------------------------------

        "a lone like is never delivered, never matched (even when the target likes them) and pushes nothing" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                dataSource.p3InsertSwipe(target, initiator, "like")
                dataSource.p3SetTogetherEnabled(target)
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "pass")

                assertEquals("completed", svc.get(sessionId, initiator).status)
                assertEquals(0, psyncLikesBy(sessionId, initiator))
                assertEquals(0, matchesBetween(initiator, target))
                assertEquals(0, pushesTo(target), "the target hears nothing of a lone like")
                val recap = svc.getRecap(sessionId, initiator)
                assertEquals(0, recap.togetherMatchCount)
                assertEquals(0, recap.soloMatchCount)
            }
        }

        "a lone Pineapple Like is refunded at completion" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val inventory = P3PineappleInventory(dataSource, initiator, quantity = 1)
                val svc = service(listOf(target), pineappleInventory = inventory)
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "pineapple_like")
                assertEquals(0, inventory.remaining())
                svc.actOn(sessionId, partner, target, "pass")

                assertEquals(0, psyncLikesBy(sessionId, initiator))
                assertEquals(1, inventory.remaining(), "refunded: the like never left the couple")
            }
        }

        // ---- Shared likes ------------------------------------------------------------------------------

        "a shared like is delivered for both partners, tagged as the pair, with one push to the target under the shared key" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, psyncLikesBy(sessionId, initiator))
                assertEquals(1, psyncLikesBy(sessionId, partner))
                assertEquals(
                    2,
                    dataSource.p3Count(
                        "SELECT COUNT(*) FROM activity_events WHERE recipient_user_id = ? AND event_type = 'swipe_like' AND metadata->>'pairSessionId' = ?",
                        target,
                        sessionId.toString(),
                    ),
                )
                // Two plain likes would collapse to one push under the 4-hour LIKE throttle anyway, so the count
                // alone proves nothing about M4. The key does: the push is the session's one push to the target.
                // The mixed-likes, Pineapple, together-match and ordinary-match tests below guard the count.
                assertEquals(1, pushesTo(target))
                assertEquals(listOf(psyncTargetKey(sessionId, target)), pushKeysTo(target))
            }
        }

        "a shared Pineapple Like and plain like push the target once (the throttles alone would send both)" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                // PINEAPPLE_LIKE is throttled per sender and LIKE per recipient, so neither throttle sees the
                // other's push: only the shared key holds the target to one.
                svc.actOn(sessionId, initiator, target, "pineapple_like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, psyncLikesBy(sessionId, initiator))
                assertEquals(1, psyncLikesBy(sessionId, partner))
                assertEquals(1, pushesTo(target), "one push for the couple")
                assertEquals(1, pushesTo(target, NotificationKind.PINEAPPLE_LIKE), "the Pineapple Like is delivered first and wins")
                assertEquals(listOf(psyncTargetKey(sessionId, target)), pushKeysTo(target))
            }
        }

        "two shared Pineapple Likes push the target once, not once per sender" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "pineapple_like")
                svc.actOn(sessionId, partner, target, "pineapple_like")

                assertEquals(2, dataSource.p3Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND action = 'pineapple_like'", sessionId))
                assertEquals(1, pushesTo(target, NotificationKind.PINEAPPLE_LIKE))
                assertEquals(1, pushesTo(target))
            }
        }

        "a together match: both partners match the together-open target, who gets one match push" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                dataSource.p3InsertSwipe(target, initiator, "like")
                dataSource.p3SetTogetherEnabled(target)
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, matchesBetween(initiator, target))
                assertEquals(1, matchesBetween(partner, target))
                assertEquals(1, svc.getRecap(sessionId, initiator).togetherMatchCount)
                assertEquals(1, pushesTo(target, NotificationKind.MATCH))
                assertEquals(1, pushesTo(target))
            }
        }

        "a shared like meeting a target who likes one partner but isn't together-open: that partner's match, one push" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                dataSource.p3InsertSwipe(target, initiator, "like")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, matchesBetween(initiator, target))
                assertEquals(0, matchesBetween(partner, target))
                // The partner's like is delivered and waits in Likes You.
                assertEquals(1, psyncLikesBy(sessionId, partner))
                val recap = svc.getRecap(sessionId, initiator)
                assertEquals(0, recap.togetherMatchCount)
                assertEquals(0, recap.soloMatchCount)
                // The match push and the partner's like push collapse into one.
                assertEquals(1, pushesTo(target))
            }
        }

        // ---- M6: live Swipe decisions ------------------------------------------------------------------

        "a live Swipe pass by either partner means not shared: nothing delivered, no match" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                dataSource.p3InsertSwipe(target, initiator, "like")
                dataSource.p3SetTogetherEnabled(target)
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                // After the deal (a deck never deals a target either partner already decided on).
                dataSource.p3InsertSwipe(partner, target, "pass")

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(0, psyncLikesBy(sessionId, initiator))
                assertEquals(0, psyncLikesBy(sessionId, partner))
                assertEquals(0, matchesBetween(initiator, target))
                assertEquals(0, matchesBetween(partner, target))
                assertEquals(0, pushesTo(target))
            }
        }

        "a live Swipe pass by the initiator means not shared too: nothing delivered, no match" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                dataSource.p3InsertSwipe(target, partner, "like")
                dataSource.p3SetTogetherEnabled(target)
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                dataSource.p3InsertSwipe(initiator, target, "pass")

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(0, psyncLikesBy(sessionId, initiator))
                assertEquals(0, psyncLikesBy(sessionId, partner))
                assertEquals(0, matchesBetween(initiator, target))
                assertEquals(0, matchesBetween(partner, target), "not even the partner the target already likes")
                assertEquals(0, pushesTo(target))
            }
        }

        "a rewound Swipe pass doesn't count: the shared like is delivered" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                dataSource.p3InsertSwipe(partner, target, "pass", rewound = true)

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, psyncLikesBy(sessionId, initiator))
                assertEquals(1, psyncLikesBy(sessionId, partner))
            }
        }

        "a live Swipe like stands for that partner's like: the other's is delivered, nothing written twice" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                dataSource.p3InsertSwipe(partner, target, "like")

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                assertEquals(1, psyncLikesBy(sessionId, initiator))
                assertEquals(0, psyncLikesBy(sessionId, partner), "the partner's Swipe like already stands")
                assertEquals(
                    1,
                    dataSource.p3Count("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL", partner, target),
                )
            }
        }

        "a Psync Pineapple Like on top of the partner's standing Swipe like is refunded exactly once" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val inventory = P3PineappleInventory(dataSource, partner, quantity = 1)
                val svc = service(listOf(target), pineappleInventory = inventory)
                val sessionId = svc.activeSession(initiator, partner)
                dataSource.p3InsertSwipe(partner, target, "like")

                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "pineapple_like")
                assertEquals("completed", svc.get(sessionId, initiator).status)

                // Shared: the initiator's like is delivered; the partner's Swipe like stands for theirs (M6).
                assertEquals(1, psyncLikesBy(sessionId, initiator))
                assertEquals(0, psyncLikesBy(sessionId, partner))
                assertEquals(1, inventory.remaining(), "the Pineapple Like spent on top of the standing like is refunded")

                // Another completion and another sweep give nothing back twice.
                svc.complete(sessionId, partner)
                svc.complete(sessionId, initiator)
                svc.expireStale()
                assertEquals(1, inventory.remaining(), "refunded exactly once")
            }
        }

        // ---- "You both liked" ----------------------------------------------------------------------------

        "both liked is revealed only on the second like, to both partners, and never for a lone like or a pass" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val shared = seedUser("Sam")
                val lone = seedUser("Kim")
                val filler = seedUser("Lee")
                val broadcaster = PsyncBroadcaster(replay = 64)
                val svc = service(listOf(shared, lone, filler), broadcaster = broadcaster)
                val sessionId = svc.activeSession(initiator, partner)

                fun bothLikedDeltas() = broadcaster.deltas.replayCache.filter { it.type == PsyncBroadcaster.BOTH_LIKED }

                val first = svc.actOn(sessionId, initiator, shared, "like")
                assertFalse(first.bothLiked)
                assertFalse(svc.bothLikedFor(sessionId, initiator, shared))
                // The partner hasn't decided: the initiator's like must not show on their card.
                assertFalse(svc.bothLikedFor(sessionId, partner, shared))
                assertTrue(bothLikedDeltas().isEmpty())

                val second = svc.actOn(sessionId, partner, shared, "like")
                assertTrue(second.bothLiked)
                assertTrue(svc.bothLikedFor(sessionId, initiator, shared))
                assertTrue(svc.bothLikedFor(sessionId, partner, shared))
                assertEquals(setOf(initiator, partner), bothLikedDeltas().map { it.recipientUserId }.toSet())
                assertEquals(2, bothLikedDeltas().size)

                // A like the partner passed: nothing, for either of them.
                assertFalse(svc.actOn(sessionId, initiator, lone, "like").bothLiked)
                assertFalse(svc.actOn(sessionId, partner, lone, "pass").bothLiked)
                assertFalse(svc.bothLikedFor(sessionId, initiator, lone))
                assertFalse(svc.bothLikedFor(sessionId, partner, lone))
                assertEquals(2, bothLikedDeltas().size)
            }
        }

        // ---- M5: session pushes --------------------------------------------------------------------------

        "deck ready goes to the partner who started first, partner finished to the one still swiping, results to the other, once each" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedUser("Sam")
                val second = seedUser("Kim")
                val svc = service(listOf(first, second))
                val sessionId = svc.activeSession(initiator, partner)

                assertEquals(1, pushesTo(initiator, NotificationKind.PSYNC_DECK_READY))
                assertEquals(0, pushesTo(partner, NotificationKind.PSYNC_DECK_READY), "the partner dealt it and is looking at it")

                svc.actOn(sessionId, initiator, first, "pass")
                svc.actOn(sessionId, initiator, second, "pass")
                assertEquals(1, pushesTo(partner, NotificationKind.PSYNC_PARTNER_FINISHED))
                assertEquals(0, pushesTo(initiator, NotificationKind.PSYNC_PARTNER_FINISHED))

                svc.actOn(sessionId, partner, first, "pass")
                svc.actOn(sessionId, partner, second, "pass")
                assertEquals("completed", svc.get(sessionId, initiator).status)
                assertEquals(0, pushesTo(initiator, NotificationKind.PSYNC_PARTNER_FINISHED), "finishing last completes, it doesn't push")

                // The partner's last swipe completed it: they are looking at the recap, so only the initiator is
                // told. A repeated completion pushes nothing new.
                svc.complete(sessionId, partner)
                svc.complete(sessionId, initiator)
                assertEquals(1, pushesTo(initiator, NotificationKind.PSYNC_RESULTS))
                assertEquals(0, pushesTo(partner, NotificationKind.PSYNC_RESULTS))
                assertEquals(1, pushesTo(initiator, NotificationKind.PSYNC_DECK_READY))
            }
        }

        "See results now: results go only to the partner who didn't tap it" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedUser("Sam")
                val second = seedUser("Kim")
                val svc = service(listOf(first, second))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, first, "pass")

                svc.complete(sessionId, initiator)

                assertEquals("completed", svc.get(sessionId, initiator).status)
                assertEquals(0, pushesTo(initiator, NotificationKind.PSYNC_RESULTS))
                assertEquals(1, pushesTo(partner, NotificationKind.PSYNC_RESULTS))
            }
        }

        "leaving a started session: results go only to the partner who stayed" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedUser("Sam")
                val second = seedUser("Kim")
                val svc = service(listOf(first, second))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, partner, first, "pass")

                svc.leave(sessionId, partner)

                assertEquals("completed", svc.get(sessionId, initiator).status)
                assertEquals(1, pushesTo(initiator, NotificationKind.PSYNC_RESULTS))
                assertEquals(0, pushesTo(partner, NotificationKind.PSYNC_RESULTS))
            }
        }

        "the deadline resolving a still-linked couple's session: results go to both" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedUser("Sam")
                val second = seedUser("Kim")
                val svc = service(listOf(first, second))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, first, "pass")
                dataSource.p3Exec("UPDATE psync_sessions SET expires_at = now() - interval '1 minute' WHERE id = ?", sessionId)

                svc.expireStale()

                assertEquals("completed", svc.get(sessionId, initiator).status)
                assertEquals(1, pushesTo(initiator, NotificationKind.PSYNC_RESULTS))
                assertEquals(1, pushesTo(partner, NotificationKind.PSYNC_RESULTS))
            }
        }

        "a session ended by an unlink resolves with no results push to anyone" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedUser("Sam")
                val second = seedUser("Kim")
                val svc = service(listOf(first, second))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, first, "pass")
                com.pynapli.server.profilelink
                    .JdbcProfileLinkRepository(dataSource)
                    .unlinkCurrent(initiator)

                svc.expireStale()

                assertEquals("completed", dataSource.p3Strings("SELECT status FROM psync_sessions WHERE id = ?", sessionId).single())
                assertEquals(0, pushesTo(initiator, NotificationKind.PSYNC_RESULTS))
                assertEquals(0, pushesTo(partner, NotificationKind.PSYNC_RESULTS))
            }
        }

        // ---- Privacy -------------------------------------------------------------------------------------

        "the target's like and match pushes from Psync carry no partner's name or photo" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val liked = seedUser("Sam")
                val matched = seedUser("Kim")
                dataSource.p3InsertSwipe(matched, initiator, "like")
                dataSource.p3SetTogetherEnabled(matched)
                // The fuller copy level, so the copy is the most a push could ever say.
                for (target in listOf(liked, matched)) {
                    dataSource.p3Exec(
                        """
                        INSERT INTO notification_preferences (user_id, detail_level) VALUES (?, 'standard')
                        ON CONFLICT (user_id) DO UPDATE SET detail_level = 'standard'
                        """.trimIndent(),
                        target,
                    )
                }
                val svc = service(listOf(liked, matched))
                val sessionId = svc.activeSession(initiator, partner)
                for (target in listOf(liked, matched)) {
                    svc.actOn(sessionId, initiator, target, "like")
                    svc.actOn(sessionId, partner, target, "like")
                }

                assertEquals(1, pushesTo(liked, NotificationKind.LIKE))
                assertEquals(1, pushesTo(matched, NotificationKind.MATCH))
                val texts =
                    dataSource.p3Strings(
                        "SELECT title || ' ' || body || ' ' || payload::text FROM notification_outbox WHERE recipient_user_id IN (?, ?)",
                        liked,
                        matched,
                    )
                assertEquals(2, texts.size)
                assertTrue(texts.none { it.contains("Ivy") || it.contains("Pat") }, texts.toString())
                assertTrue(texts.none { it.contains("http") || it.contains("photo", ignoreCase = true) }, texts.toString())
            }
        }

        // ---- PS-6d: legacy solo matches stay private -----------------------------------------------------

        "a legacy solo match shows in the partner's recap only when its owner shares solo matches" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, target, "pass")
                svc.actOn(sessionId, partner, target, "pass")
                // A solo passthrough match the partner made in this session before P-3 retired them.
                dataSource.p3Exec(
                    "INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id) VALUES (?, ?, ?, 'solo', ?, NULL)",
                    UUID.randomUUID(),
                    sessionId,
                    target,
                    partner,
                )

                assertEquals(1, svc.getRecap(sessionId, partner).soloMatchCount, "the owner sees their own")
                assertEquals(0, svc.getRecap(sessionId, initiator).soloMatchCount)
                assertNull(svc.getRecap(sessionId, initiator).partnerSoloMatchCount, "private by default")

                dataSource.p3Exec(
                    """
                    INSERT INTO discovery_settings (user_id, share_psync_solo_matches) VALUES (?, true)
                    ON CONFLICT (user_id) DO UPDATE SET share_psync_solo_matches = true
                    """.trimIndent(),
                    partner,
                )

                assertEquals(1, svc.getRecap(sessionId, initiator).partnerSoloMatchCount, "shared by its owner")
                assertNull(svc.getRecap(sessionId, partner).partnerSoloMatchCount, "the initiator shares nothing")
            }
        }

        "session pushes name nobody: no target's name in the title or body" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedUser("Sam")
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")

                val texts =
                    dataSource.p3Strings(
                        "SELECT title || ' ' || body FROM notification_outbox WHERE recipient_user_id IN (?, ?) AND kind LIKE 'psync_%'",
                        initiator,
                        partner,
                    )
                assertTrue(texts.isNotEmpty())
                assertTrue(texts.none { it.contains("Sam") || it.contains("Candidate") }, texts.toString())
            }
        }
    })

/** Pineapple inventory backed by a real `premium_inventory` row, so the balance after a refund can be read. */
private class P3PineappleInventory(
    private val dataSource: DataSource,
    ownerUserId: UUID,
    quantity: Int,
) : PsyncPineappleInventory {
    val inventoryId: UUID = UUID.randomUUID()

    init {
        dataSource.p3Exec(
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
        dataSource.p3Exec("UPDATE premium_inventory SET quantity = quantity + 1 WHERE id = ?", inventoryId)
    }

    fun remaining(): Int = dataSource.p3Count("SELECT quantity FROM premium_inventory WHERE id = ?", inventoryId)
}

private fun DataSource.p3Exec(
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

private fun DataSource.p3Count(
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

private fun DataSource.p3Strings(
    sql: String,
    vararg params: Any,
): List<String> =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

private fun DataSource.p3InsertUser(
    userId: UUID,
    displayName: String,
) {
    p3Exec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
    p3Exec(
        """
        INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
        VALUES (?, ?, 30, 'single', 'approved', 'visible')
        """.trimIndent(),
        userId,
        displayName,
    )
}

/** An active link as production's acceptInvitation leaves it: one row each way. */
private fun DataSource.p3InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p3Exec(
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

private fun DataSource.p3SetTogetherEnabled(userId: UUID) =
    p3Exec(
        """
        INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true)
        ON CONFLICT (user_id) DO UPDATE SET together_enabled = true
        """.trimIndent(),
        userId,
    )

private fun DataSource.p3InsertSwipe(
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
    rewound: Boolean = false,
) = p3Exec(
    """
    INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, rewound_at)
    VALUES (?, ?, ?, ?, CASE WHEN ? THEN now() END)
    """.trimIndent(),
    UUID.randomUUID(),
    actorUserId,
    targetUserId,
    action,
    rewound,
)
