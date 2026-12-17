package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.SendMessageRequestDto
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * MC-4 (M1): the read-receipt loop. A client refetches an open chat on every MESSAGE_READ, so a read mark that
 * moves nothing must publish nothing, or two open chats ping-pong read marks until the rate limit trips.
 */
class ReadMarkLoopIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000f41")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000000f42")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.381, 43.651)
    }

    private fun lastReadAt(
        userId: UUID,
        conversationId: String,
    ): java.sql.Timestamp? =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement("SELECT last_read_at FROM conversation_participants WHERE conversation_id = ? AND user_id = ?")
                .use { statement ->
                    statement.setObject(1, UUID.fromString(conversationId))
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getTimestamp(1)
                    }
                }
        }

    @Test
    fun repeatReadMarkPublishesNothing() =
        runBlocking<Unit> {
            val broadcaster = MessageBroadcaster()
            val service =
                MessagingService(
                    JdbcMessagingRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                    messageBroadcaster = broadcaster,
                )
            val conversationId =
                service
                    .createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                    .conversation
                    .conversationId

            suspend fun readDeltas(action: suspend () -> Unit): List<UUID> {
                val deltas = mutableListOf<MessageRealtimeDelta>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.deltas.collect { deltas += it } }
                action()
                delay(300)
                collector.cancel()
                return deltas.filter { it.type == MessageDeltaType.MESSAGE_READ }.map { it.recipientUserId }
            }

            // An empty thread has nothing newer than the mark set on joining: it used to stamp a fresh now() and
            // publish on every call.
            assertEquals(emptyList(), readDeltas { service.markConversationRead(alex, conversationId) }, "empty thread")
            assertEquals(emptyList(), readDeltas { service.markConversationRead(alex, conversationId) }, "empty thread repeat")

            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            assertEquals(setOf(alex, sam), readDeltas { service.markConversationRead(sam, conversationId) }.toSet())
            val markedAt = lastReadAt(sam, conversationId)

            // Each side answering the other's receipt with another read mark: nothing moves, nothing is published.
            assertEquals(emptyList(), readDeltas { service.markConversationRead(sam, conversationId) }, "reader repeat")
            assertEquals(markedAt, lastReadAt(sam, conversationId))
            service.markConversationRead(alex, conversationId)
            assertEquals(emptyList(), readDeltas { service.markConversationRead(alex, conversationId) }, "sender repeat")

            // A new message moves the mark again, so the receipt still goes out.
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Still there?"))
            assertEquals(setOf(alex, sam), readDeltas { service.markConversationRead(sam, conversationId) }.toSet())
        }

    @Test
    fun deletingTheNewestMessageNeverMovesTheReadMarkBack() =
        runBlocking<Unit> {
            val service =
                MessagingService(JdbcMessagingRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()))
            val conversationId =
                service
                    .createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                    .conversation
                    .conversationId
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "One"))
            val newest = service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Two"))
            service.markConversationRead(sam, conversationId)
            val markedAt = lastReadAt(sam, conversationId)

            service.deleteOwnMessage(alex, newest.messageId)
            service.markConversationRead(sam, conversationId)

            assertEquals(markedAt, lastReadAt(sam, conversationId))
        }
}
