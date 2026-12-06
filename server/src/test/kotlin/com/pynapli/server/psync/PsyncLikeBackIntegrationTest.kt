package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.JdbcLikeBackOfferLookup
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.SwipeException
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.swipe.dealtRequest
import com.pynapli.server.swipe.likeWindow
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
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

        fun activityService(plans: Boolean) =
            ActivityService(
                JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
            )

        // plans = true: the real plans (no subscription row: Free, like cap 50, Likes You reveal 1).
        // plans = false: nothing metered and every liker revealed.
        fun swipeService(plans: Boolean = true) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                notificationPublisher = notifications,
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
                activityService = activityService(plans),
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
            )

        // A push row is only written for someone with a device.
        suspend fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id ->
                    dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 + index * 0.001, 43.65)
                    notifications.registerPushDevice(id, RegisterPushDeviceRequestDto(platform = "android", deviceToken = "fcm-p3b-$id"))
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

        fun matchPushesTo(recipient: UUID): Int =
            dataSource.p3bCount("SELECT COUNT(*) FROM notification_outbox WHERE recipient_user_id = ? AND kind = ?", recipient, NotificationKind.MATCH)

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
