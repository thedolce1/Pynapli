package com.pynapli.app.messages

import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.conversation.SampleConversationRepository
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.JsonStreamClient
import com.pynapli.shared.network.StaticAccessTokenProvider
import com.pynapli.shared.network.StreamSession
import com.pynapli.shared.network.StreamSessionFactory
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.MessageDeltaDto
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagesRealtimeCoordinatorTest {
    /**
     * MC-5 (P6): with the inbox and open-chat polls gone while the socket is up, the mobile shells' background stop and
     * foreground restart of the stream must still refetch: the stream client only refetches on a reconnect inside one
     * run, and the resume refresh skips a quick return inside its throttle. The socket state gates the polls.
     */
    @Test
    fun aRestartedStreamRefetchesOnItsFirstSocketAndTracksTheSocket() =
        runTest {
            val repository = CountingMessagesRepository()
            val inbox = MessagesStateHolder(repository)
            val factory = MessageSessionFactory()
            val client =
                JsonStreamClient(
                    deserializer = MessageDeltaDto.serializer(),
                    sessionFactory = factory,
                    tokenProvider = StaticAccessTokenProvider("token"),
                )
            val coordinator = MessagesRealtimeCoordinator(client, inbox, ConversationStateHolder(SampleConversationRepository()))

            val firstRun = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(0)
            runCurrent()
            assertTrue(inbox.realtimeConnected.value, "socket up: the polls stop")
            assertEquals(0, repository.listCalls, "the very first socket: the app's own load covers it")

            // The app goes to the background (the shell cancels the realtime jobs).
            firstRun.cancel()
            runCurrent()
            assertFalse(inbox.realtimeConnected.value, "socket down: the polls may run")

            // Back in front within the resume throttle: the new run's first socket refetches, quietly.
            val secondRun = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(1)
            runCurrent()
            assertTrue(inbox.realtimeConnected.value)
            assertEquals(1, repository.listCalls, "what came in while away is fetched")
            assertFalse(inbox.state.value.announceUnread, "quiet: the push already told them")
            secondRun.cancel()
        }
}

private class CountingMessagesRepository : MessagesRepository {
    var listCalls = 0

    override suspend fun listConversations(): AppResult<ConversationListResponseDto> {
        listCalls += 1
        return AppResult.Success(ConversationListResponseDto(items = emptyList()))
    }

    override suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> = AppResult.Failure(AppError("UNUSED", "Unused."))

    override suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> = AppResult.Failure(AppError("UNUSED", "Unused."))
}

private class MessageSessionFactory : StreamSessionFactory {
    val sessions = mutableListOf<IdleMessageSession>()

    override suspend fun connect(token: String): StreamSession = IdleMessageSession().also { sessions += it }

    suspend fun awaitSession(index: Int) {
        while (sessions.size <= index) delay(5)
    }
}

private class IdleMessageSession : StreamSession {
    private val incoming = Channel<String>(Channel.UNLIMITED)

    override suspend fun send(text: String) = Unit

    override suspend fun receiveText(): String? = incoming.receiveCatching().getOrNull()

    override suspend fun close() {
        incoming.close()
    }
}
