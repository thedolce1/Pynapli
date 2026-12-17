package com.pynapli.server.messaging

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertMatch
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
import kotlin.test.assertFailsWith

/**
 * RT-1 (red team R10): an empty Grid thread does not pre-authorise later messages. The recipient's "who can
 * message me" is read again on the first message; once the thread has started, or the pair has matched, it
 * is not.
 */
class FirstGridMessagePolicyIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000f11")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000000f12")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        dataSource.insertDiscoverableUser(alex, "Alex", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(sam, "Sam", 33, -79.382, 43.652)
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

    private fun samStopsGridMessages() {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE discovery_settings SET allow_grid_messages = false WHERE user_id = ?").use { statement ->
                statement.setObject(1, sam)
                statement.executeUpdate()
            }
        }
    }

    private suspend fun MessagingService.openGridThread(): String =
        createDirectConversation(
            alex,
            CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"),
        ).conversation.conversationId

    @Test
    fun theFirstMessageIsRefusedWhenTheRecipientTightenedTheirPolicyAfterTheOpen() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            samStopsGridMessages()

            val refused =
                assertFailsWith<MessagingException> {
                    service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        }

    @Test
    fun aStartedThreadKeepsGoingAfterThePolicyChanges() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            samStopsGridMessages()

            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Still here"))
        }

    private fun sql(
        statementSql: String,
        conversationId: String,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(statementSql).use { statement ->
                statement.setObject(1, UUID.fromString(conversationId))
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun aPartnerInviteTurningTheThreadIntoAGroupDoesNotSkipTheRecheck() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            samStopsGridMessages()
            // A partner invite marks the thread a group before anyone accepts (review finding on RT-1).
            sql("UPDATE conversations SET kind = 'group' WHERE id = ?", conversationId)

            val refused =
                assertFailsWith<MessagingException> {
                    service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        }

    @Test
    fun aHeldFirstMessageDoesNotCountAsAStartedThread() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            sql("UPDATE messages SET moderation_status = 'held' WHERE conversation_id = ?", conversationId)
            samStopsGridMessages()

            val refused =
                assertFailsWith<MessagingException> {
                    service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hello again"))
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        }

    @Test
    fun aMatchSinceTheOpenLetsThePairTalk() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            samStopsGridMessages()
            dataSource.insertMatch(alex, sam)

            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "We matched"))
        }

    private fun samTurnsGridMessagesToNoOne() {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE discovery_settings SET allow_grid_messages = false, grid_message_policy = 'no_one' WHERE user_id = ?",
                ).use { statement ->
                    statement.setObject(1, sam)
                    statement.executeUpdate()
                }
        }
    }

    private suspend fun samsProfileOffersMessage(): Boolean =
        requireNotNull(
            com.pynapli.server.profile
                .JdbcProfileRepository(dataSource)
                .getPublicProfile(alex, sam),
        ).allowGridMessages

    @Test
    fun existingThreadReopensAfterTargetGoesNoOne() =
        runBlocking<Unit> {
            // MC-4 (M19): the profile's Message button reaches a chat under way, as the inbox does.
            val service = service()
            val conversationId = service.openGridThread()
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            samTurnsGridMessagesToNoOne()

            assertEquals(conversationId, service.openGridThread())
            assertEquals(true, samsProfileOffersMessage(), "the profile's Message button stays live")
        }

    @Test
    fun aStartedGridThreadNeverOpensAsAMatchChatWithoutAMatch() =
        runBlocking<Unit> {
            // The M19 skip is for the Grid gate only: a swipe open still needs a match.
            val service = service()
            val conversationId = service.openGridThread()
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))

            val refused =
                assertFailsWith<MessagingException> {
                    service.createDirectConversation(
                        alex,
                        CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "swipe"),
                    )
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        }

    @Test
    fun anEmptyThreadStaysClosedAfterTargetGoesNoOne() =
        runBlocking<Unit> {
            val service = service()
            service.openGridThread()
            samTurnsGridMessagesToNoOne()

            val refused = assertFailsWith<MessagingException> { service.openGridThread() }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
            assertEquals(false, samsProfileOffersMessage())
        }

    @Test
    fun aMatchedPairsThreadReopensAfterTargetGoesNoOne() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            dataSource.insertMatch(alex, sam)
            samTurnsGridMessagesToNoOne()

            assertEquals(conversationId, service.openGridThread())
            assertEquals(true, samsProfileOffersMessage())
        }

    @Test
    fun anUnsentFirstMessageDoesNotStartTheThread() =
        runBlocking<Unit> {
            // MC-4: only a message still showing starts a thread; unsending it leaves the thread as if empty.
            val service = service()
            val conversationId = service.openGridThread()
            val sent = service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            service.deleteOwnMessage(alex, sent.messageId)
            samTurnsGridMessagesToNoOne()

            val refusedOpen = assertFailsWith<MessagingException> { service.openGridThread() }
            assertEquals("MESSAGING_NOT_ALLOWED", refusedOpen.code)
            assertEquals(false, samsProfileOffersMessage())
            val refusedSend =
                assertFailsWith<MessagingException> {
                    service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hello again"))
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refusedSend.code)
        }

    @Test
    fun aMatchedPairWithOnlyAnUnsentMessageStillTalks() =
        runBlocking<Unit> {
            val service = service()
            val conversationId = service.openGridThread()
            val sent = service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
            service.deleteOwnMessage(alex, sent.messageId)
            dataSource.insertMatch(alex, sam)
            samTurnsGridMessagesToNoOne()

            assertEquals(conversationId, service.openGridThread())
            assertEquals(true, samsProfileOffersMessage())
            service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "We matched"))
        }

    @Test
    fun noThreadYetStaysClosedAfterTargetGoesNoOne() =
        runBlocking<Unit> {
            samTurnsGridMessagesToNoOne()

            val refused = assertFailsWith<MessagingException> { service().openGridThread() }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
            assertEquals(false, samsProfileOffersMessage())
        }

    private fun updateSettings(
        userId: UUID,
        assignments: String,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE discovery_settings SET $assignments WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
        }
    }

    private suspend fun alexApproachesThenUnsends(
        service: MessagingService,
        alexClosesWith: String,
    ) {
        val conversationId = service.openGridThread()
        val sent = service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hi Sam"))
        service.deleteOwnMessage(alex, sent.messageId)
        samTurnsGridMessagesToNoOne()
        updateSettings(alex, alexClosesWith)

        // The opener's own unsent message does not start the thread for them: Sam's "No one" holds.
        val refused =
            assertFailsWith<MessagingException> {
                service.sendMessage(alex, conversationId, SendMessageRequestDto(body = "Hello again"))
            }
        assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        // Sam received the approach, so he may still reply whatever Alex's own setting says now.
        service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "Hi Alex"))
    }

    @Test
    fun theRecipientCanReplyAfterAnIncognitoOpenerUnsends() =
        runBlocking<Unit> {
            // MC-4: the RT-1 re-read is for the thread's opener only (Option A).
            alexApproachesThenUnsends(service(), alexClosesWith = "incognito = true")
        }

    @Test
    fun theRecipientCanReplyAfterANoOneOpenerUnsends() =
        runBlocking<Unit> {
            alexApproachesThenUnsends(
                service(),
                alexClosesWith = "allow_grid_messages = false, grid_message_policy = 'no_one'",
            )
        }

    @Test
    fun aNonOpenerPostingIntoAThreadNobodyWroteInIsStillRechecked() =
        runBlocking<Unit> {
            // Sam reopens Alex's empty thread from the Grid while Alex allows it, then Alex goes "No one".
            val service = service()
            val conversationId = service.openGridThread()
            val samsOpen =
                service.createDirectConversation(
                    sam,
                    CreateDirectConversationRequestDto(targetUserId = alex.toString(), origin = "grid"),
                )
            assertEquals(conversationId, samsOpen.conversation.conversationId)
            updateSettings(alex, "allow_grid_messages = false, grid_message_policy = 'no_one'")

            val refused =
                assertFailsWith<MessagingException> {
                    service.sendMessage(sam, conversationId, SendMessageRequestDto(body = "Hi Alex"))
                }
            assertEquals("MESSAGING_NOT_ALLOWED", refused.code)
        }
}
