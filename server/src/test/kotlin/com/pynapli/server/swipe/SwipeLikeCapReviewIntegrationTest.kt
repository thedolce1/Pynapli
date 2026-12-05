package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.psync.JdbcPsyncSessionRepository
import com.pynapli.server.psync.PsyncSessionRepository.CompleteOutcome
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-6a review: like-backs are plain likes (counted on Free, refused at 0 whatever the target did, and
 * only toward a liker the viewer's Likes You reveals); a Psync like one partner sent alone is counted from
 * that partner's own window at resolution and not delivered at 0, while the couple's together likes are
 * never counted; the 12-hour window ends exactly at its 12th hour.
 */
class SwipeLikeCapReviewIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource
        val freeCap = SwipeLikeCap(EntitlementPolicy.FREE_SWIPE_LIKE_LIMIT, EntitlementPolicy.SWIPE_LIKE_WINDOW)

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // Activity wired, so likes write Likes You rows and the like-back reveal rule has a feed to read.
        fun swipeService(clock: Clock = Clock.systemUTC()) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
                activityService =
                    ActivityService(
                        JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                        subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
                    ),
                clock = clock,
            )

        fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, name, 34 + index, -79.38 + index * 0.001, 43.65) }
            }

        suspend fun SwipeService.like(
            actor: UUID,
            target: UUID,
        ) = submitAction(actor, dealtRequest(actor, target, SwipeAction.LIKE, UUID.randomUUID()))

        // --- Like-back ------------------------------------------------------------------------------

        "a like-back at 0 answers OUT_OF_LIKES whether or not the target liked the viewer" {
            runBlocking {
                val service = swipeService()
                val (viewer, liker, stranger) = seed("Viewer", "Liker", "Stranger")
                service.like(liker, viewer)
                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(viewer, startedAt, used = 50)

                for (target in listOf(liker, stranger)) {
                    val refused = assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(target.toString())) }
                    assertEquals("OUT_OF_LIKES", refused.code, "toward $target")
                    assertEquals(startedAt.plus(Duration.ofHours(12)).toString(), refused.details["likesResetAt"])
                }
                assertEquals(0, dataSource.liveActionCount(viewer, liker))
                assertEquals(startedAt to 50, dataSource.likeWindow(viewer))
            }
        }

        "a Free like-back counts as a like, and its repeat counts nothing" {
            runBlocking {
                val service = swipeService()
                val (viewer, liker) = seed("Viewer", "Liker")
                service.like(liker, viewer)

                val response = service.likeBack(viewer, LikeBackRequestDto(liker.toString()))

                assertNotNull(response.match)
                assertEquals(49, response.likesRemaining)
                assertEquals(1, dataSource.likeWindow(viewer)?.second)
                service.likeBack(viewer, LikeBackRequestDto(liker.toString()))
                assertEquals(1, dataSource.likeWindow(viewer)?.second, "the like already stands")
            }
        }

        "a like-back with nothing to like back costs nothing" {
            runBlocking {
                val service = swipeService()
                val (viewer, stranger) = seed("Viewer", "Stranger")

                val error = assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(stranger.toString())) }

                assertEquals("LIKE_BACK_NOT_AVAILABLE", error.code)
                assertNull(dataSource.likeWindow(viewer))
            }
        }

        "Free can like back only the liker its Likes You reveals" {
            runBlocking {
                val service = swipeService()
                val (viewer, older, newer) = seed("Viewer", "Older", "Newer")
                service.like(older, viewer)
                service.like(newer, viewer)

                // Free reveals one row: the newest. The older liker answers as if they never liked.
                val hidden = assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(older.toString())) }
                assertEquals("LIKE_BACK_NOT_AVAILABLE", hidden.code)
                assertEquals(0, dataSource.liveActionCount(viewer, older))
                assertNull(dataSource.likeWindow(viewer), "a refused like-back costs nothing")

                assertNotNull(service.likeBack(viewer, LikeBackRequestDto(newer.toString())).match)
            }
        }

        "Select can like back every liker" {
            runBlocking {
                val service = swipeService()
                val (viewer, older, newer) = seed("Viewer", "Older", "Newer")
                service.like(older, viewer)
                service.like(newer, viewer)
                dataSource.insertPlan(viewer, SubscriptionTier.SELECT)

                assertNotNull(swipeService().likeBack(viewer, LikeBackRequestDto(older.toString())).match)
            }
        }

        // --- The window boundary --------------------------------------------------------------------

        "the window is used up until exactly 12 hours after its first like, and then starts again" {
            runBlocking {
                val (viewer, first, second) = seed("Viewer", "First", "Second")
                val startedAt = Instant.now().minus(Duration.ofHours(13)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(viewer, startedAt, used = 50)
                val resetAt = startedAt.plus(Duration.ofHours(12))

                val justBefore = swipeService(Clock.fixed(resetAt.minusMillis(1), ZoneOffset.UTC))
                val refused = assertFailsWith<SwipeException> { justBefore.like(viewer, first) }
                assertEquals("OUT_OF_LIKES", refused.code)
                assertEquals(resetAt.toString(), refused.details["likesResetAt"])

                val atReset = swipeService(Clock.fixed(resetAt, ZoneOffset.UTC))
                val response = atReset.like(viewer, second)
                assertTrue(response.recorded)
                assertEquals(49, response.likesRemaining)
                assertEquals(resetAt to 1, dataSource.likeWindow(viewer), "the next window starts at this like")
            }
        }

        // --- Psync ----------------------------------------------------------------------------------

        "a Psync like one partner sent alone is counted from their own window" {
            runBlocking {
                val (member, partner, target) = seed("Member", "Partner", "Target")
                val sessionId = dataSource.seedPsyncSession(member, partner, target, likers = listOf(member))
                dataSource.setLikeWindow(member, Instant.now().minus(Duration.ofHours(1)), used = 10)

                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, partner, Instant.now(), likeCapFor = { freeCap })

                assertIs<CompleteOutcome.Completed>(outcome)
                assertEquals(listOf(member), outcome.deliveredLikes.map { it.actorUserId })
                assertEquals(1, dataSource.liveActionCount(member, target))
                assertEquals(11, dataSource.likeWindow(member)?.second)
            }
        }

        "a lone Psync like at 0 is not delivered: no like, no Likes You row, no push" {
            runBlocking {
                val (member, partner, target) = seed("Member", "Partner", "Target")
                val sessionId = dataSource.seedPsyncSession(member, partner, target, likers = listOf(member))
                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(member, startedAt, used = 50)

                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, partner, Instant.now(), likeCapFor = { freeCap })

                assertIs<CompleteOutcome.Completed>(outcome)
                assertTrue(outcome.deliveredLikes.isEmpty())
                assertTrue(outcome.sideEffects.orEmpty().isEmpty(), "no Likes You row and no push to deliver")
                assertEquals(0, dataSource.liveActionCount(member, target))
                assertEquals(startedAt to 50, dataSource.likeWindow(member))
            }
        }

        "likes a Psync couple sends together are never counted, even at 0" {
            runBlocking {
                val (member, partner, target) = seed("Member", "Partner", "Target")
                val sessionId = dataSource.seedPsyncSession(member, partner, target, likers = listOf(member, partner))
                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(member, startedAt, used = 50)

                val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, partner, Instant.now(), likeCapFor = { freeCap })

                assertIs<CompleteOutcome.Completed>(outcome)
                assertEquals(setOf(member, partner), outcome.deliveredLikes.map { it.actorUserId }.toSet())
                assertEquals(1, dataSource.liveActionCount(member, target))
                assertEquals(startedAt to 50, dataSource.likeWindow(member))
                assertNull(dataSource.likeWindow(partner))
            }
        }
    })

/** An active Psync session of [member] and [partner] over one card ([target]), liked by [likers]. */
private fun DataSource.seedPsyncSession(
    member: UUID,
    partner: UUID,
    target: UUID,
    likers: List<UUID>,
): UUID {
    val linkId = UUID.randomUUID()
    runSqlS6a(
        "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
        linkId,
        member,
        partner,
    )
    val sessionId = UUID.randomUUID()
    runSqlS6a(
        "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
            "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
        sessionId,
        linkId,
        member,
    )
    runSqlS6a(
        "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
            "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
        sessionId,
        member,
        sessionId,
        partner,
    )
    runSqlS6a(
        "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
            "VALUES (?, ?, 0, ?, 'card-token-hash', '{}'::jsonb)",
        UUID.randomUUID(),
        sessionId,
        target,
    )
    for (liker in likers) {
        runSqlS6a(
            "INSERT INTO psync_session_actions (id, session_id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?, 'like')",
            UUID.randomUUID(),
            sessionId,
            liker,
            target,
        )
    }
    return sessionId
}

private fun DataSource.runSqlS6a(
    sql: String,
    vararg args: Any,
) {
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            args.forEachIndexed { index, value -> s.setObject(index + 1, value) }
            s.executeUpdate()
        }
    }
}
