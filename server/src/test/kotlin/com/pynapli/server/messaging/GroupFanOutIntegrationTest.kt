package com.pynapli.server.messaging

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
 * MC-1 (M6): a group message reaches nobody the group is closed for. Alex is linked with Jo; Alex and Sam
 * chat, Jo is brought in. When Sam blocks Jo the group is closed for both of them (the inbox rule), so a
 * message from Alex sends neither of them a delta or a push.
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

    @Test
    fun groupMessageSkipsPushAndDeltaForMembersClosedByBlock() =
        runBlocking<Unit> {
            val broadcaster = MessageBroadcaster()
            val pushes = RecordingPublisher()
            val blocks = JdbcBlockRepository(dataSource)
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

            suspend fun createdFanOut(body: String): Pair<Set<UUID>, Set<UUID>> {
                val deltas = mutableListOf<MessageRealtimeDelta>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.deltas.collect { deltas += it } }
                pushes.events.clear()
                service.sendMessage(alex, conversationId, SendMessageRequestDto(body = body))
                delay(300)
                collector.cancel()
                val deltaRecipients = deltas.filter { it.type == MessageDeltaType.MESSAGE_CREATED }.map { it.recipientUserId }.toSet()
                val pushRecipients =
                    pushes.events
                        .filter { it.kind == NotificationKind.MESSAGE }
                        .map { it.recipientUserId }
                        .toSet()
                return deltaRecipients to pushRecipients
            }

            assertEquals(setOf(alex, jo, sam) to setOf(jo, sam), createdFanOut("All three of us"), "an open group reaches everyone")

            blocks.block(blockerUserId = sam, blockedUserId = jo, reason = null)

            assertEquals(setOf(alex) to emptySet(), createdFanOut("Still here"), "closed for Sam and Jo: no delta, no push")
        }
}
