package com.pynapli.server.swipe

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.raceTogether
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-6a, the Free like cap (founder 2026-12-04): 50 Swipe likes per 12 hours, the window starting at the
 * first counted like. Only an accepted plain like counts; Social and Select are unlimited; rewind refunds
 * nothing; two likes racing at 49 let exactly one through. Founder rule 2026-12-04: no answer ever says
 * when the likes refill (no reset time in the deck, the swipe answer, the like-back or the refusal).
 */
class SwipeLikeCapIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // A fresh SubscriptionService each time: its entitlement cache must not outlive a plan change.
        fun swipeService() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
            )

        // A viewer and [count] people next to them, at their own spot so earlier seeds never show up.
        fun seed(
            count: Int,
            spot: Int = 0,
        ): Pair<UUID, List<UUID>> {
            val viewer = UUID.randomUUID()
            val longitude = -150.0 + spot * 2.0
            dataSource.insertDiscoverableUser(viewer, "Viewer", 35, longitude, 43.65)
            val targets =
                (1..count).map { index ->
                    UUID.randomUUID().also { target ->
                        dataSource.insertDiscoverableUser(target, "Target$index", 34, longitude + index * 0.001, 43.651)
                    }
                }
            return viewer to targets
        }

        "the 50th like of a window lands and the 51st is refused, without a reset time" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(2)
                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(viewer, startedAt, used = 49)

                val fiftieth = service.submitAction(viewer, service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID()))
                assertTrue(fiftieth.recorded)
                assertEquals(0, fiftieth.likesRemaining)
                assertSaysNoRefillTime(fiftieth)

                val refused =
                    assertFailsWith<SwipeException> {
                        service.submitAction(viewer, service.dealtRequest(viewer, targets[1], SwipeAction.LIKE, UUID.randomUUID()))
                    }
                assertEquals("OUT_OF_LIKES", refused.code)
                assertEquals("OUT_OF_LIKES", refused.message, "the refusal carries its code and nothing else")
                assertEquals(0, dataSource.liveActionCount(viewer, targets[1]))
                assertEquals(startedAt to 50, dataSource.likeWindow(viewer))
            }
        }

        "the first like starts the window and the deck says what is left" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(2)

                val fresh = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                assertEquals(50, fresh.likesRemaining)
                assertNull(dataSource.likeWindow(viewer), "no window runs before the first like")
                assertSaysNoRefillTime(fresh)

                val before = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                val response = service.submitAction(viewer, service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID()))
                assertEquals(49, response.likesRemaining)
                assertSaysNoRefillTime(response)
                // The window is kept on the server only.
                val (startedAt, used) = assertNotNull(dataSource.likeWindow(viewer))
                assertEquals(1, used)
                assertTrue(!startedAt.isBefore(before) && !startedAt.isAfter(Instant.now()))

                val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                assertEquals(49, deck.likesRemaining)
                assertSaysNoRefillTime(deck)
            }
        }

        "a window past its 12 hours resets on the next like" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(1)
                dataSource.setLikeWindow(viewer, Instant.now().minus(Duration.ofHours(13)), used = 50)

                assertEquals(50, service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5)).likesRemaining)
                val response = service.submitAction(viewer, service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID()))

                assertTrue(response.recorded)
                assertEquals(49, response.likesRemaining)
                val (startedAt, used) = assertNotNull(dataSource.likeWindow(viewer))
                assertEquals(1, used)
                assertTrue(startedAt.isAfter(Instant.now().minus(Duration.ofMinutes(1))), "the new window starts at this like")
            }
        }

        "Social and Select like without a cap, and their deck and answers carry no allowance" {
            runBlocking {
                for ((spot, tier) in listOf(SubscriptionTier.SOCIAL, SubscriptionTier.SELECT).withIndex()) {
                    val (viewer, targets) = seed(1, spot = spot)
                    dataSource.insertPlan(viewer, tier)
                    // Even a used-up window left over from Free does not hold a paid member back.
                    dataSource.setLikeWindow(viewer, Instant.now().minus(Duration.ofHours(1)), used = 50)
                    val service = swipeService()

                    val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                    assertNull(deck.likesRemaining)
                    val request = service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID())
                    val response = service.submitAction(viewer, request)
                    assertTrue(response.recorded, "$tier likes without a cap")
                    assertNull(response.likesRemaining)
                }
            }
        }

        "passes and Pineapple Likes never count and still go through at 0" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(3)
                dataSource.grantInventory(viewer, "pineapple_like", 1)

                val pass0 = service.dealtRequest(viewer, targets[0], SwipeAction.PASS, UUID.randomUUID())
                assertTrue(service.submitAction(viewer, pass0).recorded)
                val pineapple = service.dealtRequest(viewer, targets[1], SwipeAction.PINEAPPLE_LIKE, UUID.randomUUID())
                assertTrue(service.submitAction(viewer, pineapple).recorded)
                assertNull(dataSource.likeWindow(viewer), "neither starts a window")

                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(viewer, startedAt, used = 50)
                dataSource.grantInventory(viewer, "pineapple_like", 1)
                val pass = service.submitAction(viewer, service.dealtRequest(viewer, targets[2], SwipeAction.PASS, UUID.randomUUID()))
                assertTrue(pass.recorded)
                assertEquals(0, pass.likesRemaining)
                assertEquals(startedAt to 50, dataSource.likeWindow(viewer))
            }
        }

        "a like the server refuses for its target costs nothing" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(1)
                val startedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)
                dataSource.setLikeWindow(viewer, startedAt, used = 10)
                val request = service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID())
                // The target hid their profile after the card was dealt.
                dataSource.hideProfile(targets[0])

                assertFailsWith<SwipeException> { service.submitAction(viewer, request) }

                assertEquals(startedAt to 10, dataSource.likeWindow(viewer))
            }
        }

        "a retried action id counts once" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(1)
                val request = service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID())

                service.submitAction(viewer, request)
                val replay = service.submitAction(viewer, request)

                assertTrue(replay.recorded)
                assertEquals(49, replay.likesRemaining)
                assertEquals(1, dataSource.likeWindow(viewer)?.second)
            }
        }

        "a retried action id racing itself counts once" {
            runBlocking {
                val service = swipeService()
                var wrong = 0
                repeat(20) { iteration ->
                    val (viewer, targets) = seed(1, spot = iteration)
                    val request = service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID())
                    raceTogether({ service.submitAction(viewer, request) }, { service.submitAction(viewer, request) })
                    if (dataSource.likeWindow(viewer)?.second != 1 || dataSource.liveActionCount(viewer, targets[0]) != 1) wrong++
                }
                assertEquals(0, wrong, "iterations out of 20 that did not count exactly one like")
            }
        }

        "two likes racing at 49 let exactly one through" {
            runBlocking {
                val service = swipeService()
                val iterations = 30
                var wrong = 0
                repeat(iterations) { iteration ->
                    val (viewer, targets) = seed(2, spot = iteration)
                    dataSource.setLikeWindow(viewer, Instant.now().minus(Duration.ofHours(1)), used = 49)
                    val (first, second) = service.dealtRequests(viewer, targets)
                    val (a, b) = raceTogether({ service.submitAction(viewer, first) }, { service.submitAction(viewer, second) })
                    val accepted = listOf(a, b).count { it.isSuccess }
                    val outOfLikes = listOf(a, b).count { (it.exceptionOrNull() as? SwipeException)?.code == "OUT_OF_LIKES" }
                    val recorded = targets.sumOf { dataSource.liveActionCount(viewer, it) }
                    if (accepted != 1 || outOfLikes != 1 || recorded != 1 || dataSource.likeWindow(viewer)?.second != 50) wrong++
                }
                assertEquals(0, wrong, "iterations out of $iterations that did not accept exactly one like at 49")
            }
        }

        "a like that makes a match counts" {
            runBlocking {
                val service = swipeService()
                val (viewer, targets) = seed(1)
                service.submitAction(targets[0], service.dealtRequest(targets[0], viewer, SwipeAction.LIKE, UUID.randomUUID()))

                val response = service.submitAction(viewer, service.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID()))

                assertNotNull(response.match)
                assertEquals(49, response.likesRemaining)
            }
        }

        "rewind gives no like back" {
            runBlocking {
                val (viewer, targets) = seed(1)
                val free = swipeService()
                assertTrue(free.submitAction(viewer, free.dealtRequest(viewer, targets[0], SwipeAction.LIKE, UUID.randomUUID())).recorded)
                val window = assertNotNull(dataSource.likeWindow(viewer))
                assertEquals(1, window.second)

                // Rewind is a paid feature: the plan changed since the like (an upgrade), and the like
                // already spent stays spent.
                dataSource.insertPlan(viewer, SubscriptionTier.SOCIAL)
                assertTrue(swipeService().rewind(viewer).rewound)

                assertEquals(window, dataSource.likeWindow(viewer))
            }
        }
    })

/** One deck dealt to [viewer], and a LIKE request for each of [targets] on it (cards from one session). */
private suspend fun SwipeService.dealtRequests(
    viewer: UUID,
    targets: List<UUID>,
): List<SwipeActionRequestDto> {
    val deck = queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
    return targets.map { target ->
        val card = deck.items.single { it.userId == target.toString() }
        SwipeActionRequestDto(
            actionId = UUID.randomUUID().toString(),
            deckSessionId = deck.deckSessionId,
            cardToken = card.rankToken,
            targetUserId = target.toString(),
            action = SwipeAction.LIKE,
        )
    }
}

internal fun DataSource.setLikeWindow(
    userId: UUID,
    startedAt: Instant,
    used: Int,
) {
    connection.use { c ->
        c
            .prepareStatement(
                """
                INSERT INTO swipe_like_windows (user_id, window_started_at, used) VALUES (?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET window_started_at = EXCLUDED.window_started_at, used = EXCLUDED.used
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, userId)
                s.setTimestamp(2, Timestamp.from(startedAt))
                s.setInt(3, used)
                s.executeUpdate()
            }
    }
}

internal fun DataSource.likeWindow(userId: UUID): Pair<Instant, Int>? =
    connection.use { c ->
        c.prepareStatement("SELECT window_started_at, used FROM swipe_like_windows WHERE user_id = ?").use { s ->
            s.setObject(1, userId)
            s.executeQuery().use { rs ->
                if (rs.next()) rs.getTimestamp(1).toInstant() to rs.getInt(2) else null
            }
        }
    }

private fun DataSource.hideProfile(userId: UUID) {
    connection.use { c ->
        c.prepareStatement("UPDATE profiles SET visibility_status = 'hidden' WHERE user_id = ?").use { s ->
            s.setObject(1, userId)
            s.executeUpdate()
        }
    }
}

internal fun DataSource.insertPlan(
    userId: UUID,
    tier: String,
) {
    val now = Instant.now()
    connection.use { c ->
        c
            .prepareStatement(
                """
                INSERT INTO subscriptions (
                    id, user_id, platform, external_subscription_id, tier, status,
                    current_period_start, current_period_end
                )
                VALUES (?, ?, 'dev', ?, ?, 'active', ?, ?)
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, UUID.randomUUID())
                s.setObject(2, userId)
                s.setString(3, "like-cap-$userId")
                s.setString(4, tier)
                s.setTimestamp(5, Timestamp.from(now.minusSeconds(3_600)))
                s.setTimestamp(6, Timestamp.from(now.plusSeconds(86_400)))
                s.executeUpdate()
            }
    }
}

// Every field, defaults and nulls included, so a reset time can't hide behind a default.
private val everyFieldJson =
    Json {
        encodeDefaults = true
        explicitNulls = true
    }

// Every key at any depth (values are left alone: a random token could spell "reset" by chance).
private fun JsonElement.keys(): List<String> =
    when (this) {
        is JsonObject -> entries.flatMap { (key, value) -> listOf(key) + value.keys() }
        is JsonArray -> flatMap { it.keys() }
        else -> emptyList()
    }

/** S2-6a, founder rule 2026-12-04: no key of the serialized answer names a reset or refill time. */
private fun assertNoRefillTimeIn(element: JsonElement) {
    val leaked = element.keys().filter { it.contains("reset", ignoreCase = true) || it.contains("refill", ignoreCase = true) }
    assertTrue(leaked.isEmpty(), "a refill time leaked: $leaked in $element")
}

internal fun assertSaysNoRefillTime(response: SwipeActionResponseDto) =
    assertNoRefillTimeIn(everyFieldJson.encodeToJsonElement(SwipeActionResponseDto.serializer(), response))

internal fun assertSaysNoRefillTime(deck: SwipeDeckResponseDto) =
    assertNoRefillTimeIn(everyFieldJson.encodeToJsonElement(SwipeDeckResponseDto.serializer(), deck))
