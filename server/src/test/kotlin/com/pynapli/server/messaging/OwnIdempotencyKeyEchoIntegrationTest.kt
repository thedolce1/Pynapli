package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * MC-6: a message carries the key its sender's client sent it under, to the sender only, so their client can retire
 * a "Not sent" bubble whose send went through. Nobody else ever sees someone's key: not in the send answer, a replay,
 * the thread, or the inbox row.
 */
class OwnIdempotencyKeyEchoIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000f61")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000000f62")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.381, 43.651)
    }

    @Test
    fun theKeyIsEchoedToItsSenderOnly() =
        runBlocking<Unit> {
            val service =
                MessagingService(JdbcMessagingRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()))
            val conversationId =
                service
                    .createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                    .conversation
                    .conversationId

            val request = SendMessageRequestDto(body = "On my way", clientIdempotencyKey = "alex-key-1")
            val sent = service.sendMessage(alex, conversationId, request)
            assertEquals("alex-key-1", sent.clientIdempotencyKey, "send answer")
            val replay = service.sendMessage(alex, conversationId, request)
            assertEquals(sent.messageId, replay.messageId)
            assertEquals("alex-key-1", replay.clientIdempotencyKey, "replay answer")

            val alexThread = service.getConversationDetail(alex, conversationId).messages.single { it.messageId == sent.messageId }
            assertEquals("alex-key-1", alexThread.clientIdempotencyKey, "sender's thread")
            val samThread = service.getConversationDetail(sam, conversationId).messages.single { it.messageId == sent.messageId }
            assertNull(samThread.clientIdempotencyKey, "recipient's thread")

            val alexRow = service.listConversations(alex).items.single { it.conversationId == conversationId }
            assertEquals("alex-key-1", alexRow.lastMessage?.clientIdempotencyKey, "sender's inbox row")
            val samRow = service.listConversations(sam).items.single { it.conversationId == conversationId }
            assertNull(samRow.lastMessage?.clientIdempotencyKey, "recipient's inbox row")

            val replyRequest = SendMessageRequestDto(body = "See you", clientIdempotencyKey = "sam-key-1")
            val reply = service.sendMessage(sam, conversationId, replyRequest)
            assertEquals("sam-key-1", reply.clientIdempotencyKey)
            val alexSeesReply = service.getConversationDetail(alex, conversationId).messages.single { it.messageId == reply.messageId }
            assertNull(alexSeesReply.clientIdempotencyKey, "someone else's message")
            val alexRowAfterReply = service.listConversations(alex).items.single { it.conversationId == conversationId }
            assertNull(alexRowAfterReply.lastMessage?.clientIdempotencyKey, "someone else's inbox row")
        }
}
