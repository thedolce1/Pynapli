package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AC-2 (Activity comb A1, A2): the capped reveal (Free 1, Social 10) is a Likes You / Viewed Me paywall only,
 * and dismissing a revealed row never reveals the next person.
 *  - A1: Requests (album requests, partner and Psync invites) and Matches list in full on every plan, with no
 *    gate and no reveal limit; All gates only its like, flirt and view rows.
 *  - A2: the reveal window is the newest N interest rows counting dismissed ones; dismissed rows are only left
 *    out of what is shown.
 */
class ActivityRevealScopeIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    private val activity: ActivityService
        get() =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                subscriptionService = SubscriptionService(repository = JdbcSubscriptionRepository(dataSource)),
            )

    @Test
    fun freeAndSocialSeeEveryRequestWithNoGate() {
        runBlocking {
            for (tier in listOf<String?>(null, "social")) {
                val member = person("member-$tier")
                tier?.let { subscribe(member, it) }
                requestTypes.forEachIndexed { index, type -> event(member, person("requester-$tier-$index"), type, minutesAgo = 10L + index) }
                // Likes and views elsewhere in the account don't touch Requests.
                repeat(3) { index -> event(member, person("liker-$tier-$index"), "swipe_like", minutesAgo = 1L + index) }

                val requests = activity.listActivity(member, tabText = "requests")

                assertEquals(requestTypes, requests.items.map { it.type }, "$tier: every request, newest first")
                assertEquals(0, requests.gatedCount, "$tier: nothing waits behind a paywall")
                assertNull(requests.revealLimit, "$tier: Requests have no reveal limit")
                assertNull(requests.nextCursor)
            }
        }
    }

    @Test
    fun freeMatchesListInFull() {
        runBlocking {
            val member = person("member")
            repeat(3) { index -> event(member, person("match-$index"), "match", minutesAgo = 1L + index) }

            val matches = activity.listActivity(member, tabText = "matches")

            assertEquals(3, matches.items.size)
            assertEquals(0, matches.gatedCount)
            assertNull(matches.revealLimit)
        }
    }

    @Test
    fun flirtsStayCappedOnFree() {
        runBlocking {
            val member = person("member")
            repeat(3) { index -> event(member, person("liker-$index"), "swipe_like", minutesAgo = 1L + index) }
            event(member, person("requester"), "album_request", minutesAgo = 30)

            val flirts = activity.listActivity(member, tabText = "flirts")

            assertEquals(1, flirts.items.size)
            assertEquals(1, flirts.gatedCount)
            assertEquals(1, flirts.revealLimit)
        }
    }

    @Test
    fun allGatesOnlyItsInterestRows() {
        runBlocking {
            val member = person("member")
            val newestLiker = person("liker-new")
            event(member, newestLiker, "swipe_like", minutesAgo = 1)
            event(member, person("viewer"), "profile_view", minutesAgo = 2)
            event(member, person("flirter"), "flirt", minutesAgo = 3)
            requestTypes.forEachIndexed { index, type -> event(member, person("requester-$index"), type, minutesAgo = 10L + index) }

            val all = activity.listActivity(member, tabText = "all")

            assertEquals(listOf("swipe_like") + requestTypes, all.items.map { it.type }, "one interest row on Free, every request")
            assertEquals(newestLiker.toString(), all.items.first().actorUserId)
            assertEquals(1, all.gatedCount)
            assertEquals(1, all.revealLimit)
        }
    }

    @Test
    fun dismissingTheRevealedLikeRevealsNobodyElse() {
        runBlocking {
            val member = person("member")
            repeat(3) { index -> event(member, person("liker-$index"), "swipe_like", minutesAgo = 1L + index) }
            val revealed = activity.listActivity(member, tabText = "flirts").items.single()

            activity.dismissActivityEvent(member, UUID.fromString(revealed.eventId))
            val refreshed = activity.listActivity(member, tabText = "flirts")

            assertTrue(refreshed.items.isEmpty(), "the dismissed like still holds Free's one reveal")
            assertEquals(1, refreshed.gatedCount, "the other likers still wait behind the gate")
            assertNull(refreshed.nextCursor)
        }
    }

    @Test
    fun dismissingARevealedViewKeepsTheSocialWindow() {
        runBlocking {
            val member = person("member")
            subscribe(member, "social")
            val viewers = (0 until 12).map { index -> person("viewer-$index").also { event(member, it, "profile_view", minutesAgo = 1L + index) } }
            val before = activity.listActivity(member, tabText = "views")
            assertEquals(viewers.take(10).map { it.toString() }, before.items.map { it.actorUserId })

            activity.dismissActivityEvent(member, UUID.fromString(before.items.first().eventId))
            val after = activity.listActivity(member, tabText = "views")

            assertEquals(viewers.subList(1, 10).map { it.toString() }, after.items.map { it.actorUserId }, "9 rows, never the 11th viewer")
            assertEquals(1, after.gatedCount)
        }
    }

    @Test
    fun aDismissedRequestIsGoneAndHoldsNoSlot() {
        runBlocking {
            val member = person("member")
            event(member, person("requester-a"), "album_request", minutesAgo = 1)
            event(member, person("requester-b"), "album_request", minutesAgo = 2)
            val first = activity.listActivity(member, tabText = "requests").items.first()

            activity.dismissActivityEvent(member, UUID.fromString(first.eventId))
            val after = activity.listActivity(member, tabText = "requests")

            assertEquals(1, after.items.size)
            assertEquals(0, after.gatedCount)
        }
    }

    private val requestTypes = listOf("album_request", "partner_chat_invite", "psync_invite")

    private fun person(name: String): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        exec("INSERT INTO discovery_settings (user_id, incognito, show_in_viewed_lists) VALUES (?, false, true)", id)
        exec(
            """
            INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status, profile_completeness_score)
            VALUES (?, ?, 'approved', 'visible', 80)
            ON CONFLICT (user_id) DO UPDATE SET display_name = EXCLUDED.display_name, visibility_status = 'visible'
            """.trimIndent(),
            id,
            name,
        )
        return id
    }

    private fun subscribe(
        userId: UUID,
        tier: String,
    ) = exec(
        """
        INSERT INTO subscriptions (
            id, user_id, platform, external_subscription_id, tier, status, current_period_start, current_period_end
        )
        VALUES (?, ?, 'dev', ?, ?, 'active', now() - interval '1 hour', now() + interval '1 day')
        """.trimIndent(),
        UUID.randomUUID(),
        userId,
        "ac2-$userId",
        tier,
    )

    private fun event(
        recipient: UUID,
        actor: UUID,
        type: String,
        minutesAgo: Long,
    ) {
        val at = Timestamp.from(now.minus(Duration.ofMinutes(minutesAgo)))
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
            """.trimIndent(),
            UUID.randomUUID(),
            recipient,
            actor,
            type,
            recipient,
            at,
            at,
            at,
            at,
        )
    }

    private fun exec(
        sql: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }
}
