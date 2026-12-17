package com.pynapli.server.messaging

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRepository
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
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * MC-1 (M6): nothing in a group reaches anyone the group is closed for. Alex is linked with Jo; Alex and Sam
 * chat, Jo is brought in. When Sam blocks Jo the group is closed for both of them (the inbox rule), so a
 * message, the timer notice, typing, a read mark or a delete by Alex sends neither of them a delta or a push.
 */
class GroupFanOutIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000e71")
    private val jo = UUID.fromString("00000000-0000-0000-0000-000000000e72")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000000e73")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(jo, "Jo", 34, -79.381, 43.651)
        dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.382, 43.652)
        dataSource.insertActiveProfileLink(userId = alex, linkedUserId = jo)
        dataSource.insertActiveProfileLink(userId = jo, linkedUserId = alex)
    }

    private class RecordingPublisher : NotificationPublisher {
        val events = mutableListOf<NotificationEventDraft>()

        override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
            events += notification
            return null
        }
    }

    /** Counts the block lookups one send makes, so the fan-out can't slip back to a query per member pair. */
    private class CountingBlocks(
        private val inner: BlockRepository,
    ) : BlockRepository by inner {
        var pairLookups = 0
        var memberSetLookups = 0

        override suspend fun isBlockedEitherWay(
            userIdA: UUID,
            userIdB: UUID,
        ): Boolean {
            pairLookups++
            return inner.isBlockedEitherWay(userIdA, userIdB)
        }

        override suspend fun listUsersBlockedAmong(userIds: Collection<UUID>): Set<UUID> {
            memberSetLookups++
            return inner.listUsersBlockedAmong(userIds)
        }
    }

    @Test
    fun groupMessageSkipsPushAndDeltaForMembersClosedByBlock() =
        runBlocking<Unit> {
            val broadcaster = MessageBroadcaster()
            val pushes = RecordingPublisher()
            val blocks = CountingBlocks(JdbcBlockRepository(dataSource))
            val service =
                MessagingService(
                    JdbcMessagingRepository(
                        dataSource,
                        contactBlockTokens =
                            com.pynapli.server.contactblocks.ContactBlockTokens
                                .localDevelopment(),
                    ),
                    blockRepository = blocks,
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
            service.inviteLinkedPartnerToConversation(alex, conversationId)
            service.acceptPartnerInvite(jo, conversationId)
            service.acceptPartnerInvite(sam, conversationId)

            // Who gets a delta of [type] (and, for a message, a push) while [action] runs.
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
                val deltaRecipients = deltas.filter { it.type == type }.map { it.recipientUserId }.toSet()
                val pushRecipients =
                    pushes.events
                        .filter { it.kind == NotificationKind.MESSAGE }
                        .map { it.recipientUserId }
                        .toSet()
                return deltaRecipients to pushRecipients
            }

            // MC-4 (M1): Alex's own send already marks Alex read, and a mark that moves nothing publishes nothing.
            // Step Alex's mark back so each read mark below moves and its fan-out can be checked.
            fun unreadForAlex() {
                dataSource.connection.use { connection ->
                    connection
                        .prepareStatement(
                            "UPDATE conversation_participants SET last_read_at = last_read_at - interval '1 second' " +
                                "WHERE conversation_id = ?::uuid AND user_id = ?",
                        ).use { statement ->
                            statement.setString(1, conversationId)
                            statement.setObject(2, alex)
                            statement.executeUpdate()
                        }
                }
            }

            suspend fun send(body: String): UUID = UUID.fromString(service.sendMessage(alex, conversationId, SendMessageRequestDto(body = body)).messageId)

            val everyone = setOf(alex, jo, sam)
            blocks.pairLookups = 0
            blocks.memberSetLookups = 0
            assertEquals(everyone to setOf(jo, sam), fanOut(MessageDeltaType.MESSAGE_CREATED) { send("All three of us") })
            assertEquals(1, blocks.memberSetLookups, "one query for the blocks among the members")
            assertTrue(blocks.pairLookups <= 2, "only the sender's own guard asks pair by pair (one per other member)")
            val toDelete = send("Delete me later")
            val typing = SendTypingIndicatorRequestDto(isTyping = true)
            val typingBefore = fanOut(MessageDeltaType.TYPING_STARTED) { service.sendTypingIndicator(alex, "$conversationId", typing) }
            assertEquals(everyone - alex, typingBefore.first)
            unreadForAlex()
            assertEquals(everyone, fanOut(MessageDeltaType.MESSAGE_READ) { service.markConversationRead(alex, "$conversationId") }.first)

            blocks.block(blockerUserId = sam, blockedUserId = jo, reason = null)

            // MC-1 (M6): the group is closed for Sam and Jo now. Nothing Alex does there reaches them, and Alex's own
            // devices still hear of it.
            assertEquals(setOf(alex) to emptySet(), fanOut(MessageDeltaType.MESSAGE_CREATED) { send("Still here") })
            assertEquals(
                emptySet(),
                fanOut(MessageDeltaType.TYPING_STARTED) { service.sendTypingIndicator(alex, "$conversationId", typing) }.first,
                "typing",
            )
            unreadForAlex()
            assertEquals(setOf(alex), fanOut(MessageDeltaType.MESSAGE_READ) { service.markConversationRead(alex, "$conversationId") }.first)
            assertEquals(setOf(alex), fanOut(MessageDeltaType.MESSAGE_DELETED) { service.deleteOwnMessage(alex, "$toDelete") }.first)
            // A partner-conversation update (Alex leaving) is a conversation update like any other.
            assertEquals(
                setOf(alex),
                fanOut(MessageDeltaType.CONVERSATION_UPDATED) { service.leaveConversation(alex, "$conversationId") }.first,
                "the leave",
            )
        }
}
