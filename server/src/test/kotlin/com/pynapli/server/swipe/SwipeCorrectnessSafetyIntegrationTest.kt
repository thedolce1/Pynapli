package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profile.ProfileService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcReportRepository
import com.pynapli.server.safety.ReportService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.CreateReportRequestDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.UnmatchRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Swipe 2, slice S2-1 (correctness and safety): stale deck sessions, unmatch, like-back target rule,
 * the rewind bound, deck pruning and Viewed Me from Swipe, against the real database.
 */
class SwipeCorrectnessSafetyIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun swipeService(clock: Clock = Clock.systemUTC()) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
                clock = clock,
            )

        fun messagingService() =
            MessagingService(
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                ),
                blockRepository = JdbcBlockRepository(dataSource),
                unmatchLookup = JdbcUnmatchLookup(dataSource),
            )

        fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id ->
                    dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 - index * 0.001, 43.65 + index * 0.001)
                }
            }

        suspend fun match(
            service: SwipeService,
            a: UUID,
            b: UUID,
        ) {
            service.submitAction(a, service.dealtRequest(a, b, SwipeAction.LIKE, UUID.randomUUID()))
            assertNotNull(service.submitAction(b, service.dealtRequest(b, a, SwipeAction.LIKE, UUID.randomUUID())).match)
        }

        // --- Stale deck sessions -------------------------------------------------------------------

        "a card token whose 30-minute session ended is still accepted for an eligible target" {
            runBlocking {
                val (viewer, target) = seed("Viewer", "Target")
                val dealtAt = Instant.now()
                val request = swipeService(Clock.fixed(dealtAt, ZoneOffset.UTC)).dealtRequest(viewer, target, SwipeAction.LIKE, UUID.randomUUID())

                val later = swipeService(Clock.fixed(dealtAt.plus(Duration.ofHours(3)), ZoneOffset.UTC))
                val response = later.submitAction(viewer, request)

                assertTrue(response.recorded)
                assertEquals(listOf("like"), dataSource.liveActionsOf(viewer, target))
            }
        }

        "an expired session's card is refused once the target is blocked, and past the 24-hour window" {
            runBlocking {
                val (viewer, blocked, late) = seed("Viewer", "Blocked", "Late")
                val dealtAt = Instant.now()
                val dealer = swipeService(Clock.fixed(dealtAt, ZoneOffset.UTC))
                val blockedRequest = dealer.dealtRequest(viewer, blocked, SwipeAction.LIKE, UUID.randomUUID())
                val lateRequest = dealer.dealtRequest(viewer, late, SwipeAction.LIKE, UUID.randomUUID())
                dataSource.exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), blocked, viewer)

                val threeHours = swipeService(Clock.fixed(dealtAt.plus(Duration.ofHours(3)), ZoneOffset.UTC))
                assertEquals("INVALID_SWIPE_TARGET", assertFailsWith<SwipeException> { threeHours.submitAction(viewer, blockedRequest) }.code)

                val dayLater = swipeService(Clock.fixed(dealtAt.plus(Duration.ofHours(25)), ZoneOffset.UTC))
                assertEquals("STALE_SWIPE_DECK_SESSION", assertFailsWith<SwipeException> { dayLater.submitAction(viewer, lateRequest) }.code)
                assertEquals(emptyList(), dataSource.liveActionsOf(viewer, late))
            }
        }

        "an expired session never accepts a card token bound to someone else" {
            runBlocking {
                val (viewer, dealt, other) = seed("Viewer", "Dealt", "Other")
                val dealtAt = Instant.now()
                val request = swipeService(Clock.fixed(dealtAt, ZoneOffset.UTC)).dealtRequest(viewer, dealt, SwipeAction.LIKE, UUID.randomUUID())
                val later = swipeService(Clock.fixed(dealtAt.plus(Duration.ofHours(2)), ZoneOffset.UTC))

                val error =
                    assertFailsWith<SwipeException> {
                        later.submitAction(viewer, request.copy(targetUserId = other.toString()))
                    }
                assertEquals("INVALID_SWIPE_CARD_TOKEN", error.code)
            }
        }

        // --- Unmatch --------------------------------------------------------------------------------

        "unmatch ends the match and its conversation for both, silently, and is idempotent" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                val messaging = messagingService()
                messaging.openMatchConversation(a, b)
                val conversationId =
                    messaging
                        .listConversations(a)
                        .items
                        .single()
                        .conversationId
                assertEquals(
                    b.toString(),
                    messaging
                        .listConversations(a)
                        .items
                        .single()
                        .matchedUserId,
                )
                messaging.sendMessage(b, conversationId, SendMessageRequestDto(body = "Hi"))
                val outboxBefore = dataSource.count("SELECT count(*) FROM match_side_effect_outbox")
                val notificationsBefore = dataSource.count("SELECT count(*) FROM notification_outbox")

                assertTrue(swipe.unmatch(a, UnmatchRequestDto(b.toString())).unmatched)

                assertEquals(0, dataSource.countMatchesBetween(a, b))
                assertTrue(messaging.listConversations(a).items.isEmpty())
                assertTrue(messaging.listConversations(b).items.isEmpty())
                // Nobody can write in it any more, and nothing was sent to the other person.
                assertFailsWith<MessagingException> { messaging.sendMessage(b, conversationId, SendMessageRequestDto(body = "Hello?")) }
                assertFailsWith<MessagingException> {
                    messaging.createDirectConversation(b, CreateDirectConversationRequestDto(targetUserId = a.toString(), origin = "grid"))
                }
                assertTrue(dataSource.count("SELECT count(*) FROM match_side_effect_outbox") <= outboxBefore)
                assertEquals(notificationsBefore, dataSource.count("SELECT count(*) FROM notification_outbox"))
                // The messages stay server-side (reports can still quote them).
                assertTrue(dataSource.count("SELECT count(*) FROM messages WHERE conversation_id = '$conversationId'") >= 1)

                // Idempotent, from either side.
                assertTrue(swipe.unmatch(a, UnmatchRequestDto(b.toString())).unmatched)
                assertTrue(swipe.unmatch(b, UnmatchRequestDto(a.toString())).unmatched)
                assertEquals(1, dataSource.count("SELECT count(*) FROM swipe_unmatches"))
            }
        }

        "an unmatched pair is out of each other's decks, Likes You, rewind and like-back, but not the Grid" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                dataSource.exec("INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type) VALUES (?, ?, ?, 'swipe_like')", UUID.randomUUID(), b, a)
                dataSource.exec("INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type) VALUES (?, ?, ?, 'swipe_like')", UUID.randomUUID(), a, b)

                swipe.unmatch(b, UnmatchRequestDto(a.toString()))

                assertTrue(swipe.queryDeck(a, SwipeDeckRequestDto(limit = 5)).items.none { it.userId == b.toString() })
                assertTrue(swipe.queryDeck(b, SwipeDeckRequestDto(limit = 5)).items.none { it.userId == a.toString() })
                assertEquals(0, dataSource.count("SELECT count(*) FROM activity_events WHERE event_type = 'swipe_like' AND deleted_at IS NULL"))
                assertEquals("LIKE_BACK_NOT_AVAILABLE", assertFailsWith<SwipeException> { swipe.likeBack(a, LikeBackRequestDto(b.toString())) }.code)
                assertEquals(0, dataSource.countMatchesBetween(a, b))
                assertFalse(swipe.rewind(a).rewound)
                assertFalse(swipe.rewind(b).rewound)
                // The Grid still shows them to each other: no block, no hide.
                assertEquals(0, dataSource.count("SELECT count(*) FROM user_blocks"))
                assertEquals(0, dataSource.count("SELECT count(*) FROM user_hidden_profiles"))
            }
        }

        "a report can still be filed after unmatching" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                swipe.unmatch(a, UnmatchRequestDto(b.toString()))

                val report =
                    ReportService(JdbcReportRepository(dataSource)).submitReport(
                        a,
                        CreateReportRequestDto(reportedUserId = b.toString(), targetType = "profile", category = "harassment_or_threats"),
                    )

                assertEquals(b.toString(), report.reportedUserId)
            }
        }

        "unmatch without a match is MATCH_NOT_FOUND" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val error = assertFailsWith<SwipeException> { swipeService().unmatch(a, UnmatchRequestDto(b.toString())) }
                assertEquals("MATCH_NOT_FOUND", error.code)
            }
        }

        // --- Like-back target rule ------------------------------------------------------------------

        "like-back refuses a quarantined or deleted liker" {
            runBlocking {
                val (viewer, quarantined, deleted) = seed("Viewer", "Quarantined", "Deleted")
                dataSource.exec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), quarantined, viewer)
                dataSource.exec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), deleted, viewer)
                dataSource.exec("INSERT INTO account_risk_states (user_id, tier) VALUES (?, 'quarantine')", quarantined)
                dataSource.exec("UPDATE users SET status = 'deleted', deleted_at = now() WHERE id = ?", deleted)

                val service = swipeService()
                assertEquals("LIKE_BACK_NOT_AVAILABLE", assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(quarantined.toString())) }.code)
                assertEquals("LIKE_BACK_NOT_AVAILABLE", assertFailsWith<SwipeException> { service.likeBack(viewer, LikeBackRequestDto(deleted.toString())) }.code)
                assertEquals(0, dataSource.countMatchesBetween(viewer, quarantined))
                assertEquals(0, dataSource.countMatchesBetween(viewer, deleted))
            }
        }

        // --- Rewind bound ---------------------------------------------------------------------------

        "rewind brings back only the single most recent decision" {
            runBlocking {
                val (viewer, first, second) = seed("Viewer", "First", "Second")
                val service = swipeService()
                service.submitAction(viewer, service.dealtRequest(viewer, first, SwipeAction.PASS, UUID.randomUUID()))
                service.submitAction(viewer, service.dealtRequest(viewer, second, SwipeAction.PASS, UUID.randomUUID()))

                val rewound = service.rewind(viewer)
                assertTrue(rewound.rewound)
                assertEquals(second.toString(), rewound.card?.userId)

                val again = service.rewind(viewer)
                assertFalse(again.rewound)
                assertEquals(NOTHING_TO_REWIND, again.code)
                assertEquals(listOf("pass"), dataSource.liveActionsOf(viewer, first))
            }
        }

        "rewind refuses a decision older than 24 hours" {
            runBlocking {
                val (viewer, target) = seed("Viewer", "Target")
                val service = swipeService()
                service.submitAction(viewer, service.dealtRequest(viewer, target, SwipeAction.PASS, UUID.randomUUID()))
                dataSource.exec("UPDATE swipe_actions SET created_at = ? WHERE actor_user_id = ?", Timestamp.from(Instant.now().minus(Duration.ofHours(25))), viewer)

                val response = service.rewind(viewer)

                assertFalse(response.rewound)
                assertEquals(NOTHING_TO_REWIND, response.code)
                assertEquals(listOf("pass"), dataSource.liveActionsOf(viewer, target))
            }
        }

        "rewind never takes back a like delivered from Psync" {
            runBlocking {
                val (viewer, partner, target) = seed("Viewer", "Partner", "Target")
                val linkId = UUID.randomUUID()
                dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", linkId, viewer, partner)
                val sessionId = UUID.randomUUID()
                dataSource.exec(
                    "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at) VALUES (?, ?, ?, 'completed', 10, now() + interval '1 day')",
                    sessionId,
                    linkId,
                    viewer,
                )
                dataSource.exec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, psync_session_id) VALUES (?, ?, ?, 'like', ?)",
                    UUID.randomUUID(),
                    viewer,
                    target,
                    sessionId,
                )

                val response = swipeService().rewind(viewer)

                assertFalse(response.rewound)
                assertEquals(listOf("like"), dataSource.liveActionsOf(viewer, target))
            }
        }

        // --- Deck pruning ---------------------------------------------------------------------------

        "pruning deletes only deck sessions well past the card-token window" {
            runBlocking {
                val (viewer, target) = seed("Viewer", "Target")
                val now = Instant.now()
                // Dealt four days ago (prunable), and two hours ago (a queued swipe may still need it).
                swipeService(Clock.fixed(now.minus(Duration.ofDays(4)), ZoneOffset.UTC)).queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                val fresh = swipeService(Clock.fixed(now.minus(Duration.ofHours(2)), ZoneOffset.UTC)).dealtRequest(viewer, target, SwipeAction.LIKE, UUID.randomUUID())
                assertEquals(2, dataSource.count("SELECT count(*) FROM swipe_deck_sessions"))

                val deleted = SwipeDeckPruner(dataSource, clock = Clock.fixed(now, ZoneOffset.UTC), batchSize = 1).prune()

                assertEquals(1, deleted)
                assertEquals(1, dataSource.count("SELECT count(*) FROM swipe_deck_sessions"))
                assertEquals(0, dataSource.count("SELECT count(*) FROM swipe_deck_cards c LEFT JOIN swipe_deck_sessions s ON s.id = c.deck_session_id WHERE s.id IS NULL"))
                // The surviving session's card still works.
                assertTrue(swipeService().submitAction(viewer, fresh).recorded)
            }
        }

        // --- Viewed Me from Swipe -------------------------------------------------------------------

        "a profile opened from Swipe records no Viewed Me row; from the Grid it does" {
            runBlocking {
                val (viewer, dealt, gridOnly) = seed("Viewer", "Dealt", "GridOnly")
                swipeService().queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                // Only Dealt was dealt: take GridOnly out of the deck cards to model "never dealt".
                dataSource.exec("DELETE FROM swipe_deck_cards WHERE target_user_id = ?", gridOnly)
                val activity =
                    ActivityService(
                        JdbcActivityRepository(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                        ),
                    )
                val profiles =
                    ProfileService(
                        repository = JdbcProfileRepository(dataSource),
                        activityService = activity,
                        recentlyDealtLookup = JdbcRecentlyDealtLookup(dataSource),
                        unmatchLookup = JdbcUnmatchLookup(dataSource),
                    )

                profiles.getPublicProfile(viewer, dealt, fromSwipe = true)
                assertEquals(0, dataSource.profileViews(viewer, dealt))

                // A "from Swipe" claim for someone never dealt is ignored: the view is recorded.
                profiles.getPublicProfile(viewer, gridOnly, fromSwipe = true)
                assertEquals(1, dataSource.profileViews(viewer, gridOnly))

                // The same dealt person opened from the Grid counts.
                profiles.getPublicProfile(viewer, dealt)
                assertEquals(1, dataSource.profileViews(viewer, dealt))
            }
        }

        // AC-3 (Activity comb A8): Psync is a swipe deck, so a card opened from it is not a visit either, for
        // both partners; otherwise two views minutes apart would tell the target the couple is weighing them.
        "a profile opened from the Psync deck records no Viewed Me row, for either partner; off the deck it does" {
            runBlocking {
                val (a, b, card, mini, offDeck) = seed("Ava", "Ben", "Card", "Mini", "OffDeck")
                val (outsider) = seed("Outsider")
                dataSource.seedPsyncCard(a, b, card, partnerMini = mini)
                val profiles =
                    ProfileService(
                        repository = JdbcProfileRepository(dataSource),
                        activityService =
                            ActivityService(
                                JdbcActivityRepository(
                                    dataSource,
                                    contactBlockTokens =
                                        com.pynapli.server.contactblocks.ContactBlockTokens
                                            .localDevelopment(),
                                ),
                            ),
                        recentlyDealtLookup = JdbcRecentlyDealtLookup(dataSource),
                        unmatchLookup = JdbcUnmatchLookup(dataSource),
                    )

                for (partner in listOf(a, b)) {
                    profiles.getPublicProfile(partner, card, fromSwipe = true)
                    profiles.getPublicProfile(partner, mini, fromSwipe = true)
                    assertEquals(0, dataSource.profileViews(partner, card), "the card, opened by a partner")
                    assertEquals(0, dataSource.profileViews(partner, mini), "the card's partner mini, opened by a partner")
                }

                // A "from Swipe" claim for someone on no deck of the viewer's is ignored: the view is recorded.
                profiles.getPublicProfile(a, offDeck, fromSwipe = true)
                assertEquals(1, dataSource.profileViews(a, offDeck))

                // Someone outside the session opening that card leaves a view.
                profiles.getPublicProfile(outsider, card, fromSwipe = true)
                assertEquals(1, dataSource.profileViews(outsider, card))
            }
        }

        "an unmatched pair can't message from each other's profile" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                swipe.unmatch(a, UnmatchRequestDto(b.toString()))
                val profiles =
                    ProfileService(
                        repository = JdbcProfileRepository(dataSource),
                        unmatchLookup = JdbcUnmatchLookup(dataSource),
                    )

                assertFalse(profiles.getPublicProfile(b, a).allowGridMessages)
                assertNull(profiles.getPublicProfile(b, a).messagingUnavailableReason)
            }
        }
    })

private fun DataSource.exec(
    sql: String,
    vararg args: Any?,
) {
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            args.forEachIndexed { index, value -> s.setObject(index + 1, value) }
            s.executeUpdate()
        }
    }
}

private fun DataSource.count(sql: String): Int =
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

private fun DataSource.liveActionsOf(
    actor: UUID,
    target: UUID,
): List<String> =
    connection.use { c ->
        c.prepareStatement("SELECT action FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL").use { s ->
            s.setObject(1, actor)
            s.setObject(2, target)
            s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

/** An active Psync session of linked [a] and [b] whose deck holds one card, [target], showing [partnerMini]. */
private fun DataSource.seedPsyncCard(
    a: UUID,
    b: UUID,
    target: UUID,
    partnerMini: UUID,
) {
    val linkId = UUID.randomUUID()
    exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", linkId, a, b)
    val sessionId = UUID.randomUUID()
    exec(
        "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
            "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
        sessionId,
        linkId,
        a,
    )
    exec(
        "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
            "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
        sessionId,
        a,
        sessionId,
        b,
    )
    exec(
        "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
            "VALUES (?, ?, 0, ?, 'card-token-hash', ?::jsonb)",
        UUID.randomUUID(),
        sessionId,
        target,
        """{"linkedPartner":{"userId":"$partnerMini"}}""",
    )
}

private fun DataSource.profileViews(
    viewer: UUID,
    target: UUID,
): Int =
    connection.use { c ->
        c.prepareStatement("SELECT count(*) FROM activity_events WHERE event_type = 'profile_view' AND actor_user_id = ? AND recipient_user_id = ?").use { s ->
            s.setObject(1, viewer)
            s.setObject(2, target)
            s.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }
