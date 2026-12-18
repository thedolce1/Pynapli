package com.pynapli.app.messages

import com.pynapli.app.conversation.ConversationRepository
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.conversation.SampleConversationRepository
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.JsonStreamClient
import com.pynapli.shared.network.StaticAccessTokenProvider
import com.pynapli.shared.network.StreamSession
import com.pynapli.shared.network.StreamSessionFactory
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.MessageDeltaDto
import com.pynapli.shared.network.dto.MessageDeltaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagesRealtimeCoordinatorTest {
    /**
     * MC-5 (P6): with the inbox and open-chat polls only a slow safety net while the socket is up, the mobile shells'
     * background stop and foreground restart of the stream must still refetch: the stream client only refetches on a
     * reconnect inside one run, and the resume refresh skips a quick return inside its throttle. The socket state sets
     * the polls' cadence.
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
            assertTrue(inbox.realtimeConnected.value, "socket up: the polls slow down")
            assertEquals(0, repository.listCalls, "the very first socket: the app's own load covers it")

            // The app goes to the background (the shell cancels the realtime jobs).
            firstRun.cancel()
            runCurrent()
            assertFalse(inbox.realtimeConnected.value, "socket down: the polls run fast")

            // Back in front within the resume throttle: the new run's first socket refetches, quietly.
            val secondRun = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(1)
            runCurrent()
            assertTrue(inbox.realtimeConnected.value)
            assertEquals(1, repository.listCalls, "what came in while away is fetched")
            assertFalse(inbox.state.value.announceUnread, "quiet: the push already told them")
            secondRun.cancel()
        }

    /**
     * MC-5: a shell restart cancels the old run and starts the new one at once. The old run's socket may still look up
     * while the new one connects, and may end after it: neither the old "up" nor the old "down" moves the flag, and the
     * new run's catch-up refetch waits for its own socket.
     */
    @Test
    fun anOverlappingOldRunNeverMovesTheNewRunsSocketFlag() =
        runTest {
            val repository = CountingMessagesRepository()
            val inbox = MessagesStateHolder(repository)
            val factory = MessageSessionFactory(stubbornSessions = true)
            val client =
                JsonStreamClient(
                    deserializer = MessageDeltaDto.serializer(),
                    sessionFactory = factory,
                    tokenProvider = StaticAccessTokenProvider("token"),
                )
            val coordinator = MessagesRealtimeCoordinator(client, inbox, ConversationStateHolder(SampleConversationRepository()))

            val oldRun = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(0)
            runCurrent()
            assertTrue(inbox.realtimeConnected.value)

            // The restart: the old socket ignores the cancel for now, and the new socket's connect is held.
            oldRun.cancel()
            factory.holdNextConnect()
            val newRun = backgroundScope.launch { coordinator.run() }
            runCurrent()
            assertFalse(inbox.realtimeConnected.value, "the old run's socket is not this run's")
            assertEquals(0, repository.listCalls, "no catch-up refetch before this run's own socket")

            factory.releaseConnect()
            factory.awaitSession(1)
            runCurrent()
            assertTrue(inbox.realtimeConnected.value)
            assertEquals(1, repository.listCalls, "the catch-up refetch runs on this run's first socket")

            // The old socket ends at last: its "down" and its finally belong to a run that is no longer current.
            factory.sessions[0].end()
            runCurrent()
            assertTrue(oldRun.isCompleted)
            assertTrue(inbox.realtimeConnected.value, "the live socket stays up")
            newRun.cancel()
            factory.sessions[1].end()
        }

    /**
     * MC-8 (M18): a burst of deltas (a busy group, read receipts) costs one inbox fetch, not one per delta: the
     * delta-driven refetch waits for the burst, and a delta during that fetch earns exactly one more after it.
     */
    @Test
    fun burstDeltasCoalesceToOneFetch() =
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
            val coordinator =
                MessagesRealtimeCoordinator(client, inbox, ConversationStateHolder(SampleConversationRepository()), inboxDebounceMs = 500)
            val run = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(0)
            runCurrent()
            assertEquals(0, repository.listCalls)

            repeat(5) { index -> factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "m$index")) }
            factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_READ, null))
            runCurrent()
            assertEquals(0, repository.listCalls, "the burst is still settling")
            advanceTimeBy(501)
            runCurrent()
            assertEquals(1, repository.listCalls, "six deltas, one inbox fetch")

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, repository.listCalls, "nothing more without a new delta")

            factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "late"))
            runCurrent()
            advanceTimeBy(501)
            runCurrent()
            assertEquals(2, repository.listCalls, "a later delta still refetches")
            run.cancel()
        }

    /**
     * MC-8 (M18): a delta that lands while the debounced inbox fetch is in flight stays pending and earns exactly one
     * more fetch after it, never none and never one per delta.
     */
    @Test
    fun aDeltaDuringAnInFlightFetchEarnsExactlyOneMore() =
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
            val coordinator =
                MessagesRealtimeCoordinator(client, inbox, ConversationStateHolder(SampleConversationRepository()), inboxDebounceMs = 500)
            val run = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(0)
            runCurrent()

            val heldFetch = CompletableDeferred<Unit>()
            repository.holdList = heldFetch
            factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "first"))
            runCurrent()
            advanceTimeBy(501)
            runCurrent()
            assertEquals(1, repository.listCalls, "the debounced fetch started and is held")

            repeat(3) { index -> factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "during$index")) }
            runCurrent()
            repository.holdList = null
            heldFetch.complete(Unit)
            runCurrent()
            assertEquals(1, repository.listCalls, "the follow-up waits for its own debounce")
            advanceTimeBy(501)
            runCurrent()
            assertEquals(2, repository.listCalls, "the deltas during the fetch earn exactly one more")

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, repository.listCalls, "and no more after it")
            run.cancel()
        }

    /**
     * MC-4 (M10) under the MC-8 debounce: the inbox fetch never starts while the open thread's read mark is in flight,
     * so it never answers with that row still unread. A timer started by an earlier delta waits for the read.
     */
    @Test
    fun anInboxFetchNeverStartsWhileTheOpenThreadsReadIsInFlight() =
        runTest {
            val repository = CountingMessagesRepository()
            val inbox = MessagesStateHolder(repository)
            val conversations = HeldReadConversations()
            val thread = ConversationStateHolder(conversations)
            thread.openConversationById("conversation-1", viewerUserId = "viewer")
            val factory = MessageSessionFactory()
            val client =
                JsonStreamClient(
                    deserializer = MessageDeltaDto.serializer(),
                    sessionFactory = factory,
                    tokenProvider = StaticAccessTokenProvider("token"),
                )
            val coordinator = MessagesRealtimeCoordinator(client, inbox, thread, inboxDebounceMs = 500)
            val run = backgroundScope.launch { coordinator.run() }
            factory.awaitSession(0)
            runCurrent()
            repository.events = conversations.events

            // t=0: a delta for another conversation starts the inbox timer.
            factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "elsewhere", conversationId = "conversation-2"))
            runCurrent()
            advanceTimeBy(450)
            // t=450: a new message in the open thread; its read mark is held in flight past the timer.
            val heldRead = CompletableDeferred<Unit>()
            conversations.heldRead = heldRead
            factory.sessions[0].push(delta(MessageDeltaType.MESSAGE_CREATED, "here"))
            runCurrent()
            assertEquals(listOf("read-start"), conversations.events)
            advanceTimeBy(200)
            runCurrent()
            assertEquals(0, repository.listCalls, "the timer fired, but the inbox fetch waits for the read")

            heldRead.complete(Unit)
            runCurrent()
            assertEquals(1, repository.listCalls)
            assertEquals(listOf("read-start", "read-end", "inbox"), conversations.events, "the read lands first")
            run.cancel()
        }

    private fun delta(
        type: String,
        messageId: String?,
        conversationId: String = "conversation-1",
    ): String =
        Json.encodeToString(
            MessageDeltaDto.serializer(),
            MessageDeltaDto(type = type, conversationId = conversationId, occurredAt = "2026-12-17T00:00:00Z", messageId = messageId),
        )
}

/** The sample thread, with its read mark held while [heldRead] is set; [events] records the read's start and end. */
private class HeldReadConversations(
    private val delegate: ConversationRepository = SampleConversationRepository(),
) : ConversationRepository by delegate {
    var heldRead: CompletableDeferred<Unit>? = null
    val events = mutableListOf<String>()

    override suspend fun markConversationRead(conversationId: String): AppResult<ConversationDto> {
        val held = heldRead ?: return delegate.markConversationRead(conversationId)
        events += "read-start"
        held.await()
        events += "read-end"
        heldRead = null
        return delegate.markConversationRead(conversationId)
    }
}

private class CountingMessagesRepository : MessagesRepository {
    var listCalls = 0

    // MC-8 tests: a list call waits on [holdList] while it is set; [events] records "inbox" for each call.
    var holdList: CompletableDeferred<Unit>? = null
    var events: MutableList<String>? = null

    override suspend fun listConversations(): AppResult<ConversationListResponseDto> {
        listCalls += 1
        events?.add("inbox")
        holdList?.await()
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

private class MessageSessionFactory(
    private val stubbornSessions: Boolean = false,
) : StreamSessionFactory {
    val sessions = mutableListOf<IdleMessageSession>()
    private var heldConnect: CompletableDeferred<Unit>? = null

    override suspend fun connect(token: String): StreamSession {
        heldConnect?.await()
        return IdleMessageSession(stubborn = stubbornSessions).also { sessions += it }
    }

    fun holdNextConnect() {
        heldConnect = CompletableDeferred()
    }

    fun releaseConnect() {
        heldConnect?.complete(Unit)
        heldConnect = null
    }

    suspend fun awaitSession(index: Int) {
        while (sessions.size <= index) delay(5)
    }
}

/** [stubborn]: the receive ignores a cancel (a socket still open while its run is torn down) until [end]. */
private class IdleMessageSession(
    private val stubborn: Boolean = false,
) : StreamSession {
    private val incoming = Channel<String>(Channel.UNLIMITED)

    override suspend fun send(text: String) = Unit

    override suspend fun receiveText(): String? =
        if (stubborn) {
            withContext(NonCancellable) { incoming.receiveCatching().getOrNull() }
        } else {
            incoming.receiveCatching().getOrNull()
        }

    fun end() {
        incoming.close()
    }

    fun push(text: String) {
        incoming.trySend(text)
    }

    override suspend fun close() {
        incoming.close()
    }
}
