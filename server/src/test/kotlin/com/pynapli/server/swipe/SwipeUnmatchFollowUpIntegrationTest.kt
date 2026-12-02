package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityException
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessageBroadcaster
import com.pynapli.server.messaging.MessageRealtimeDelta
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.psync.psyncAlreadySettledTargets
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.subscriptions.LinkedPartnerSubscriptionRecord
import com.pynapli.server.subscriptions.StoredEntitlementRecord
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.UnmatchRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-1 review follow-ups on unmatch, against the real database: groups stay open for the third person,
 * queued pushes are skipped, every conversation action and realtime hint respects the unmatch, late
 * side effects can't bring the match back, decks exclude the pair with no pass written, "liked you
 * together" rows, flirts and album requests, Viewed Me's shown partner, the solo rewind bound, and a
 * card already used.
 */
class SwipeUnmatchFollowUpIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun swipeService() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
            )

        fun messagingService(broadcaster: MessageBroadcaster? = null) =
            MessagingService(
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                ),
                blockRepository = JdbcBlockRepository(dataSource),
                messageBroadcaster = broadcaster,
                unmatchLookup = JdbcUnmatchLookup(dataSource),
            )

        // [selectViewer]: a Select member sees every liker (Free reveals only the newest; the rest are gated).
        fun activityService(
            withUnmatchLookup: Boolean = true,
            selectViewer: UUID? = null,
        ) = ActivityService(
            JdbcActivityRepository(
                dataSource,
                contactBlockTokens =
                    com.pynapli.server.contactblocks.ContactBlockTokens
                        .localDevelopment(),
            ),
            blockRepository = JdbcBlockRepository(dataSource),
            unmatchLookup = if (withUnmatchLookup) JdbcUnmatchLookup(dataSource) else null,
            subscriptionService = selectViewer?.let { SubscriptionService(SelectOnlySubscriptions(it)) },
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

        /** The direct conversation holding exactly [viewer] and [other], opened as a match would. */
        suspend fun MessagingService.directConversation(
            viewer: UUID,
            other: UUID,
        ): String {
            openMatchConversation(viewer, other)
            val pair = setOf(viewer.toString(), other.toString())
            return listConversations(viewer)
                .items
                .single { item -> item.participants.map { it.userId }.toSet() == pair }
                .conversationId
        }

        /** A and B linked; A matched with T, and A's conversation with T holds B (brought in by A); B matched with T. */
        suspend fun psyncGroup(): PsyncGroup {
            val (a, b, t) = seed("Avery", "Blake", "Taylor")
            dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", UUID.randomUUID(), a, b)
            val swipe = swipeService()
            match(swipe, a, t)
            match(swipe, b, t)
            val messaging = messagingService()
            val group = messaging.directConversation(a, t)
            val groupId = UUID.fromString(group)
            dataSource.exec(
                "INSERT INTO conversation_participants (conversation_id, user_id, invitation_status, invited_by_user_id) VALUES (?, ?, 'active', ?)",
                groupId,
                b,
                a,
            )
            dataSource.exec("UPDATE conversations SET kind = 'group' WHERE id = ?", groupId)
            messaging.sendMessage(a, group, SendMessageRequestDto(body = "Hi both"))
            return PsyncGroup(a, b, t, swipe, messaging, group)
        }

        // --- Groups: a third person's chat stays open -----------------------------------------------

        "the partner who unmatches leaves the shared group, and the matched pair keep their chat" {
            runBlocking {
                val g = psyncGroup()
                val pairChat = g.messaging.directConversation(g.b, g.t)

                g.swipe.unmatch(g.b, UnmatchRequestDto(g.t.toString()))

                // A and T are still matched: their conversation is listed and open for both.
                assertTrue(
                    g.messaging
                        .listConversations(g.a)
                        .items
                        .any { it.conversationId == g.group },
                )
                assertTrue(
                    g.messaging
                        .listConversations(g.t)
                        .items
                        .any { it.conversationId == g.group },
                )
                g.messaging.sendMessage(g.t, g.group, SendMessageRequestDto(body = "Still here"))
                // B left it, as leaving a group does; B's own chat with T is closed for both.
                assertEquals(1, dataSource.count("SELECT count(*) FROM conversation_participants WHERE conversation_id = '${g.group}' AND user_id = '${g.b}' AND left_at IS NOT NULL"))
                assertTrue(
                    g.messaging
                        .listConversations(g.b)
                        .items
                        .none { it.conversationId == g.group || it.conversationId == pairChat },
                )
                assertTrue(
                    g.messaging
                        .listConversations(g.t)
                        .items
                        .none { it.conversationId == pairChat },
                )
                assertFailsWith<MessagingException> { g.messaging.sendMessage(g.t, pairChat, SendMessageRequestDto(body = "Hello?")) }
            }
        }

        "when the matched person unmatches the invited partner, the partner leaves, not the matched person" {
            runBlocking {
                val g = psyncGroup()

                g.swipe.unmatch(g.t, UnmatchRequestDto(g.b.toString()))

                assertEquals(1, dataSource.count("SELECT count(*) FROM conversation_participants WHERE conversation_id = '${g.group}' AND user_id = '${g.b}' AND left_at IS NOT NULL"))
                assertEquals(1, dataSource.count("SELECT count(*) FROM conversation_participants WHERE conversation_id = '${g.group}' AND user_id = '${g.t}' AND left_at IS NULL"))
                g.messaging.sendMessage(g.a, g.group, SendMessageRequestDto(body = "Just us"))
                assertTrue(
                    g.messaging
                        .listConversations(g.t)
                        .items
                        .any { it.conversationId == g.group },
                )
            }
        }

        "an unmatched partner is never brought into a conversation with the person they unmatched" {
            runBlocking {
                val (a, b, t) = seed("Avery", "Blake", "Taylor")
                dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", UUID.randomUUID(), a, b)
                dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", UUID.randomUUID(), b, a)
                val swipe = swipeService()
                match(swipe, a, t)
                match(swipe, b, t)
                swipe.unmatch(t, UnmatchRequestDto(b.toString()))
                val messaging = messagingService()
                val chat = messaging.directConversation(a, t)

                assertNull(messaging.markConversationRead(a, chat).partnerOffers?.bringPartner)
                assertFailsWith<MessagingException> { messaging.inviteLinkedPartnerToConversation(a, chat) }
            }
        }

        // --- Queued pushes --------------------------------------------------------------------------

        "a match push parked for quiet hours is skipped by the unmatch and never sent" {
            runBlocking {
                val (a, b, other) = seed("Avery", "Blake", "Other")
                val swipe = swipeService()
                match(swipe, a, b)
                val matchId = dataSource.matchIdBetween(a, b)
                val parked = UUID.randomUUID()
                val unrelated = UUID.randomUUID()
                dataSource.insertPendingPush(parked, recipient = a, actor = b, kind = "match", subject = matchId, parkedForQuietHours = true)
                dataSource.insertPendingPush(UUID.randomUUID(), recipient = b, actor = a, kind = "message", subject = UUID.randomUUID(), parkedForQuietHours = false)
                dataSource.insertPendingPush(unrelated, recipient = a, actor = other, kind = "flirt", subject = other, parkedForQuietHours = false)

                swipe.unmatch(b, UnmatchRequestDto(a.toString()))

                assertEquals("skipped", dataSource.pushStatus(parked))
                assertEquals(
                    0,
                    dataSource.count("SELECT count(*) FROM notification_outbox WHERE status = 'pending' AND actor_user_id IN ('$a', '$b') AND recipient_user_id IN ('$a', '$b')"),
                )
                // Someone else's push to the same person is untouched.
                assertEquals("pending", dataSource.pushStatus(unrelated))
            }
        }

        // --- Conversation actions and realtime ------------------------------------------------------

        "no conversation action and no realtime hint reaches an unmatched pair" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                val broadcaster = MessageBroadcaster()
                val messaging = messagingService(broadcaster)
                val chat = messaging.directConversation(a, b)
                val message = messaging.sendMessage(b, chat, SendMessageRequestDto(body = "Hi"))
                swipe.unmatch(a, UnmatchRequestDto(b.toString()))

                val deltas = CopyOnWriteArrayList<MessageRealtimeDelta>()
                val collector = launch(Dispatchers.Unconfined) { broadcaster.deltas.collect { deltas += it } }
                try {
                    // A match conversation opened late (a side effect) hints nobody.
                    messaging.openMatchConversation(a, b)
                    assertFailsWith<MessagingException> { messaging.markConversationRead(a, chat) }
                    assertFailsWith<MessagingException> { messaging.markConversationRead(b, chat) }
                    assertFailsWith<MessagingException> { messaging.setConversationExpiry(b, chat, 3600) }
                    assertFailsWith<MessagingException> { messaging.deleteOwnMessage(b, message.messageId) }
                    assertFailsWith<MessagingException> { messaging.revealMessageMedia(a, message.messageId) }
                    assertTrue(deltas.isEmpty(), "no realtime hint after the unmatch: $deltas")
                } finally {
                    collector.cancel()
                }
                assertEquals(0, dataSource.count("SELECT count(*) FROM message_media_reveals"))
                assertEquals(0, dataSource.count("SELECT count(*) FROM messages WHERE conversation_id = '$chat' AND deleted_at IS NOT NULL"))
            }
        }

        // --- Late side effects ----------------------------------------------------------------------

        "a match side effect claimed before the unmatch and delivered after it brings nothing back" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                val matchId = dataSource.matchIdBetween(a, b)
                swipe.unmatch(a, UnmatchRequestDto(b.toString()))
                // No unmatch check in Activity here: the liveness check alone must hold.
                val activity = activityService(withUnmatchLookup = false)
                val messaging = messagingService()
                val delivery =
                    MatchSideEffectDelivery(activity, null, messaging.matchConversationOpener, JdbcMatchSideEffectLiveness(dataSource))
                val conversationsBefore = dataSource.count("SELECT count(*) FROM conversations")

                delivery.deliver(MatchSideEffect(id = UUID.randomUUID(), kind = MatchSideEffectKind.MATCH, actorUserId = a, targetUserId = b, matchId = matchId))
                delivery.deliver(
                    MatchSideEffect(id = UUID.randomUUID(), kind = MatchSideEffectKind.SWIPE_INTEREST, actorUserId = a, targetUserId = b, eventType = "swipe_like"),
                )

                assertEquals(0, dataSource.count("SELECT count(*) FROM activity_events WHERE event_type IN ('match', 'swipe_like') AND deleted_at IS NULL"))
                assertEquals(conversationsBefore, dataSource.count("SELECT count(*) FROM conversations"))
                assertEquals(0, dataSource.countMatchesBetween(a, b))
            }
        }

        // --- Decks without a pass -------------------------------------------------------------------

        "an unmatch writes no pass, and neither person is dealt the other in Swipe or Psync afterwards" {
            runBlocking {
                val (a, b, partner) = seed("Avery", "Blake", "Partner")
                val swipe = swipeService()
                match(swipe, a, b)
                swipe.unmatch(b, UnmatchRequestDto(a.toString()))
                assertEquals(0, dataSource.count("SELECT count(*) FROM swipe_actions WHERE action = 'pass'"))

                // Even with no live decision left between them (pass recycling, a support fix), the unmatch
                // alone keeps them apart.
                dataSource.exec("DELETE FROM swipe_actions WHERE actor_user_id IN (?, ?)", a, b)
                assertTrue(swipe.queryDeck(a, SwipeDeckRequestDto(limit = 5)).items.none { it.userId == b.toString() })
                assertTrue(swipe.queryDeck(b, SwipeDeckRequestDto(limit = 5)).items.none { it.userId == a.toString() })
                assertTrue(b in dataSource.psyncAlreadySettledTargets(listOf(a, partner), listOf(b)))
                assertTrue(a in dataSource.psyncAlreadySettledTargets(listOf(partner, b), listOf(a)))
            }
        }

        // --- Psync "liked you together" -------------------------------------------------------------

        "a liked-you-together row stops naming the partner the recipient unmatched" {
            runBlocking {
                val (a, b, t) = seed("Avery", "Blake", "Taylor")
                val swipe = swipeService()
                match(swipe, b, t)
                val session = UUID.randomUUID().toString()
                // A's like on T, made together with B (whose own like on T is hidden by the unmatch).
                dataSource.exec(
                    "INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type, metadata) " +
                        "VALUES (?, ?, ?, 'swipe_like', jsonb_build_object('pairUserId', ?::text, 'pairSessionId', ?::text))",
                    UUID.randomUUID(),
                    t,
                    a,
                    b.toString(),
                    session,
                )
                dataSource.exec(
                    "INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type, metadata) " +
                        "VALUES (?, ?, ?, 'swipe_like', jsonb_build_object('pairUserId', ?::text, 'pairSessionId', ?::text))",
                    UUID.randomUUID(),
                    t,
                    b,
                    a.toString(),
                    session,
                )
                val activity = activityService(selectViewer = t)
                val before = activity.listActivity(t, tabText = "flirts").items
                // The two likes show as ONE "liked you together" card (one of them as actor, the other as pair).
                val together = before.single()
                assertEquals(setOf(a.toString(), b.toString()), setOf(together.actorUserId, together.pairUserId))

                swipe.unmatch(t, UnmatchRequestDto(b.toString()))

                val after = activity.listActivity(t, tabText = "flirts").items
                assertTrue(after.none { it.actorUserId == b.toString() })
                assertNull(after.single { it.actorUserId == a.toString() }.pairUserId)
            }
        }

        // --- Flirts and album requests --------------------------------------------------------------

        "an unmatched pair can't flirt or request each other's album" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val swipe = swipeService()
                match(swipe, a, b)
                swipe.unmatch(a, UnmatchRequestDto(b.toString()))
                val activity = activityService()

                assertEquals("FLIRT_NOT_ALLOWED", assertFailsWith<ActivityException> { activity.sendFlirt(b, a) }.code)
                assertEquals("FLIRT_NOT_ALLOWED", assertFailsWith<ActivityException> { activity.sendFlirt(a, b) }.code)
                assertEquals("ALBUM_REQUEST_NOT_ALLOWED", assertFailsWith<ActivityException> { activity.requestAlbumAccess(b, a) }.code)
                assertEquals(0, dataSource.count("SELECT count(*) FROM activity_events WHERE event_type IN ('flirt', 'album_request')"))
            }
        }

        // --- Viewed Me: the partner actually shown --------------------------------------------------

        "Viewed Me from Swipe covers a partner only when their mini was on the card" {
            runBlocking {
                val (viewer, owner, partner) = seed("Viewer", "Owner", "Partner")
                dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", UUID.randomUUID(), owner, partner)
                dataSource.exec("INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())", UUID.randomUUID(), partner, owner)
                val lookup = JdbcRecentlyDealtLookup(dataSource)

                // The owner hides their partner: the card carries no mini, so the partner is not covered.
                dataSource.exec("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id IN (?, ?)", owner, partner)
                swipeService().queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                dataSource.exec("DELETE FROM swipe_deck_cards WHERE target_user_id = ?", partner)
                assertEquals(0, dataSource.count("SELECT count(*) FROM swipe_deck_cards WHERE viewer_user_id = '$viewer' AND shown_partner_user_id IS NOT NULL"))
                assertFalse(lookup.wasRecentlyDealt(viewer, partner))

                // Shown publicly: whoever's mini was on a card is covered, even without a card of their own.
                dataSource.exec("UPDATE discovery_settings SET partner_visibility = 'public' WHERE user_id IN (?, ?)", owner, partner)
                swipeService().queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
                val shown =
                    dataSource.uuidOrNull(
                        "SELECT shown_partner_user_id FROM swipe_deck_cards WHERE viewer_user_id = '$viewer' AND shown_partner_user_id IS NOT NULL LIMIT 1",
                    )
                assertNotNull(shown)
                assertTrue(shown == owner || shown == partner)
                dataSource.exec("DELETE FROM swipe_deck_cards WHERE target_user_id = ?", shown)
                assertTrue(lookup.wasRecentlyDealt(viewer, shown))
            }
        }

        // --- Rewind: the most recent SOLO decision --------------------------------------------------

        "a Psync-delivered like doesn't stop the user rewinding their last solo swipe" {
            runBlocking {
                val (viewer, partner, soloTarget, psyncTarget) = seed("Viewer", "Partner", "Solo", "Psync")
                val service = swipeService()
                service.submitAction(viewer, service.dealtRequest(viewer, soloTarget, SwipeAction.PASS, UUID.randomUUID()))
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
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, psync_session_id, created_at) VALUES (?, ?, ?, 'like', ?, now() + interval '1 second')",
                    UUID.randomUUID(),
                    viewer,
                    psyncTarget,
                    sessionId,
                )

                val response = service.rewind(viewer)

                assertTrue(response.rewound)
                assertEquals(soloTarget.toString(), response.card?.userId)
                // The Psync-delivered like itself stays.
                assertEquals(1, dataSource.count("SELECT count(*) FROM swipe_actions WHERE target_user_id = '$psyncTarget' AND rewound_at IS NULL"))
            }
        }

        // --- A card already used --------------------------------------------------------------------

        "a second swipe on a card already used answers SWIPE_CARD_ALREADY_USED" {
            runBlocking {
                val (viewer, target) = seed("Viewer", "Target")
                val service = swipeService()
                val request = service.dealtRequest(viewer, target, SwipeAction.LIKE, UUID.randomUUID())
                service.submitAction(viewer, request)

                val error =
                    assertFailsWith<SwipeException> {
                        service.submitAction(viewer, request.copy(actionId = UUID.randomUUID().toString()))
                    }

                assertEquals(SWIPE_CARD_ALREADY_USED, error.code)
            }
        }
    })

private class PsyncGroup(
    val a: UUID,
    val b: UUID,
    val t: UUID,
    val swipe: SwipeService,
    val messaging: MessagingService,
    val group: String,
)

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

private fun DataSource.matchIdBetween(
    a: UUID,
    b: UUID,
): UUID =
    connection.use { c ->
        c.prepareStatement("SELECT id FROM matches WHERE user_a = LEAST(?::uuid, ?::uuid) AND user_b = GREATEST(?::uuid, ?::uuid)").use { s ->
            s.setObject(1, a)
            s.setObject(2, b)
            s.setObject(3, a)
            s.setObject(4, b)
            s.executeQuery().use { rs ->
                rs.next()
                rs.getObject(1, UUID::class.java)
            }
        }
    }

private fun DataSource.insertPendingPush(
    id: UUID,
    recipient: UUID,
    actor: UUID,
    kind: String,
    subject: UUID,
    parkedForQuietHours: Boolean,
) {
    exec(
        """
        INSERT INTO notification_outbox (
            id, recipient_user_id, actor_user_id, kind, subject_id, idempotency_key, title, body, status, available_at, last_error
        )
        VALUES (?, ?, ?, ?, ?, ?, 'Pynapli', 'Something new', 'pending', now() + (?::int * interval '1 hour'), NULLIF(?::text, ''))
        """.trimIndent(),
        id,
        recipient,
        actor,
        kind,
        subject,
        "test:$id",
        if (parkedForQuietHours) 6 else 0,
        if (parkedForQuietHours) "QUIET_HOURS_ACTIVE" else "",
    )
}

private fun DataSource.uuidOrNull(sql: String): UUID? =
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
        }
    }

private fun DataSource.pushStatus(id: UUID): String =
    connection.use { c ->
        c.prepareStatement("SELECT status FROM notification_outbox WHERE id = ?").use { s ->
            s.setObject(1, id)
            s.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
    }

/** [selectUser] holds an active Select subscription; nobody else has one. */
private class SelectOnlySubscriptions(
    private val selectUser: UUID,
) : SubscriptionRepository {
    override suspend fun findBestActiveOwnSubscription(
        userId: UUID,
        now: Instant,
    ): SubscriptionRecord? =
        if (userId != selectUser) {
            null
        } else {
            SubscriptionRecord(
                subscriptionId = UUID.randomUUID(),
                userId = userId,
                tier = SubscriptionTier.SELECT,
                status = "active",
                currentPeriodStart = now.minusSeconds(86_400),
                currentPeriodEnd = now.plusSeconds(86_400 * 30L),
            )
        }

    override suspend fun findBestActiveLinkedPartnerSubscription(
        userId: UUID,
        now: Instant,
    ): LinkedPartnerSubscriptionRecord? = null

    override suspend fun findBestActiveStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): StoredEntitlementRecord? = null

    override suspend fun consumePineappleLikeInventory(
        userId: UUID,
        now: Instant,
    ): Boolean = false
}
