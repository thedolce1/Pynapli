package com.pynapli.server.activity

import com.pynapli.server.activity.ActivityRequestFixtures.seedAlbumGrant
import com.pynapli.server.activity.ActivityRequestFixtures.seedAlbumRequest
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AC-2 badges (Activity comb A5, A7, A16): the server owns seen and the badge.
 *  - A5: POST /v1/activity/seen {tab, through} marks every row of the tab up to the feed's seenThrough, gated rows
 *    included, and reports no count; a Free member's badge reaches 0 after opening Flirts with gated likes.
 *  - A7: seen and dismiss on a couple card's lead id reach the folded partner event.
 *  - A16: an open Psync invite and an album grant badge; an answered invite does not.
 */
class ActivitySeenWatermarkIntegrationTest {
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
    fun freeMemberOpeningFlirtsWithGatedLikesClearsTheBadge() {
        runBlocking {
            val member = person("member")
            repeat(3) { index -> event(member, person("liker-$index"), "swipe_like", minutesAgo = 1L + index) }
            event(member, person("flirter"), "flirt", minutesAgo = 5)
            // Capped counts: the revealed like, plus 1 for every gated row together.
            assertEquals(2, activity.getActivitySummary(member).badgeCount)

            val flirts = activity.listActivity(member, tabText = "flirts")
            assertEquals(1, flirts.items.size, "Free reveals one")
            assertEquals(1, flirts.gatedCount)
            val through = assertNotNull(flirts.seenThrough, "the first page carries the tab watermark")

            val response = activity.markActivityTabSeen(member, "flirts", through)

            assertEquals(0, response.markedCount, "the watermark never counts the gated rows it cleared")
            val summary = activity.getActivitySummary(member)
            assertEquals(0, summary.badgeCount)
            assertNull(summary.latestBadgeOccurredAt)
        }
    }

    @Test
    fun theWatermarkClearsEvenWhenTheRevealedRowWasDismissed() {
        runBlocking {
            val member = person("member")
            val newest = event(member, person("liker-new"), "swipe_like", minutesAgo = 1)
            event(member, person("liker-old"), "swipe_like", minutesAgo = 2)
            activity.dismissActivityEvent(member, newest)

            val flirts = activity.listActivity(member, tabText = "flirts")
            assertTrue(flirts.items.isEmpty(), "AC-2: a dismissed reveal frees no slot")
            activity.markActivityTabSeen(member, "flirts", assertNotNull(flirts.seenThrough))

            assertEquals(0, activity.getActivitySummary(member).badgeCount)
        }
    }

    @Test
    fun aRowAfterTheWatermarkStaysUnseenAndOtherTabsAreUntouched() {
        runBlocking {
            val member = person("member")
            event(member, person("liker"), "swipe_like", minutesAgo = 10)
            // AC-6 (plan AC-9): served (and badged) only with its pending request behind it.
            val requester = person("requester")
            dataSource.seedAlbumRequest(owner = member, requester = requester, status = "pending")
            event(member, requester, "album_request", minutesAgo = 11)
            // A pre-V92 Intro Note lists under All only but badges as a like: opening Flirts clears it too.
            event(member, person("noter"), "intro_note", minutesAgo = 12)
            val through = assertNotNull(activity.listActivity(member, tabText = "flirts").seenThrough)
            // Stamped by the database clock after the read, as a real like is.
            eventNow(member, person("late-liker"), "swipe_like")

            activity.markActivityTabSeen(member, "flirts", through)

            // The late like and the album request (Requests) still badge.
            assertEquals(2, activity.getActivitySummary(member).badgeCount)
        }
    }

    @Test
    fun aFutureWatermarkIsClampedToNow() {
        runBlocking {
            val member = person("member")
            event(member, person("liker"), "swipe_like", minutesAgo = 1)

            activity.markActivityTabSeen(member, "flirts", now.plus(Duration.ofDays(1)).toString())

            assertEquals(0, activity.getActivitySummary(member).badgeCount)
        }
    }

    @Test
    fun aMalformedWatermarkIsRejected() {
        runBlocking {
            val member = person("member")
            val error = runCatching { activity.markActivityTabSeen(member, "flirts", "yesterday") }.exceptionOrNull()
            assertEquals("INVALID_ACTIVITY_SEEN_THROUGH", (error as? ActivityException)?.code)
        }
    }

    @Test
    fun seenOnACoupleCardsLeadIdAlsoMarksTheFoldedPartner() {
        runBlocking {
            val member = person("member")
            val (lead, partnerEvent) = coupleLikes(member)
            assertEquals(2, activity.getActivitySummary(member).badgeCount)

            val response = activity.markActivityEventsSeen(member, listOf(lead.toString()))

            assertEquals(1, response.markedCount, "only the ids sent are counted")
            assertTrue(isSeen(partnerEvent), "the folded partner's like is seen too")
            assertEquals(0, activity.getActivitySummary(member).badgeCount)
        }
    }

    @Test
    fun dismissingACoupleCardRemovesBothLikes() {
        runBlocking {
            val member = person("member")
            val (lead, partnerEvent) = coupleLikes(member)
            val other = event(member, person("kai"), "swipe_like", minutesAgo = 30)

            activity.dismissActivityEvent(member, lead)

            assertTrue(isDeleted(lead))
            assertTrue(isDeleted(partnerEvent), "the card's other half leaves with it")
            assertTrue(!isDeleted(other), "an unrelated like is untouched")
        }
    }

    @Test
    fun anOpenPsyncInviteAndAnAlbumGrantBadgeAnAnsweredInviteDoesNot() {
        runBlocking {
            val member = person("member")
            val partner = person("partner")
            val open = psyncSession(initiator = partner, invitee = member, status = "invited", inviteeConsent = "pending")
            event(member, partner, "psync_invite", minutesAgo = 1, metadata = """{"sessionId":"$open"}""")
            val owner = person("owner")
            dataSource.seedAlbumGrant(owner = owner, grantee = member)
            event(member, owner, "album_granted", minutesAgo = 2)
            assertEquals(2, activity.getActivitySummary(member).badgeCount)

            setPsyncAnswered(open)

            assertEquals(1, activity.getActivitySummary(member).badgeCount, "an answered invite no longer badges")
            val requests = activity.listActivity(member, tabText = "requests")
            assertEquals(listOf("album_granted"), requests.items.map { it.type }, "AC-6: nor is it listed")
            activity.markActivityTabSeen(member, "requests", assertNotNull(requests.seenThrough))
            assertEquals(0, activity.getActivitySummary(member).badgeCount, "opening Requests clears the grant")
        }
    }

    private fun coupleLikes(member: UUID): Pair<UUID, UUID> {
        val maya = person("maya")
        val alex = person("alex")
        val session = UUID.randomUUID()
        val lead = event(member, maya, "swipe_like", minutesAgo = 1, metadata = """{"pairUserId":"$alex","pairSessionId":"$session"}""")
        val partnerEvent = event(member, alex, "swipe_like", minutesAgo = 2, metadata = """{"pairUserId":"$maya","pairSessionId":"$session"}""")
        return lead to partnerEvent
    }

    private fun psyncSession(
        initiator: UUID,
        invitee: UUID,
        status: String,
        inviteeConsent: String,
    ): UUID {
        val linkId = UUID.randomUUID()
        exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", linkId, initiator, invitee)
        val sessionId = UUID.randomUUID()
        exec(
            "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at) " +
                "VALUES (?, ?, ?, ?, 10, now() + interval '1 hour')",
            sessionId,
            linkId,
            initiator,
            status,
        )
        exec(
            "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
                "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', ?, false)",
            sessionId,
            initiator,
            sessionId,
            invitee,
            inviteeConsent,
        )
        return sessionId
    }

    private fun setPsyncAnswered(sessionId: UUID) {
        exec("UPDATE psync_session_participants SET consent_status = 'accepted', approved = true WHERE session_id = ? AND role = 'partner'", sessionId)
        exec("UPDATE psync_sessions SET status = 'ready' WHERE id = ?", sessionId)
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
        metadata: String = "{}",
    ): UUID {
        val id = UUID.randomUUID()
        val at = Timestamp.from(now.minus(Duration.ofMinutes(minutesAgo)))
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?::jsonb)
            """.trimIndent(),
            id,
            recipient,
            actor,
            type,
            recipient,
            at,
            at,
            at,
            at,
            metadata,
        )
        return id
    }

    private fun eventNow(
        recipient: UUID,
        actor: UUID,
        type: String,
    ) = exec(
        """
        INSERT INTO activity_events (
            id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
            first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
        )
        VALUES (?, ?, ?, ?, ?, 1, now(), now(), now(), now(), '{}'::jsonb)
        """.trimIndent(),
        UUID.randomUUID(),
        recipient,
        actor,
        type,
        recipient,
    )

    private fun isSeen(eventId: UUID): Boolean = flag("SELECT seen_at IS NOT NULL FROM activity_events WHERE id = ?", eventId)

    private fun isDeleted(eventId: UUID): Boolean = flag("SELECT deleted_at IS NOT NULL FROM activity_events WHERE id = ?", eventId)

    private fun flag(
        sql: String,
        id: UUID,
    ): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, id)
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
