package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SendTypingIndicatorRequestDto
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * MC-8 (Messages perf):
 *  - M18: the inbox page costs the same number of SQL statements for one row of each shape as for several of each
 *    (a direct match with an unread message, a Psync couple group, a thread with an open partner invite, one the
 *    viewer is only invited to, a chat with a tombstone), for a viewer with a contact-hide token;
 *  - P7: the thread page query walks V197's idx_messages_conversation_page, tombstones included: no Seq Scan on
 *    messages and no Sort, on the first page and on a cursor page;
 *  - the send, typing and delete fan-out leave out a member who left and one only invited (blocks:
 *    GroupFanOutIntegrationTest), and the send and delete fan-out re-read the members after the write, so a member
 *    who leaves between the guard's load and the insert gets no delta and no push.
 */
class MessagingPerfIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val tokens = ContactBlockTokens.localDevelopment()

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun inboxPageQueryCountBounded() =
        runBlocking<Unit> {
            val viewer = person("Viewer")
            // A released hide from someone unrelated: the viewer has a token, so the sort-time query runs too.
            exec(
                "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token, released_at) VALUES (?, ?, ?, ?, now())",
                UUID.randomUUID(),
                person("Former hider"),
                "email-token-${UUID.randomUUID()}",
                tokens.targetToken(viewer),
            )
            seedEveryShape(viewer)

            val one = countingStatements { repository(it).listConversations(viewer, limit = 101, after = null) }
            assertEquals(SHAPES, one.first.size, "one row of each shape is listed")
            assertTrue(one.first.any { it.origin == PSYNC_CONVERSATION_ORIGIN && it.newMatch }, "the Psync group is a rail item")
            assertTrue(one.first.any { it.partnerInvites.isNotEmpty() }, "the open invite is read")
            assertTrue(one.first.any { it.unreadCount == 1 && it.matchedUserId != null }, "the match's unread message is counted")

            repeat(4) { seedEveryShape(viewer) }
            val many = countingStatements { repository(it).listConversations(viewer, limit = 101, after = null) }
            assertEquals(SHAPES * 5, many.first.size)
            assertEquals(one.second, many.second, "the page costs the same however many rows it has")
            assertTrue(one.second <= 16, "a fixed handful of statements (was 7-10 per row): ${one.second}")
        }

    @Test
    fun threadPageQueryWalksTheConversationPageIndex() =
        runBlocking<Unit> {
            val alex = person("Alex")
            val sam = person("Sam")
            val thread = directConversation(alex, sam)
            // Every tenth message a tombstone: the page reads those too, which V7's partial index could not serve.
            bulkMessages(thread, alex, count = 3000)
            repeat(20) { bulkMessages(directConversation(person("Other $it"), person("Peer $it")), sam, count = 400) }
            exec("ANALYZE messages")

            val firstPage = explainPage(alex, thread, before = null)
            val cursorPage = explainPage(alex, thread, before = MessagePageCursor(Instant.now().minusSeconds(1500), UUID.randomUUID()))
            for ((name, plan) in listOf("first page" to firstPage, "cursor page" to cursorPage)) {
                assertTrue("idx_messages_conversation_page" in plan, "$name uses the V197 index:\n$plan")
                assertFalse("Seq Scan on messages" in plan, "$name: no Seq Scan on messages:\n$plan")
                assertFalse(
                    plan.lines().any {
                        it
                            .trim()
                            .removePrefix("->")
                            .trim()
                            .startsWith("Sort")
                    },
                    "$name: no Sort:\n$plan",
                )
            }
        }

    @Test
    fun fanOutAndTypingRecipientsLeaveOutLeftAndInvitedMembers() =
        runBlocking<Unit> {
            val alex = UUID.randomUUID()
            val jo = UUID.randomUUID()
            val sam = UUID.randomUUID()
            val kim = UUID.randomUUID()
            dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
            dataSource.insertDiscoverableUser(jo, "Jo", 34, -79.381, 43.651)
            dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.382, 43.652)
            dataSource.insertDiscoverableUser(kim, "Kim", 32, -79.383, 43.653)
            dataSource.insertActiveProfileLink(userId = alex, linkedUserId = jo)
            dataSource.insertActiveProfileLink(userId = jo, linkedUserId = alex)
            dataSource.insertActiveProfileLink(userId = sam, linkedUserId = kim)
            dataSource.insertActiveProfileLink(userId = kim, linkedUserId = sam)
            val broadcaster = MessageBroadcaster()
            val pushes = RecordingPublisher()
            val service =
                MessagingService(
                    JdbcMessagingRepository(dataSource, contactBlockTokens = tokens),
                    blockRepository = JdbcBlockRepository(dataSource),
                    notificationPublisher = pushes,
                    messageBroadcaster = broadcaster,
                )
            val conversationId =
                service
                    .createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                    .conversation
                    .conversationId
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "Hi Alex"))
            // Jo is brought in and then leaves; Kim is invited and never answers.
            service.inviteLinkedPartnerToConversation(alex, conversationId)
            service.acceptPartnerInvite(jo, conversationId)
            service.acceptPartnerInvite(sam, conversationId)
            service.inviteLinkedPartnerToConversation(sam, conversationId)
            service.leaveConversation(jo, conversationId)

            suspend fun fanOut(
                type: String,
                action: suspend () -> Unit,
            ): Pair<Set<UUID>, Set<UUID>> {
                val deltas = mutableListOf<MessageRealtimeDelta>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.deltas.collect { deltas += it } }
                pushes.events.clear()
                action()
                delay(300)
                collector.cancel()
                return deltas.filter { it.type == type }.map { it.recipientUserId }.toSet() to
                    pushes.events
                        .filter { it.kind == NotificationKind.MESSAGE }
                        .map { it.recipientUserId }
                        .toSet()
            }

            var sent: String? = null
            val send =
                fanOut(MessageDeltaType.MESSAGE_CREATED) {
                    sent = service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Still us")).messageId
                }
            assertEquals(setOf(alex, sam) to setOf(sam), send, "the delta to the members still in it, the push to the others")
            val typing =
                fanOut(MessageDeltaType.TYPING_STARTED) {
                    service.sendTypingIndicator(alex, conversationId, SendTypingIndicatorRequestDto(isTyping = true))
                }
            assertEquals(setOf(sam), typing.first, "typing reaches the active others only")
            val deleted = fanOut(MessageDeltaType.MESSAGE_DELETED) { service.deleteOwnMessage(alex, requireNotNull(sent)) }
            assertEquals(setOf(alex, sam), deleted.first)
        }

    @Test
    fun fanOutRereadsMembersAfterTheWrite() =
        runBlocking<Unit> {
            val alex = UUID.randomUUID()
            val jo = UUID.randomUUID()
            val sam = UUID.randomUUID()
            val kim = UUID.randomUUID()
            dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
            dataSource.insertDiscoverableUser(jo, "Jo", 34, -79.381, 43.651)
            dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.382, 43.652)
            dataSource.insertDiscoverableUser(kim, "Kim", 32, -79.383, 43.653)
            dataSource.insertActiveProfileLink(userId = alex, linkedUserId = jo)
            dataSource.insertActiveProfileLink(userId = jo, linkedUserId = alex)
            val broadcaster = MessageBroadcaster()
            val pushes = RecordingPublisher()
            val repository = LeaveBeforeWrite(JdbcMessagingRepository(dataSource, contactBlockTokens = tokens))
            val service =
                MessagingService(
                    repository,
                    blockRepository = JdbcBlockRepository(dataSource),
                    notificationPublisher = pushes,
                    messageBroadcaster = broadcaster,
                )

            // Two group chats with Jo in each: Alex and Sam's for the send, Alex and Kim's for the delete.
            suspend fun groupWithJo(
                other: UUID,
                name: String,
            ): String {
                val request = CreateDirectConversationRequestDto(targetUserId = other.toString(), origin = "grid")
                val id = service.createDirectConversation(alex, request).conversation.conversationId
                service.sendMessage(alex, id, SendMessageRequestDto(body = "Hi $name"))
                service.sendMessage(other, id, SendMessageRequestDto(body = "Hi Alex"))
                service.inviteLinkedPartnerToConversation(alex, id)
                service.acceptPartnerInvite(jo, id)
                service.acceptPartnerInvite(other, id)
                return id
            }
            val conversationId = groupWithJo(sam, "Sam")
            val deleteConversationId = groupWithJo(kim, "Kim")
            val kept = service.sendMessage(alex, deleteConversationId, SendMessageRequestDto(body = "Before Jo goes")).messageId

            suspend fun recipients(action: suspend () -> Unit): Pair<Set<UUID>, Set<UUID>> {
                val deltas = mutableListOf<MessageRealtimeDelta>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.deltas.collect { deltas += it } }
                pushes.events.clear()
                action()
                delay(300)
                collector.cancel()
                return deltas.map { it.recipientUserId }.toSet() to
                    pushes.events
                        .filter { it.kind == NotificationKind.MESSAGE }
                        .map { it.recipientUserId }
                        .toSet()
            }

            // Jo is still an active member when the send loads the members, and leaves just before the insert.
            repository.leaveBeforeNextWrite = jo
            val send = recipients { service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Just us")) }
            assertEquals(null, repository.leaveBeforeNextWrite, "the leave ran inside the send")
            assertFalse(jo in send.first, "no delta to the member who left before the insert: ${send.first}")
            assertFalse(jo in send.second, "no push to the member who left before the insert")
            assertEquals(setOf(sam), send.second, "the push still reaches the members still in it")

            // The same for a delete: Jo leaves Alex and Kim's chat between the delete's guard and the delete itself.
            repository.leaveBeforeNextWrite = jo
            val deleted = recipients { service.deleteOwnMessage(alex, kept) }
            assertEquals(null, repository.leaveBeforeNextWrite, "the leave ran inside the delete")
            assertEquals(setOf(alex, kim), deleted.first, "the delete delta to the members still in it, not to Jo")
        }

    /** A leave that commits after the action loaded the members and before its write (the send's or the delete's). */
    private class LeaveBeforeWrite(
        private val delegate: MessagingRepository,
    ) : MessagingRepository by delegate {
        var leaveBeforeNextWrite: UUID? = null

        private suspend fun leaveIfArmed(conversationId: UUID) {
            val leaver = leaveBeforeNextWrite ?: return
            leaveBeforeNextWrite = null
            check(delegate.leaveConversation(leaver, conversationId)) { "the armed leave must commit" }
        }

        override suspend fun sendMessage(
            userId: UUID,
            conversationId: UUID,
            body: String,
            moderationStatus: String,
            bodyFingerprint: String?,
            safetyReason: String?,
            clientIdempotencyKey: String?,
            messageIdFactory: () -> UUID,
        ): MessageRecord? {
            leaveIfArmed(conversationId)
            return delegate.sendMessage(
                userId,
                conversationId,
                body,
                moderationStatus,
                bodyFingerprint,
                safetyReason,
                clientIdempotencyKey,
                messageIdFactory,
            )
        }

        override suspend fun deleteOwnMessage(
            userId: UUID,
            messageId: UUID,
        ): MessageRecord? {
            delegate.findMessageConversationId(userId, messageId)?.let { leaveIfArmed(it) }
            return delegate.deleteOwnMessage(userId, messageId)
        }
    }

    private class RecordingPublisher : NotificationPublisher {
        val events = mutableListOf<NotificationEventDraft>()

        override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
            events += notification
            return null
        }
    }

    private fun repository(source: DataSource) = JdbcMessagingRepository(source, contactBlockTokens = tokens)

    /** One conversation of each inbox shape for [viewer]; [SHAPES] of them. */
    private fun seedEveryShape(viewer: UUID) {
        // A direct match with an unread message from the other person.
        val match = person("Match")
        insertMatch(viewer, match)
        message(directConversation(match, viewer), match, "Hey")
        // A Psync couple group with the viewer as the target, matched with both partners, still empty.
        val one = person("Partner")
        val two = person("Partner")
        insertMatch(viewer, one)
        insertMatch(viewer, two)
        val group = conversation("group", "psync", viewer, listOf(viewer, one, two))
        // Low/high in Postgres's uuid order (Java's UUID.compareTo is signed, so it can disagree).
        exec(
            "INSERT INTO psync_match_conversations (conversation_id, partner_low_user_id, partner_high_user_id, target_user_id) " +
                "VALUES (?, LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
            group,
            one,
            two,
            one,
            two,
            viewer,
        )
        // The viewer's chat with an open invite of their partner, who is invited but not in yet.
        val friend = person("Friend")
        val partner = person("Partner")
        val invited = directConversation(viewer, friend)
        message(invited, viewer, "Bring them")
        participant(invited, partner, status = "invited", invitedBy = viewer)
        invite(invited, inviter = viewer, invitee = partner)
        // A chat the viewer is only invited to (RT-1: nothing unread, the sort time is the invite).
        val host = person("Host")
        val guest = person("Guest")
        val hosted = directConversation(host, guest)
        message(hosted, host, "Before you")
        participant(hosted, viewer, status = "invited", invitedBy = host)
        invite(hosted, inviter = host, invitee = viewer)
        // A plain chat whose newest message is a tombstone.
        val chat = directConversation(viewer, person("Chat"))
        message(chat, viewer, "Kept")
        exec("UPDATE messages SET deleted_at = now() WHERE id = ?", message(chat, viewer, "Deleted"))
    }

    /** Runs [block] on a DataSource whose connections count every statement they prepare or create. */
    private suspend fun <T> countingStatements(block: suspend (DataSource) -> T): Pair<T, Int> {
        val statements = AtomicInteger()
        val counting =
            object : DataSource by dataSource {
                override fun getConnection(): Connection {
                    val inner = dataSource.connection
                    return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                        if (method.name in STATEMENT_METHODS) statements.incrementAndGet()
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (error: InvocationTargetException) {
                            throw error.targetException
                        }
                    } as Connection
                }
            }
        val result = block(counting)
        return result to statements.get()
    }

    /** EXPLAIN of the thread page query (buildMessagePageQuery), bound as loadMessages binds it. */
    private fun explainPage(
        viewer: UUID,
        conversationId: UUID,
        before: MessagePageCursor?,
    ): String =
        dataSource.connection.use { connection ->
            connection.prepareStatement("EXPLAIN " + buildMessagePageQuery(before)).use { statement ->
                var index = 1
                statement.setObject(index++, viewer)
                statement.setObject(index++, viewer)
                statement.setString(index++, "")
                statement.setObject(index++, conversationId)
                statement.setObject(index++, viewer)
                statement.setObject(index++, viewer)
                statement.setString(index++, "")
                statement.setObject(index++, viewer)
                if (before != null) {
                    statement.setTimestamp(index++, java.sql.Timestamp.from(before.createdAt))
                    statement.setObject(index++, before.messageId)
                }
                statement.setInt(index, 51)
                statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) }.joinToString("\n") }
            }
        }

    private fun bulkMessages(
        conversationId: UUID,
        sender: UUID,
        count: Int,
    ) = exec(
        """
        INSERT INTO messages (id, conversation_id, sender_user_id, body, created_at, deleted_at)
        SELECT gen_random_uuid(), ?, ?, 'message ' || g, now() - make_interval(secs => g),
               CASE WHEN g % 10 = 0 THEN now() END
        FROM generate_series(1, ?) AS g
        """.trimIndent(),
        conversationId,
        sender,
        count,
    )

    private fun person(name: String): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        exec(
            "INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status) VALUES (?, ?, 'approved', 'visible')",
            id,
            name,
        )
        exec("INSERT INTO discovery_settings (user_id) VALUES (?)", id)
        return id
    }

    private fun insertMatch(
        a: UUID,
        b: UUID,
    ) = exec(
        "INSERT INTO matches (id, user_a, user_b) VALUES (?, LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid))",
        UUID.randomUUID(),
        a,
        b,
        a,
        b,
    )

    private fun directConversation(
        creator: UUID,
        other: UUID,
    ): UUID {
        val id = conversation("direct", "grid", creator, listOf(creator, other))
        exec(
            "INSERT INTO direct_conversations (conversation_id, user_a_id, user_b_id) " +
                "VALUES (?, LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid))",
            id,
            creator,
            other,
            creator,
            other,
        )
        return id
    }

    private fun conversation(
        kind: String,
        origin: String,
        creator: UUID,
        members: List<UUID>,
    ): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO conversations (id, kind, origin, created_by_user_id) VALUES (?, ?, ?, ?)", id, kind, origin, creator)
        members.forEach { participant(id, it) }
        return id
    }

    private fun participant(
        conversationId: UUID,
        userId: UUID,
        status: String = "active",
        invitedBy: UUID? = null,
    ) = exec(
        "INSERT INTO conversation_participants (conversation_id, user_id, invitation_status, invited_by_user_id, invited_at) " +
            "VALUES (?, ?, ?, ?, CASE WHEN ?::uuid IS NULL THEN NULL ELSE now() END)",
        conversationId,
        userId,
        status,
        invitedBy,
        invitedBy,
    )

    private fun invite(
        conversationId: UUID,
        inviter: UUID,
        invitee: UUID,
    ) = exec(
        "INSERT INTO partner_chat_invites (id, thread_id, inviter_user_id, invited_partner_user_id) VALUES (?, ?, ?, ?)",
        UUID.randomUUID(),
        conversationId,
        inviter,
        invitee,
    )

    private fun message(
        conversationId: UUID,
        sender: UUID,
        body: String,
    ): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO messages (id, conversation_id, sender_user_id, body) VALUES (?, ?, ?, ?)", id, conversationId, sender, body)
        exec("UPDATE conversations SET updated_at = now() WHERE id = ?", conversationId)
        return id
    }

    private fun exec(
        sql: String,
        vararg params: Any?,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.execute()
            }
        }
    }

    private companion object {
        const val SHAPES = 5
        val STATEMENT_METHODS = setOf("prepareStatement", "createStatement", "prepareCall")
    }
}
