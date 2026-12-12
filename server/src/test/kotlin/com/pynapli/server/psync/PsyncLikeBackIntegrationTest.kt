package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityEventRecord
import com.pynapli.server.activity.ActivityFeedQuery
import com.pynapli.server.activity.ActivityRepository
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.JdbcLikeBackOfferLookup
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.SwipeException
import com.pynapli.server.swipe.SwipeLikeCap
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.swipe.dealtRequest
import com.pynapli.server.swipe.likeWindow
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.insertLiveSession
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Psync P-3b (PSYNC_SPEC "Liking back a couple (P-3b)"): a couple's shared like is answered as the couple,
 * through the real resolution, the real Likes You feed, the real like-back and Swipe paths and the real
 * notification outbox:
 *  - R1: one call answers the "liked you together" card; both partners matched, the together row written,
 *    one like charged, one match push per partner and none to the person who answered; a partner who can't
 *    be answered is left out and the answer says so;
 *  - R2: a together-open member who likes one partner in Swipe matches the couple; one who isn't matches
 *    that partner only, and the other's like stays answerable; an old client's two calls charge and
 *    announce once;
 *  - R3: a Free member (reveal 1) sees the couple's card whole and can answer it;
 *  - R4: a like past its Travel tail is not offered and is refused;
 *  - R5: resolution uses the shared live-like definition (Travel tail);
 *  - R6: the profile's Like back offer only for a like the viewer's Likes You reveals.
 */
class PsyncLikeBackIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val notifications by lazy { NotificationService(JdbcNotificationRepository(dataSource)) }
        val contactTokens = ContactBlockTokens.localDevelopment()

        fun activityService(plans: Boolean) =
            ActivityService(
                JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
            )

        // plans = true: the real plans (no subscription row: Free, like cap 50, Likes You reveal 1).
        // plans = false: nothing metered and every liker revealed.
        // The real block and "Hide from people you know" gates, so the service-side checks really run.
        fun swipeService(plans: Boolean = true) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
                notificationPublisher = notifications,
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
                activityService = activityService(plans),
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, contactTokens),
            )

        // A push row is only written for someone with a device.
        suspend fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id ->
                    dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 + index * 0.001, 43.65)
                    notifications.registerPushDevice(
                        id,
                        RegisterPushDeviceRequestDto(platform = "android", deviceToken = "fcm-p3b-$id"),
                        dataSource.insertLiveSession(id),
                    )
                }
            }

        // Couple A & B both liked T in one session; resolution delivers both likes and their side effects
        // (Likes You rows, the target's one push) as production does.
        suspend fun resolveSharedLike(
            a: UUID,
            b: UUID,
            target: UUID,
        ): UUID {
            val sessionId = dataSource.p3bSeedSession(a, b, target)
            val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, b, Instant.now())
            assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(outcome)
            MatchSideEffectDelivery(activityService(plans = false), notifications, null, JdbcMatchSideEffectLiveness(dataSource))
                .deliverNow(outcome.sideEffects.orEmpty()) {}
            return sessionId
        }

        suspend fun flirts(
            viewer: UUID,
            plans: Boolean,
        ): List<ActivityEventDto> = activityService(plans).listActivity(viewer, tabText = "flirts").items

        fun matchesBetween(
            one: UUID,
            two: UUID,
        ): Int = dataSource.p3bCount("SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)", one, two, two, one)

        fun togetherRows(
            sessionId: UUID,
            target: UUID,
        ): Int = dataSource.p3bCount("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ? AND target_user_id = ? AND kind = 'together'", sessionId, target)

        fun matchPushesTo(recipient: UUID): Int = dataSource.p3bCount("SELECT COUNT(*) FROM notification_outbox WHERE recipient_user_id = ? AND kind = ?", recipient, NotificationKind.MATCH)

        // ---- R1: the couple's card -----------------------------------------------------------------

        "answering the couple's card matches both in one call, writes the together row, charges one like and pushes each partner once" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = true)

                // R3: on Free (reveal 1) the couple is one row, naming both, with its session.
                val card = flirts(target, plans = true).single()
                assertEquals(setOf(a.toString(), b.toString()), setOf(card.actorUserId, card.pairUserId))
                assertEquals(sessionId.toString(), card.pairSessionId)
                assertEquals(true, card.likeBackAvailable)

                // The target is NOT together-open: answering the card is the consent (R1).
                val response = service.likeBack(target, LikeBackRequestDto(card.actorUserId, pairSessionId = card.pairSessionId))

                assertEquals(setOf(a.toString(), b.toString()), setOfNotNull(response.match?.matchedUserId, response.pairMatch?.matchedUserId))
                assertEquals(1, matchesBetween(target, a))
                assertEquals(1, matchesBetween(target, b))
                assertEquals(1, togetherRows(sessionId, target))
                assertEquals(1, dataSource.likeWindow(target)?.second, "one like for the card, not two")
                assertEquals(49, response.likesRemaining)
                assertEquals(1, matchPushesTo(a))
                assertEquals(1, matchPushesTo(b))
                assertEquals(0, matchPushesTo(target), "the person who answered gets no push")
                // R4: the answered card now reads as matched.
                val after = flirts(target, plans = true).single()
                assertEquals(true, after.matched)
                assertEquals(false, after.likeBackAvailable)
            }
        }

        "a couple's card where one partner is unmatched answers the other only, and says so" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bExec(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                    target,
                    b,
                    target,
                    b,
                    target,
                )

                val response = swipeService(plans = false).likeBack(target, LikeBackRequestDto(b.toString(), pairSessionId = sessionId.toString()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch, "never a false 'A & B'")
                assertEquals(1, matchesBetween(target, a))
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        "a couple's card where one partner is blocked answers the other only" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bExec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), target, b)

                val response = swipeService(plans = false).likeBack(target, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch)
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        // ---- R3: the reveal counts the couple once ---------------------------------------------------

        "a Free member (reveal 1) sees the couple's card whole and can answer either partner" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                resolveSharedLike(a, b, target)
                val service = swipeService(plans = true)

                val rows = flirts(target, plans = true)
                assertEquals(1, rows.size)
                assertNotNull(rows.single().pairDisplayName, "the revealed row carries the couple")
                // An old client answers the card with two individual like-backs: neither is refused as unrevealed.
                assertNotNull(service.likeBack(target, LikeBackRequestDto(a.toString())).match)
                assertNotNull(service.likeBack(target, LikeBackRequestDto(b.toString())).match)
            }
        }

        // ---- R2: liking one partner answers as resolution would ----------------------------------------

        "a together-open member who likes one partner in Swipe matches the couple" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertEquals(b.toString(), response.pairMatch?.matchedUserId)
                assertEquals(1, matchesBetween(target, b))
                assertEquals(1, togetherRows(sessionId, target))
                assertEquals(1, matchPushesTo(a))
                assertEquals(1, matchPushesTo(b))
            }
        }

        "a member who is not together-open and likes one partner in Swipe matches that partner only; the other stays answerable" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch)
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
                // B's like is still live, so the couple's card still offers Like back, and answering it now
                // matches B (A already matched): the couple, so the together row is written.
                val card = flirts(target, plans = false).single()
                assertEquals(true, card.likeBackAvailable)
                assertFalse(card.matched)
                val answered = service.likeBack(target, LikeBackRequestDto(card.actorUserId, pairSessionId = card.pairSessionId))
                assertEquals(setOf(a.toString(), b.toString()), setOfNotNull(answered.match?.matchedUserId, answered.pairMatch?.matchedUserId))
                assertEquals(1, matchesBetween(target, b))
                assertEquals(1, togetherRows(sessionId, target))
                assertEquals(1, matchPushesTo(b))
                assertEquals(1, matchPushesTo(a), "A's match is not announced again")
            }
        }

        // ---- P-5 L9a: partner_visibility decides whether the two count as a pair ----------------------

        "P-5: a together-open member who likes one partner of a couple hiding their partner matches that partner only, with no together row" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                dataSource.p3bSetPartnerVisibility(b, "hidden")
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch, "no mirror: the pair is not shown to the target")
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
                assertEquals(0, matchPushesTo(b))
                // B's like stays answerable, on its own row (no fold either).
                val bRow = flirts(target, plans = false).single { it.actorUserId == b.toString() }
                assertNull(bRow.pairUserId)
                assertEquals(true, bRow.likeBackAvailable)
            }
        }

        "P-5: a pairSessionId cached while the couple was shown is answered as an individual like-back once a partner hides their partner" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                val card = flirts(target, plans = false).single()
                assertEquals(sessionId.toString(), card.pairSessionId, "folded while both show their partner")

                dataSource.p3bSetPartnerVisibility(a, "hidden")
                val response = swipeService(plans = false).likeBack(target, LikeBackRequestDto(card.actorUserId, pairSessionId = card.pairSessionId))

                val other = if (card.actorUserId == a.toString()) b else a
                assertEquals(card.actorUserId, response.match?.matchedUserId, "the card's own person is answered")
                assertNull(response.pairMatch, "never the couple: no pair like-back and no R2 mirror")
                assertEquals(0, matchesBetween(target, other))
                assertEquals(0, togetherRows(sessionId, target))
                assertEquals(0, matchPushesTo(other))
            }
        }

        "an old client's two individual like-backs on a together-open member charge one like and announce each match once" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                val service = swipeService(plans = true)

                val first = service.likeBack(target, LikeBackRequestDto(a.toString()))
                assertEquals(b.toString(), first.pairMatch?.matchedUserId, "R2: the first call matched the couple")
                val second = service.likeBack(target, LikeBackRequestDto(b.toString()))

                assertEquals(b.toString(), second.match?.matchedUserId)
                assertEquals(1, dataSource.likeWindow(target)?.second, "the second call finds B matched and counts nothing")
                assertEquals(1, matchPushesTo(a))
                assertEquals(1, matchPushesTo(b))
            }
        }

        // ---- R4 / R5: the Travel tail ------------------------------------------------------------------

        "a like past its Travel tail is not offered and its like-back is refused" {
            runBlocking {
                val (liker, viewer) = seed("Lea", "Vic")
                val trip = dataSource.p3bExpiredTrip(liker)
                dataSource.p3bExec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, travel_location_id) VALUES (?, ?, ?, 'like', ?)",
                    UUID.randomUUID(),
                    liker,
                    viewer,
                    trip,
                )
                activityService(plans = false).recordSwipeInterest(liker, viewer, "swipe_like")

                val row = flirts(viewer, plans = false).single()
                assertEquals(false, row.likeBackAvailable)
                assertFalse(row.matched)
                val refused = assertFailsWith<SwipeException> { swipeService(plans = false).likeBack(viewer, LikeBackRequestDto(liker.toString())) }
                assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
            }
        }

        "R5: at resolution, the target's like past its Travel tail does not make a match" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                dataSource.p3bSetTogetherEnabled(target)
                val trip = dataSource.p3bExpiredTrip(target)
                dataSource.p3bExec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, travel_location_id) VALUES (?, ?, ?, 'like', ?)",
                    UUID.randomUUID(),
                    target,
                    a,
                    trip,
                )

                val sessionId = resolveSharedLike(a, b, target)

                assertEquals(0, matchesBetween(target, a))
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        // ---- R6: the profile's own Like back -------------------------------------------------------------

        "the profile offers Like back only for a like the viewer's Likes You reveals" {
            runBlocking {
                val (older, newer, stranger, viewer) = seed("Olive", "Nina", "Sid", "Vic")
                val service = swipeService(plans = true)
                service.submitAction(older, service.dealtRequest(older, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                service.submitAction(newer, service.dealtRequest(newer, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                val lookup =
                    JdbcLikeBackOfferLookup(
                        dataSource = dataSource,
                        activityService = activityService(plans = true),
                        subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
                    )

                assertTrue(lookup.likeBackOffered(viewer, newer), "Free reveals the newest like")
                assertFalse(lookup.likeBackOffered(viewer, older), "not revealed on Free")
                assertFalse(lookup.likeBackOffered(viewer, stranger), "never liked the viewer")
                service.likeBack(viewer, LikeBackRequestDto(newer.toString()))
                assertFalse(lookup.likeBackOffered(viewer, newer), "already matched")
            }
        }

        // AC-2 (A2): dismissing the revealed like keeps its slot, so it never walks the reveal to the next liker.
        "after a Free member dismisses the revealed like, the next liker is neither offered nor answerable" {
            runBlocking {
                val (older, newer, viewer) = seed("Olive", "Nina", "Vic")
                val service = swipeService(plans = true)
                service.submitAction(older, service.dealtRequest(older, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                service.submitAction(newer, service.dealtRequest(newer, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                val activity = activityService(plans = true)
                val revealed = flirts(viewer, plans = true).single()
                assertEquals(newer.toString(), revealed.actorUserId)

                activity.dismissActivityEvent(viewer, UUID.fromString(revealed.eventId))
                val lookup =
                    JdbcLikeBackOfferLookup(
                        dataSource = dataSource,
                        activityService = activity,
                        subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
                    )

                assertTrue(flirts(viewer, plans = true).isEmpty(), "the dismissed like still holds Free's one reveal")
                assertFalse(lookup.likeBackOffered(viewer, older), "the older liker stays hidden")
                val refused = assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(older.toString())) }
                assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
                assertEquals(0, matchesBetween(viewer, older))
            }
        }

        "the profile's Like back offer does the same feed work whether or not the person liked the viewer" {
            runBlocking {
                val (older, newer, stranger, viewer) = seed("Olive", "Nina", "Sid", "Vic")
                val service = swipeService(plans = true)
                service.submitAction(older, service.dealtRequest(older, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                service.submitAction(newer, service.dealtRequest(newer, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                val inner = JdbcActivityRepository(dataSource, contactBlockTokens = contactTokens)
                val feedReads = AtomicInteger(0)
                val counting =
                    object : ActivityRepository by inner {
                        override suspend fun listActivity(query: ActivityFeedQuery): List<ActivityEventRecord> {
                            feedReads.incrementAndGet()
                            return inner.listActivity(query)
                        }
                    }
                val subscriptions = SubscriptionService(JdbcSubscriptionRepository(dataSource))
                val lookup =
                    JdbcLikeBackOfferLookup(
                        dataSource = dataSource,
                        activityService = ActivityService(counting, subscriptionService = subscriptions),
                        subscriptionService = subscriptions,
                    )

                suspend fun readsFor(liker: UUID): Pair<Boolean, Int> {
                    feedReads.set(0)
                    val offered = lookup.likeBackOffered(viewer, liker)
                    return offered to feedReads.get()
                }

                val (strangerOffered, strangerReads) = readsFor(stranger)
                val (hiddenOffered, hiddenReads) = readsFor(older)
                val (revealedOffered, revealedReads) = readsFor(newer)

                assertFalse(strangerOffered)
                assertFalse(hiddenOffered)
                assertTrue(revealedOffered)
                assertTrue(strangerReads > 0, "a capped viewer's reveal set is read even when nobody liked them")
                assertEquals(strangerReads, hiddenReads, "a hidden liker costs what a stranger costs")
                assertEquals(strangerReads, revealedReads, "a revealed liker costs what a stranger costs")
            }
        }

        // ---- R1: forged or foreign sessions ---------------------------------------------------------------

        "a forged or foreign pairSessionId is refused with the same answer, and nothing is written" {
            runBlocking {
                val (a, b, target, other, stranger) = seed("Ava", "Ben", "Tess", "Otto", "Sid")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = false)

                val refusals =
                    listOf(
                        // The viewer is one of the session's participants.
                        a to LikeBackRequestDto(b.toString(), pairSessionId = sessionId.toString()),
                        // The card's person is not in that session.
                        target to LikeBackRequestDto(stranger.toString(), pairSessionId = sessionId.toString()),
                        // A real session, but its likes went to someone else.
                        other to LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()),
                        // No such session.
                        target to LikeBackRequestDto(a.toString(), pairSessionId = UUID.randomUUID().toString()),
                        // Not a session id at all.
                        target to LikeBackRequestDto(a.toString(), pairSessionId = "not-a-uuid"),
                    ).map { (viewer, request) -> assertFailsWith<SwipeException> { service.likeBack(viewer, request) }.code }

                assertEquals(List(refusals.size) { "LIKE_BACK_NOT_AVAILABLE" }, refusals)
                assertEquals(0, matchesBetween(other, a))
                assertEquals(0, matchesBetween(target, a))
                assertEquals(0, matchesBetween(target, stranger))
                assertEquals(0, dataSource.p3bCount("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id IN (?, ?)", other, target))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        "a Free member whose Likes You does not reveal the couple's card is refused and pays nothing" {
            runBlocking {
                val (a, b, target, newer) = seed("Ava", "Ben", "Tess", "Nina")
                val sessionId = resolveSharedLike(a, b, target)
                // A newer like takes the one Free reveal.
                val service = swipeService(plans = true)
                service.submitAction(newer, service.dealtRequest(newer, target, SwipeAction.LIKE, UUID.randomUUID()))
                assertEquals(newer.toString(), flirts(target, plans = true).single().actorUserId)

                val refused =
                    assertFailsWith<SwipeException> {
                        service.likeBack(target, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))
                    }

                assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
                assertEquals(0, matchesBetween(target, a))
                assertEquals(0, matchesBetween(target, b))
                assertNull(dataSource.likeWindow(target), "nothing counted")
            }
        }

        "the like cap reached inside the couple's transaction rolls everything back" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                // The window filled between the service's pre-check and the transaction.
                dataSource.p3bExec("INSERT INTO swipe_like_windows (user_id, window_started_at, used) VALUES (?, now(), 1)", target)

                val result =
                    JdbcSwipeRepository(dataSource).pairLikeBack(
                        viewerUserId = target,
                        sessionId = sessionId,
                        partnerUserIds = listOf(a, b),
                        travelLocationId = null,
                        likeCap = SwipeLikeCap(limit = 1, window = Duration.ofHours(24)),
                        now = Instant.now(),
                    )

                assertNotNull(result)
                assertTrue(result.likeCapReached)
                assertTrue(result.matches.isEmpty())
                assertEquals(0, matchesBetween(target, a))
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
                assertEquals(0, dataSource.p3bCount("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ?", target))
                assertEquals(1, dataSource.likeWindow(target)?.second, "the window is as it was")
            }
        }

        "answering the couple's card charges nothing when no answerable partner is new" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = true)
                // The target (not together-open) answers A alone: one like, A matched.
                assertEquals(a.toString(), service.likeBack(target, LikeBackRequestDto(a.toString())).match?.matchedUserId)
                assertEquals(1, dataSource.likeWindow(target)?.second)
                // B's like then lapses.
                dataSource.p3bExec("UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ? AND target_user_id = ?", b, target)

                val response = service.likeBack(target, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch)
                assertEquals(1, dataSource.likeWindow(target)?.second, "nothing new matched, so nothing charged")
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        "answering the couple's card replaces the member's earlier pass on a partner" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = false)
                service.submitAction(target, service.dealtRequest(target, a, SwipeAction.PASS, UUID.randomUUID()))

                val response = service.likeBack(target, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))

                assertEquals(setOf(a.toString(), b.toString()), setOfNotNull(response.match?.matchedUserId, response.pairMatch?.matchedUserId))
                assertEquals(1, matchesBetween(target, a))
                assertEquals(1, togetherRows(sessionId, target))
                assertEquals(
                    0,
                    dataSource.p3bCount("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND action = 'pass' AND rewound_at IS NULL", target, a),
                )
                assertEquals(
                    1,
                    dataSource.p3bCount(
                        "SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND action = 'pass' AND retired_reason = 'replaced_by_like_back'",
                        target,
                        a,
                    ),
                )
            }
        }

        "two overlapping answers to the couple's card charge one like and make each match and the together row once" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val service = swipeService(plans = true)
                val request = LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString())

                val results =
                    coroutineScope {
                        (1..2).map { async(Dispatchers.IO) { runCatching { service.likeBack(target, request) } } }.awaitAll()
                    }

                assertTrue(results.any { it.isSuccess }, "at least one answer lands: ${results.mapNotNull { it.exceptionOrNull()?.message }}")
                assertEquals(1, dataSource.likeWindow(target)?.second, "one like for the card")
                assertEquals(1, matchesBetween(target, a))
                assertEquals(1, matchesBetween(target, b))
                assertEquals(1, togetherRows(sessionId, target))
                assertEquals(2, dataSource.p3bCount("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ? AND action = 'like' AND rewound_at IS NULL", target), "one like per partner")
                assertEquals(1, matchPushesTo(a))
                assertEquals(1, matchPushesTo(b))
            }
        }

        // ---- R2: when the other partner is not matched ---------------------------------------------------

        "R2 skips the other partner the member has a live Swipe pass on" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                val service = swipeService(plans = false)
                service.submitAction(target, service.dealtRequest(target, b, SwipeAction.PASS, UUID.randomUUID()))

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch)
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        listOf("the member hides from them", "they hide from the member").forEach { direction ->
            "R2 skips the other partner when $direction (Hide from people you know)" {
                runBlocking {
                    val (a, b, target) = seed("Ava", "Ben", "Tess")
                    val sessionId = resolveSharedLike(a, b, target)
                    dataSource.p3bSetTogetherEnabled(target)
                    // Seeded after resolution: a delivered like can exempt a pair from an earlier rule.
                    if (direction == "the member hides from them") {
                        dataSource.p3bContactBlock(blocker = target, hiddenFromToken = contactTokens.targetToken(b))
                    } else {
                        dataSource.p3bContactBlock(blocker = b, hiddenFromToken = contactTokens.targetToken(target))
                    }
                    val service = swipeService(plans = false)

                    val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                    assertEquals(a.toString(), response.match?.matchedUserId)
                    assertNull(response.pairMatch)
                    assertEquals(0, matchesBetween(target, b))
                    assertEquals(0, togetherRows(sessionId, target))
                    assertEquals(0, matchPushesTo(b))
                }
            }
        }

        listOf("reported", "hid").forEach { act ->
            "R2 skips the other partner who $act the member" {
                runBlocking {
                    val (a, b, target) = seed("Ava", "Ben", "Tess")
                    val sessionId = resolveSharedLike(a, b, target)
                    dataSource.p3bSetTogetherEnabled(target)
                    if (act == "reported") dataSource.p3bReport(reporter = b, reported = target) else dataSource.p3bHide(hider = b, hidden = target)
                    val service = swipeService(plans = false)

                    val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                    assertEquals(a.toString(), response.match?.matchedUserId)
                    assertNull(response.pairMatch)
                    assertEquals(0, matchesBetween(target, b))
                    assertEquals(0, togetherRows(sessionId, target))
                }
            }
        }

        // ---- L2: one answerable rule for the feed, the profile and every like-back ------------------------

        listOf("the member hid them", "they reported the member").forEach { case ->
            "an individual like-back is refused, and not offered, when $case" {
                runBlocking {
                    val (liker, viewer) = seed("Lea", "Vic")
                    val service = swipeService(plans = false)
                    service.submitAction(liker, service.dealtRequest(liker, viewer, SwipeAction.LIKE, UUID.randomUUID()))
                    if (case == "the member hid them") dataSource.p3bHide(hider = viewer, hidden = liker) else dataSource.p3bReport(reporter = liker, reported = viewer)
                    val lookup = JdbcLikeBackOfferLookup(dataSource = dataSource, activityService = activityService(plans = false), subscriptionService = null)

                    assertFalse(lookup.likeBackOffered(viewer, liker))
                    assertTrue(flirts(viewer, plans = false).none { it.actorUserId == liker.toString() && it.likeBackAvailable == true })
                    val refused = assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(liker.toString())) }
                    assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
                    assertEquals(0, matchesBetween(viewer, liker))
                }
            }
        }

        // ---- L4: an unlinked couple ----------------------------------------------------------------------

        "after the couple unlinks, answering their card makes ordinary matches without the together row" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bUnlink(a, b)

                val response = swipeService(plans = false).likeBack(target, LikeBackRequestDto(a.toString(), pairSessionId = sessionId.toString()))

                assertEquals(setOf(a.toString(), b.toString()), setOfNotNull(response.match?.matchedUserId, response.pairMatch?.matchedUserId))
                assertEquals(1, matchesBetween(target, a))
                assertEquals(1, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        "after the couple unlinks, R2 still matches the other partner but writes no together row" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p3bSetTogetherEnabled(target)
                dataSource.p3bUnlink(a, b)
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertEquals(b.toString(), response.pairMatch?.matchedUserId)
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        // ---- R3: paging the feed -------------------------------------------------------------------------

        "paging folds a couple across an interleaved row, never exceeds the limit, and never skips or repeats a row" {
            runBlocking {
                val (a, b, other, older, target) = seed("Ava", "Ben", "Kai", "Olive", "Tess")
                val session = UUID.randomUUID().toString()
                // Newest first: A (couple), Kai, B (couple), Olive.
                dataSource.p3bLikeEvent(target, a, minutesAgo = 1, pair = b, session = session)
                dataSource.p3bLikeEvent(target, other, minutesAgo = 2)
                dataSource.p3bLikeEvent(target, b, minutesAgo = 3, pair = a, session = session)
                dataSource.p3bLikeEvent(target, older, minutesAgo = 4)
                val activity = activityService(plans = false)

                for (limit in 1..3) {
                    val pages = mutableListOf<List<ActivityEventDto>>()
                    var cursor: String? = null
                    do {
                        val page = activity.listActivity(target, limit = limit, tabText = "flirts", cursorText = cursor)
                        assertTrue(page.items.size <= limit, "limit $limit: a page of ${page.items.size}")
                        pages += page.items
                        cursor = page.nextCursor
                    } while (cursor != null && pages.size < 10)
                    val rows = pages.flatten()

                    assertEquals(listOf(a.toString(), other.toString(), older.toString()), rows.map { it.actorUserId }, "limit $limit")
                    assertEquals(b.toString(), rows.first().pairUserId, "limit $limit: the couple is one row")
                }
            }
        }

        "a shrinking page size never ends the feed early on folded couple partners carried by the cursor" {
            runBlocking {
                val (a1, a2, a3, x, target) = seed("Ana", "Ari", "Asa", "Xen", "Tom")
                val (b1, b2, b3, k) = seed("Bea", "Bo", "Bri", "Kit")
                // Newest first: three couple cards' first likes, X, their partners' likes, then K.
                val couples = listOf(a1 to b1, a2 to b2, a3 to b3)
                val sessions = couples.map { UUID.randomUUID().toString() }
                couples.forEachIndexed { i, (a, b) ->
                    dataSource.p3bLikeEvent(target, a, minutesAgo = 1 + i, pair = b, session = sessions[i])
                }
                dataSource.p3bLikeEvent(target, x, minutesAgo = 4)
                couples.forEachIndexed { i, (a, b) ->
                    dataSource.p3bLikeEvent(target, b, minutesAgo = 5 + i, pair = a, session = sessions[i])
                }
                dataSource.p3bLikeEvent(target, k, minutesAgo = 8)
                val activity = activityService(plans = false)

                // The page size shrinks between pages, as a capped plan's remaining reveal makes it do.
                val limits = listOf(3, 1, 1, 1, 1, 1)
                val rows = mutableListOf<ActivityEventDto>()
                var cursor: String? = null
                for (limit in limits) {
                    val page = activity.listActivity(target, limit = limit, tabText = "flirts", cursorText = cursor)
                    rows += page.items
                    cursor = page.nextCursor ?: break
                }

                assertEquals(
                    listOf(a1, a2, a3, x, k).map { it.toString() },
                    rows.map { it.actorUserId },
                    "every row is served once, K included",
                )
            }
        }
    })

/** An active Psync session of [a] and [b] (linked) over one card, [target], liked by both. */
private fun DataSource.p3bSeedSession(
    a: UUID,
    b: UUID,
    target: UUID,
): UUID {
    p3bExec(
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
    val linkId = p3bUuid("SELECT id FROM user_profile_links WHERE user_id = ? AND linked_user_id = ?", a, b)
    val sessionId = UUID.randomUUID()
    p3bExec(
        "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
            "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
        sessionId,
        linkId,
        a,
    )
    p3bExec(
        "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
            "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
        sessionId,
        a,
        sessionId,
        b,
    )
    p3bExec(
        "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
            "VALUES (?, ?, 0, ?, 'card-token-hash', '{}'::jsonb)",
        UUID.randomUUID(),
        sessionId,
        target,
    )
    for (liker in listOf(a, b)) {
        p3bExec(
            "INSERT INTO psync_session_actions (id, session_id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?, 'like')",
            UUID.randomUUID(),
            sessionId,
            liker,
            target,
        )
    }
    return sessionId
}

/** A Travel trip of [userId] that ended 25 hours ago: a like sent on it is past its 24-hour tail. */
private fun DataSource.p3bExpiredTrip(userId: UUID): UUID {
    val id = UUID.randomUUID()
    p3bExec(
        """
        INSERT INTO travel_locations (id, user_id, city, geom, active_from, active_until, status)
        VALUES (?, ?, 'Las Vegas', ST_GeogFromText('POINT(-115.17 36.11)'), now() - interval '3 days', now() - interval '25 hours', 'expired')
        """.trimIndent(),
        id,
        userId,
    )
    return id
}

private fun DataSource.p3bSetTogetherEnabled(userId: UUID) =
    p3bExec(
        """
        INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true)
        ON CONFLICT (user_id) DO UPDATE SET together_enabled = true
        """.trimIndent(),
        userId,
    )

/** P-5 L9a: [userId]'s partner_visibility ('public', 'verified_only', 'matches_only' or 'hidden'). */
private fun DataSource.p3bSetPartnerVisibility(
    userId: UUID,
    visibility: String,
) = p3bExec(
    """
    INSERT INTO discovery_settings (user_id, partner_visibility) VALUES (?, ?)
    ON CONFLICT (user_id) DO UPDATE SET partner_visibility = EXCLUDED.partner_visibility
    """.trimIndent(),
    userId,
    visibility,
)

/** "Hide from people you know": [blocker] hides from the member whose target token is [hiddenFromToken]. */
private fun DataSource.p3bContactBlock(
    blocker: UUID,
    hiddenFromToken: String,
) = p3bExec(
    "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
    UUID.randomUUID(),
    blocker,
    "email-token-${UUID.randomUUID()}",
    hiddenFromToken,
)

private fun DataSource.p3bReport(
    reporter: UUID,
    reported: UUID,
) = p3bExec(
    "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, category, status) VALUES (?, ?, ?, 'profile', 'spam_or_fake_profile', 'open')",
    UUID.randomUUID(),
    reporter,
    reported,
)

private fun DataSource.p3bHide(
    hider: UUID,
    hidden: UUID,
) = p3bExec("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), hider, hidden)

/** The couple unlinks, as ProfileLink unlink writes it (both rows). */
private fun DataSource.p3bUnlink(
    a: UUID,
    b: UUID,
) = p3bExec(
    "UPDATE user_profile_links SET status = 'unlinked', unlinked_at = now() WHERE (user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?)",
    a,
    b,
    b,
    a,
)

/** A Likes You row from [actor] to [recipient] at an explicit time; with [pair], one half of a couple's card. */
private fun DataSource.p3bLikeEvent(
    recipient: UUID,
    actor: UUID,
    minutesAgo: Int,
    pair: UUID? = null,
    session: String? = null,
) = p3bExec(
    "INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type, metadata, first_occurred_at, last_counted_at, occurred_at) " +
        "VALUES (?, ?, ?, 'swipe_like', " +
        "CASE WHEN ?::text = '' THEN '{}'::jsonb ELSE jsonb_build_object('pairUserId', ?::text, 'pairSessionId', ?::text) END, " +
        "now() - make_interval(mins => ?), now() - make_interval(mins => ?), now() - make_interval(mins => ?))",
    UUID.randomUUID(),
    recipient,
    actor,
    pair?.toString().orEmpty(),
    pair?.toString().orEmpty(),
    session.orEmpty(),
    minutesAgo,
    minutesAgo,
    minutesAgo,
)

private fun DataSource.p3bExec(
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

private fun DataSource.p3bCount(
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

private fun DataSource.p3bUuid(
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
