package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AC-2 badges review: a Free/Social member never learns who liked or viewed them, or how many gated people did.
 *  - seenThrough is the database clock read before the page (less 2s), never a stored row's time, so it cannot time a gated,
 *    blocked or contact-hidden actor; a row stamped after the read stays unseen when the watermark is echoed back.
 *  - On a capped plan the summary's counts are clamped: revealed unseen rows count, every gated one together adds 1.
 */
class ActivityBadgePrivacyIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val tokens = ContactBlockTokens.localDevelopment()

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    private val activity: ActivityService
        get() =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = tokens),
                subscriptionService = SubscriptionService(repository = JdbcSubscriptionRepository(dataSource)),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, tokens),
            )

    // No plan service: every row is revealed (the uncapped counts).
    private val uncapped: ActivityService
        get() = ActivityService(repository = JdbcActivityRepository(dataSource, contactBlockTokens = tokens))

    @Test
    fun seenThroughIsTheServerClockAndNeverTimesAGatedBlockedOrHiddenActor() {
        runBlocking {
            val member = person("member")
            val rowTimes = mutableSetOf<Instant>()
            // A revealed like, an older gated like, and likes and views from people the member never sees.
            rowTimes += event(member, person("revealed"), "swipe_like", minutesAgo = 30)
            rowTimes += event(member, person("gated"), "swipe_like", minutesAgo = 40)
            val blocked = person("blocked")
            block(blocker = member, blocked = blocked)
            rowTimes += event(member, blocked, "swipe_like", minutesAgo = 2)
            val hiding = person("hiding")
            contactBlock(blocker = hiding, viewer = member)
            rowTimes += event(member, hiding, "swipe_like", minutesAgo = 3)
            rowTimes += event(member, hiding, "profile_view", minutesAgo = 4)
            rowTimes += event(member, person("viewer"), "profile_view", minutesAgo = 50)
            rowTimes += event(member, person("gated-viewer"), "profile_view", minutesAgo = 60)

            for (tab in listOf("flirts", "views", "requests")) {
                assertServerClock(member, tab, rowTimes)
            }

            // They act again: the watermark is still just the clock, never their time. A second like from the same
            // person is a no-op (idx_activity_swipe_interest_unique), so the blocked one flirts; the hiding one views
            // again, which re-stamps their view row as the real profile-view upsert does.
            rowTimes += eventNow(member, blocked, "flirt")
            rowTimes += viewAgain(member, hiding)
            rowTimes += eventNow(member, person("another-gated-viewer"), "profile_view")
            for (tab in listOf("flirts", "views")) {
                assertServerClock(member, tab, rowTimes)
            }
        }
    }

    @Test
    fun aRowStampedAfterThePageWasReadStaysUnseen() {
        runBlocking {
            val member = person("member")
            val shown = event(member, person("liker"), "swipe_like", minutesAgo = 5)
            val through = assertNotNull(activity.listActivity(member, tabText = "flirts").seenThrough)
            val late = eventNow(member, person("late-liker"), "swipe_like")

            activity.markActivityTabSeen(member, "flirts", through)

            assertTrue(isSeen(shown.id), "the row on the page is seen")
            assertFalse(isSeen(late.id), "the row that arrived after the read is not")
            val summary = activity.getActivitySummary(member)
            assertEquals(1, summary.likeCount)
            assertNotNull(summary.latestBadgeOccurredAt)
        }
    }

    @Test
    fun aRowStampedJustBeforeTheReadButCommittedAfterItStaysUnseen() {
        runBlocking {
            val member = person("member")
            val shown = event(member, person("liker"), "swipe_like", minutesAgo = 5)
            val through = assertNotNull(activity.listActivity(member, tabText = "flirts").seenThrough)
            // A like whose transaction began a second before the page was read (occurred_at = its start time) but
            // committed after it: the page never showed it, so the 2-second grace keeps it unseen.
            val inFlight = event(member, person("in-flight-liker"), "swipe_like", minutesAgo = 0, secondsAgo = 1)

            activity.markActivityTabSeen(member, "flirts", through)

            assertTrue(isSeen(shown.id))
            assertFalse(isSeen(inFlight.id), "an in-flight row is left for the next open or silent refresh")
        }
    }

    @Test
    fun aFreeMembersSummaryNeverCountsGatedLikersOrViewers() {
        runBlocking {
            val member = person("member")
            event(member, person("revealed"), "swipe_like", minutesAgo = 1)
            repeat(7) { index -> event(member, person("gated-liker-$index"), "swipe_like", minutesAgo = 10L + index) }
            repeat(3) { index -> event(member, person("gated-flirter-$index"), "flirt", minutesAgo = 30L + index) }
            repeat(5) { index -> event(member, person("viewer-$index"), "profile_view", minutesAgo = 40L + index) }

            val summary = activity.getActivitySummary(member)

            assertTrue(summary.countsCapped)
            assertTrue(summary.likeCount <= 2, "1 revealed + 7 gated likes reads at most 2, got ${summary.likeCount}")
            assertEquals(2, summary.likeCount)
            assertEquals(1, summary.flirtCount, "gated flirts only: one, never three")
            assertEquals(2, summary.badgeCount, "the revealed like, plus 1 once for every gated row")
            assertEquals(2, summary.profileViewCount, "up to the reveal limit, plus 1 past it")

            // A paid (uncapped) view of the same rows counts them all.
            val full = uncapped.getActivitySummary(member)
            assertFalse(full.countsCapped)
            assertEquals(8, full.likeCount)
            assertEquals(3, full.flirtCount)
            assertEquals(11, full.badgeCount)
            assertEquals(5, full.profileViewCount)
        }
    }

    @Test
    fun theCappedCountDoesNotMoveWhenAnotherGatedLikerArrives() {
        runBlocking {
            val member = person("member")
            event(member, person("revealed"), "swipe_like", minutesAgo = 1)
            event(member, person("gated-1"), "swipe_like", minutesAgo = 10)
            val before = activity.getActivitySummary(member)

            event(member, person("gated-2"), "swipe_like", minutesAgo = 20)

            val after = activity.getActivitySummary(member)
            assertEquals(before.likeCount, after.likeCount)
            assertEquals(before.badgeCount, after.badgeCount)
        }
    }

    private suspend fun assertServerClock(
        member: UUID,
        tab: String,
        rowTimes: Set<Instant>,
    ) {
        // seenThrough is the database clock minus the in-flight grace (2 seconds, JdbcActivityMutationSql.DATABASE_NOW_QUERY).
        val before = databaseNow().minus(SEEN_THROUGH_GRACE)
        val through = Instant.parse(assertNotNull(activity.listActivity(member, tabText = tab).seenThrough, "$tab carries a watermark"))
        val after = databaseNow().minus(SEEN_THROUGH_GRACE)
        assertTrue(through >= before && through <= after, "$tab: $through is the clock less 2s, between $before and $after")
        assertFalse(through in rowTimes, "$tab: never a stored row's time")
    }

    private companion object {
        val SEEN_THROUGH_GRACE: Duration = Duration.ofSeconds(2)
    }

    private data class Seeded(
        val id: UUID,
        val at: Instant,
    )

    private operator fun MutableSet<Instant>.plusAssign(seeded: Seeded) {
        add(seeded.at)
    }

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

    private fun event(
        recipient: UUID,
        actor: UUID,
        type: String,
        minutesAgo: Long,
        secondsAgo: Long = 0,
    ): Seeded {
        val id = UUID.randomUUID()
        val at = databaseNow().minus(Duration.ofMinutes(minutesAgo)).minusSeconds(secondsAgo)
        val stamp = Timestamp.from(at)
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, '{}'::jsonb)
            """.trimIndent(),
            id,
            recipient,
            actor,
            type,
            recipient,
            stamp,
            stamp,
            stamp,
            stamp,
        )
        return Seeded(id, at)
    }

    /** A row stamped by the database clock at insert, as a real like or view is. */
    private fun eventNow(
        recipient: UUID,
        actor: UUID,
        type: String,
    ): Seeded {
        val id = UUID.randomUUID()
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
            )
            VALUES (?, ?, ?, ?, ?, 1, now(), now(), now(), now(), '{}'::jsonb)
            """.trimIndent(),
            id,
            recipient,
            actor,
            type,
            recipient,
        )
        return Seeded(id, timestamp("SELECT occurred_at FROM activity_events WHERE id = ?", id))
    }

    /** A repeat view re-stamps the existing (unique) profile_view row with the database clock, as the upsert does. */
    private fun viewAgain(
        recipient: UUID,
        actor: UUID,
    ): Seeded {
        val id =
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        UPDATE activity_events
                        SET occurred_at = now(), last_counted_at = now(), updated_at = now(), seen_at = NULL,
                            aggregate_count = aggregate_count + 1
                        WHERE recipient_user_id = ? AND actor_user_id = ? AND event_type = 'profile_view' AND deleted_at IS NULL
                        RETURNING id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, recipient)
                        statement.setObject(2, actor)
                        statement.executeQuery().use { rs ->
                            assertTrue(rs.next(), "the earlier view row exists")
                            rs.getObject(1, UUID::class.java)
                        }
                    }
            }
        return Seeded(id, timestamp("SELECT occurred_at FROM activity_events WHERE id = ?", id))
    }

    private fun block(
        blocker: UUID,
        blocked: UUID,
    ) = exec(
        "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, created_at) VALUES (?, ?, ?, now())",
        UUID.randomUUID(),
        blocker,
        blocked,
    )

    /** [blocker] hides from [viewer] ("hide from people you know"). */
    private fun contactBlock(
        blocker: UUID,
        viewer: UUID,
    ) = exec(
        "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
        UUID.randomUUID(),
        blocker,
        "email-token-${UUID.randomUUID()}",
        tokens.targetToken(viewer),
    )

    private fun databaseNow(): Instant =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT now()").use { statement ->
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp(1).toInstant()
                }
            }
        }

    private fun timestamp(
        sql: String,
        id: UUID,
    ): Instant =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp(1).toInstant()
                }
            }
        }

    private fun isSeen(eventId: UUID): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT seen_at IS NOT NULL FROM activity_events WHERE id = ?").use { statement ->
                statement.setObject(1, eventId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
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
