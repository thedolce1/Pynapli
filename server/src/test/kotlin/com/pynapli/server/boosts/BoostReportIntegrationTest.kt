package com.pynapli.server.boosts

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.subscriptions.SubscriptionException
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G3-B Boost report: counts what the booster RECEIVED in the Boost's window, under the Viewed Me
 * rules (reciprocity, incognito, blocks, contact blocks, risk suppression), never what they sent,
 * and only for the booster themself.
 */
class BoostReportIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val tokens = ContactBlockTokens.localDevelopment()
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val boostStart: Instant = now.minus(Duration.ofMinutes(70))
    private val boostEnd: Instant = now.minus(Duration.ofMinutes(10))
    private val inWindow: Instant = boostStart.plus(Duration.ofMinutes(20))
    private val beforeWindow: Instant = boostStart.minus(Duration.ofMinutes(20))

    private fun service(at: Instant = now): BoostReportService =
        BoostReportService(
            repository = JdbcBoostReportRepository(dataSource, tokens),
            clock = Clock.fixed(at, ZoneOffset.UTC),
        )

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun countsOnlyWhatTheBoosterReceivedUnderViewedMeRules() {
        runBlocking {
            val booster = person("booster")
            boostRow(booster, boostStart, boostEnd, status = "expired")

            val viewer = person("viewer")
            event(booster, viewer, "profile_view", inWindow)
            // A repeat viewer still counts once.
            val repeatViewer = person("repeat")
            event(booster, repeatViewer, "profile_view", first = beforeWindow, last = inWindow, latest = inWindow)

            val incognito = person("incognito", incognito = true)
            event(booster, incognito, "profile_view", inWindow)
            val hiddenFromViewedLists = person("unlisted", showInViewedLists = false)
            event(booster, hiddenFromViewedLists, "profile_view", inWindow)
            val blockedByBooster = person("blocked")
            event(booster, blockedByBooster, "profile_view", inWindow)
            block(booster, blockedByBooster)
            val blockedTheBooster = person("blocker")
            event(booster, blockedTheBooster, "flirt", inWindow)
            block(blockedTheBooster, booster)
            val quarantined = person("quarantined")
            event(booster, quarantined, "swipe_like", inWindow)
            risk(quarantined, "quarantine")
            val hidingFromBooster = person("hiding")
            event(booster, hidingFromBooster, "profile_view", inWindow)
            contactBlock(blocker = hidingFromBooster, viewer = booster)
            val earlyViewer = person("early")
            event(booster, earlyViewer, "profile_view", beforeWindow)

            val flirter = person("flirter")
            event(booster, flirter, "flirt", inWindow)
            val liker = person("liker")
            event(booster, liker, "swipe_like", inWindow)
            val pineappleLiker = person("pineapple")
            event(booster, pineappleLiker, "pineapple_like", inWindow)

            // What the booster SENT never counts.
            val someoneElse = person("else")
            event(recipient = someoneElse, actor = booster, type = "profile_view", at = inWindow)
            event(recipient = someoneElse, actor = booster, type = "flirt", at = inWindow)

            // Conversations: one started with the booster in the window counts; one the booster
            // started, one from before the window, and one from a blocked person don't.
            val chatter = person("chatter")
            directConversation(booster, chatter, firstSender = chatter, at = inWindow)
            val repliedTo = person("replied")
            directConversation(booster, repliedTo, firstSender = booster, at = inWindow, replyAt = inWindow.plusSeconds(60))
            val oldChat = person("oldchat")
            directConversation(booster, oldChat, firstSender = oldChat, at = beforeWindow)
            directConversation(booster, blockedByBooster, firstSender = blockedByBooster, at = inWindow)

            val report = service().latestReport(booster)

            assertEquals(2, report.profileViews)
            assertEquals(1, report.sparks)
            assertEquals(2, report.likes)
            assertEquals(1, report.newConversations)
            assertFalse(report.active)
            assertFalse(report.reportSeen)
        }
    }

    @Test
    fun aBoosterWhoHidesFromViewedListsGetsNoViewCount() {
        runBlocking {
            val booster = person("booster", showInViewedLists = false)
            boostRow(booster, boostStart, boostEnd, status = "expired")
            event(booster, person("viewer"), "profile_view", inWindow)
            event(booster, person("flirter"), "flirt", inWindow)

            val report = service().latestReport(booster)

            assertEquals(0, report.profileViews)
            assertEquals(1, report.sparks)
        }
    }

    @Test
    fun theReportIsTheBoostersOwn() {
        runBlocking {
            val booster = person("booster")
            val boostId = boostRow(booster, boostStart, boostEnd, status = "expired")
            val stranger = person("stranger")

            assertEquals(boostId.toString(), service().report(booster, boostId.toString()).activationId)
            val notTheirs = assertFailsWith<SubscriptionException> { service().report(stranger, boostId.toString()) }
            assertEquals("BOOST_NOT_FOUND", notTheirs.code)
            val markedByStranger = assertFailsWith<SubscriptionException> { service().markReportSeen(stranger, boostId.toString()) }
            assertEquals("BOOST_NOT_FOUND", markedByStranger.code)
            val garbage = assertFailsWith<SubscriptionException> { service().report(booster, "not-a-uuid") }
            assertEquals("BOOST_NOT_FOUND", garbage.code)
            val none = assertFailsWith<SubscriptionException> { service().latestReport(stranger) }
            assertEquals("BOOST_NOT_FOUND", none.code)
        }
    }

    @Test
    fun anEndedBoostsReportIsFrozenAndShownOnce() {
        runBlocking {
            val booster = person("booster")
            val boostId = boostRow(booster, boostStart, boostEnd, status = "expired")
            val viewer = person("viewer")
            val viewId = event(booster, viewer, "profile_view", inWindow)

            assertEquals(1, service().latestReport(booster).profileViews)

            // The viewer comes back after the Boost: the aggregated row moves out of the window.
            moveEvent(viewId, first = now, last = now, latest = now)
            assertEquals(1, service().latestReport(booster).profileViews, "the ended report reads the same")

            val seen = service().markReportSeen(booster, boostId.toString())
            assertTrue(seen.reportSeen)
            assertTrue(service().latestReport(booster).reportSeen)
        }
    }

    @Test
    fun aHeldOrRemovedFirstMessageIsNotANewChat() {
        runBlocking {
            val booster = person("booster")
            boostRow(booster, boostStart, boostEnd, status = "expired")
            val held = person("held")
            directConversation(booster, held, firstSender = held, at = inWindow, firstStatus = "held")
            val removed = person("removed")
            directConversation(booster, removed, firstSender = removed, at = inWindow, firstStatus = "removed")
            val delivered = person("delivered")
            directConversation(booster, delivered, firstSender = delivered, at = inWindow)

            assertEquals(1, service().latestReport(booster).newConversations)
        }
    }

    @Test
    fun aFirstReadMoreThanAWeekAfterTheBoostStillCountsItsViews() {
        runBlocking {
            val booster = person("booster")
            val oldStart = now.minus(Duration.ofDays(9))
            val oldEnd = oldStart.plus(Duration.ofMinutes(60))
            boostRow(booster, oldStart, oldEnd, status = "expired")
            event(booster, person("viewer"), "profile_view", oldStart.plus(Duration.ofMinutes(10)))
            event(booster, person("flirter"), "flirt", oldStart.plus(Duration.ofMinutes(15)))

            // Eight days after the end: the freeze happens now and must not drop the window's views.
            val report = service(at = oldEnd.plus(Duration.ofDays(8))).latestReport(booster)

            assertEquals(1, report.profileViews)
            assertEquals(1, report.sparks)
        }
    }

    @Test
    fun aRunningBoostCountsSoFarAndIsNotFrozen() {
        runBlocking {
            val booster = person("booster")
            val start = now.minus(Duration.ofMinutes(5))
            boostRow(booster, start, now.plus(Duration.ofMinutes(55)), status = "active")
            event(booster, person("viewer"), "profile_view", start.plusSeconds(60))

            val live = service().latestReport(booster)
            assertTrue(live.active)
            assertEquals(1, live.profileViews)

            event(booster, person("second"), "profile_view", start.plusSeconds(120))
            assertEquals(2, service().latestReport(booster).profileViews)
        }
    }

    private fun person(
        name: String,
        showInViewedLists: Boolean = true,
        incognito: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        exec("INSERT INTO discovery_settings (user_id, incognito, show_in_viewed_lists) VALUES (?, ?, ?)", id, incognito, showInViewedLists)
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

    private fun boostRow(
        userId: UUID,
        startsAt: Instant,
        endsAt: Instant,
        status: String,
    ): UUID {
        val id = UUID.randomUUID()
        exec(
            "INSERT INTO boost_activations (id, user_id, boost_type, source, starts_at, ends_at, status) VALUES (?, ?, 'boost', 'dev', ?, ?, ?)",
            id,
            userId,
            Timestamp.from(startsAt),
            Timestamp.from(endsAt),
            status,
        )
        return id
    }

    private fun event(
        recipient: UUID,
        actor: UUID,
        type: String,
        at: Instant,
    ): UUID = event(recipient, actor, type, first = at, last = at, latest = at)

    private fun event(
        recipient: UUID,
        actor: UUID,
        type: String,
        first: Instant,
        last: Instant,
        latest: Instant,
    ): UUID {
        val id = UUID.randomUUID()
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
            """.trimIndent(),
            id,
            recipient,
            actor,
            type,
            recipient,
            Timestamp.from(first),
            Timestamp.from(last),
            Timestamp.from(latest),
            Timestamp.from(latest),
        )
        return id
    }

    private fun moveEvent(
        eventId: UUID,
        first: Instant,
        last: Instant,
        latest: Instant,
    ) = exec(
        "UPDATE activity_events SET first_occurred_at = ?, last_counted_at = ?, occurred_at = ? WHERE id = ?",
        Timestamp.from(first),
        Timestamp.from(last),
        Timestamp.from(latest),
        eventId,
    )

    private fun block(
        blocker: UUID,
        blocked: UUID,
    ) = exec(
        "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, created_at) VALUES (?, ?, ?, now())",
        UUID.randomUUID(),
        blocker,
        blocked,
    )

    private fun risk(
        userId: UUID,
        tier: String,
    ) = exec(
        "INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, 75, ?, now(), now())",
        userId,
        tier,
    )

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

    private fun directConversation(
        booster: UUID,
        other: UUID,
        firstSender: UUID,
        at: Instant,
        replyAt: Instant? = null,
        firstStatus: String = "visible",
    ) {
        val conversationId = UUID.randomUUID()
        exec(
            "INSERT INTO conversations (id, kind, origin, created_by_user_id, created_at) VALUES (?, 'direct', 'grid', ?, ?)",
            conversationId,
            firstSender,
            Timestamp.from(at),
        )
        exec(
            "INSERT INTO direct_conversations (conversation_id, user_a_id, user_b_id) VALUES (?, ?, ?)",
            conversationId,
            booster,
            other,
        )
        message(conversationId, firstSender, at, firstStatus)
        if (replyAt != null) message(conversationId, if (firstSender == booster) other else booster, replyAt)
    }

    private fun message(
        conversationId: UUID,
        sender: UUID,
        at: Instant,
        status: String = "visible",
    ) = exec(
        "INSERT INTO messages (id, conversation_id, sender_user_id, body, created_at, moderation_status) VALUES (?, ?, ?, 'hi', ?, ?)",
        UUID.randomUUID(),
        conversationId,
        sender,
        Timestamp.from(at),
        status,
    )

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
