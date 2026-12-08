package com.pynapli.server.messaging

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.safety.JdbcBlockRepository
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
import kotlin.test.assertTrue

/**
 * RT-1 (red team R1, founder decision D2; MESSAGING_SPEC "History for someone joining"): an invited
 * person reads nothing of the chat (thread, preview, unread count) before they are in; someone who joins
 * by invite reads only from when they joined; the two people the chat was made with read all of it; a
 * rejoin never brings back the gap. Alex is linked with Jo; Alex and Sam chat.
 */
class ChatHistoryWindowIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000f01")
    private val jo = UUID.fromString("00000000-0000-0000-0000-000000000f02")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000000f03")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(jo, "Jo", 34, -79.381, 43.651)
        dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.382, 43.652)
        dataSource.insertActiveProfileLink(userId = alex, linkedUserId = jo)
        dataSource.insertActiveProfileLink(userId = jo, linkedUserId = alex)
    }

    private fun service(): MessagingService =
        MessagingService(
            JdbcMessagingRepository(
                dataSource,
                contactBlockTokens =
                    com.pynapli.server.contactblocks.ContactBlockTokens
                        .localDevelopment(),
            ),
            blockRepository = JdbcBlockRepository(dataSource),
        )

    /** Moves every message so far a minute into the past, so "before joining" never rests on clock order. */
    private fun ageMessages(conversationId: String) {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement("UPDATE messages SET created_at = created_at - interval '1 minute' WHERE conversation_id = ?")
                .use { statement ->
                    statement.setObject(1, UUID.fromString(conversationId))
                    statement.executeUpdate()
                }
        }
    }

    private suspend fun MessagingService.chatWithHistory(): String {
        val conversationId =
            createDirectConversation(
                alex,
                CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"),
            ).conversation.conversationId
        sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
        sendMessage(sam, conversationId, SendMessageRequestDto(body = "Hi Alex"))
        ageMessages(conversationId)
        return conversationId
    }

    private suspend fun MessagingService.bodies(
        viewer: UUID,
        conversationId: String,
    ): List<String> = getConversationDetail(viewer, conversationId).messages.map { it.body }

    private suspend fun MessagingService.bringJoIn(conversationId: String) {
        inviteLinkedPartnerToConversation(alex, conversationId)
        acceptPartnerInvite(jo, conversationId)
        acceptPartnerInvite(sam, conversationId)
    }

    @Test
    fun anInvitedPartnerReadsNoMessagesNoPreviewAndNoUnreadCount() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.chatWithHistory()
            service.inviteLinkedPartnerToConversation(alex, conversationId)
            val sortTimeAtInvite =
                service
                    .listConversations(jo, null)
                    .items
                    .single { it.conversationId == conversationId }
                    .updatedAt
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "Who is Jo?"))

            assertTrue(service.bodies(jo, conversationId).isEmpty(), "an invited person reads nothing")
            val listed = service.listConversations(jo, null).items.single { it.conversationId == conversationId }
            assertEquals(sortTimeAtInvite, listed.updatedAt, "others' sends never move an invited person's thread")
            assertNull(listed.lastMessage, "no preview for an invited person")
            assertEquals(0, listed.unreadCount)
            // Accepting before the chat approves is still not being in.
            service.acceptPartnerInvite(jo, conversationId)
            assertTrue(service.bodies(jo, conversationId).isEmpty())
        }

    @Test
    fun aJoinerReadsOnlyFromWhenTheyJoinedWhileTheOriginalPairReadsEverything() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.chatWithHistory()
            service.inviteLinkedPartnerToConversation(alex, conversationId)
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "While Jo was invited"))
            ageMessages(conversationId)
            service.acceptPartnerInvite(jo, conversationId)
            service.acceptPartnerInvite(sam, conversationId)
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "Welcome Jo"))

            assertEquals(listOf("Welcome Jo"), service.bodies(jo, conversationId))
            val listed = service.listConversations(jo, null).items.single { it.conversationId == conversationId }
            assertEquals("Welcome Jo", listed.lastMessage?.body)
            assertEquals(1, listed.unreadCount)
            assertEquals(
                listOf("Hi Sam", "Hi Alex", "While Jo was invited", "Welcome Jo"),
                service.bodies(alex, conversationId),
            )
            assertEquals(
                listOf("Hi Sam", "Hi Alex", "While Jo was invited", "Welcome Jo"),
                service.bodies(sam, conversationId),
            )
        }

    @Test
    fun aRejoinStartsTheWindowAgainAndNeverBringsBackTheGap() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.chatWithHistory()
            service.bringJoIn(conversationId)
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "First time in"))
            ageMessages(conversationId)
            service.leaveConversation(jo, conversationId)
            service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "While Jo was away"))
            ageMessages(conversationId)

            service.bringJoIn(conversationId)
            assertTrue(service.bodies(jo, conversationId).isEmpty(), "nothing from before the rejoin")
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Back again"))
            assertEquals(listOf("Back again"), service.bodies(jo, conversationId))
        }
}
