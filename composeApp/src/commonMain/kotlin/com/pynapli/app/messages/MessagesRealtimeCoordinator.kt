package com.pynapli.app.messages

import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.shared.network.MessageStreamClient
import com.pynapli.shared.network.dto.MessageDeltaDto
import com.pynapli.shared.network.dto.MessageDeltaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MessagesRealtimeCoordinator(
    private val client: MessageStreamClient,
    private val messagesStateHolder: MessagesStateHolder,
    private val conversationStateHolder: ConversationStateHolder,
    // MC-8 (M18): how long a delta-driven inbox refetch waits for more deltas, so a burst costs one inbox fetch.
    private val inboxDebounceMs: Long = INBOX_DEBOUNCE_MS,
) {
    // MC-5 (P6): a socket was up at least once. Outlives [run], which the mobile shells cancel in the background.
    private var connectedBefore = false

    // MC-5: the newest [run]. A shell restart cancels the old run and starts a new one at once, and the old run's
    // socket can end after the new one opened: only the current run may move the shared socket flag.
    private var currentRun = 0L

    suspend fun run() {
        val run = ++currentRun
        // This run's own first socket, so its catch-up refetch never fires on the old run's stale "up".
        val firstSocket = CompletableDeferred<Unit>()
        // Nothing of this run is up yet, whatever the old run last said.
        messagesStateHolder.setRealtimeConnected(false)
        try {
            coroutineScope {
                launch {
                    while (true) {
                        delay(TYPING_EXPIRY_SWEEP_MS)
                        conversationStateHolder.clearExpiredTypingIndicators()
                    }
                }
                // MC-8 (M18): deltas only mark the inbox stale; one refetch runs [inboxDebounceMs] after the first of a
                // burst, and a delta landing during that fetch earns one more after it. Load, pull to refresh, resume
                // and reconnect refetch at once, as before.
                val inboxStale = Channel<Unit>(Channel.CONFLATED)
                // MC-4 (M10) kept: an open-thread refresh (with its read mark) and the debounced inbox fetch take turns,
                // so the fetch never starts while that read is in flight and never answers with the row unread. Neither
                // holder takes it inside, and a cancelled run releases it.
                val threadThenInbox = Mutex()
                launch {
                    while (true) {
                        inboxStale.receive()
                        delay(inboxDebounceMs)
                        inboxStale.tryReceive()
                        threadThenInbox.withLock { messagesStateHolder.refreshSilently() }
                    }
                }
                // Back after a drop: messages sent meanwhile had no delta, so refetch the inbox and thread. Quiet: a
                // reconnect races the app resume (web: a tab wake), whose missed messages the push already told.
                val onReconnected: suspend () -> Unit = {
                    messagesStateHolder.refreshSilently(announce = false)
                    conversationStateHolder.refreshOpenConversation()
                }
                // MC-5 (P6): the stream client refetches only on a reconnect inside one run, and the mobile shells
                // restart the run on every return to the foreground, so its first socket counts as a reconnect here.
                // The safety-net poll is slow while the socket is up, and the resume refresh skips a return inside
                // its throttle, so neither covers this gap in time.
                if (connectedBefore) {
                    launch {
                        firstSocket.await()
                        onReconnected()
                    }
                }
                client
                    .connect(
                        onReconnected = onReconnected,
                        onSessionChanged = { connected ->
                            if (connected) {
                                connectedBefore = true
                                firstSocket.complete(Unit)
                            }
                            if (run == currentRun) messagesStateHolder.setRealtimeConnected(connected)
                        },
                    ).collect { delta ->
                        applyMessageDelta(
                            delta = delta,
                            messagesStateHolder = messagesStateHolder,
                            conversationStateHolder = conversationStateHolder,
                            threadRefreshLock = threadThenInbox,
                        ) { inboxStale.trySend(Unit) }
                    }
            }
        } finally {
            if (run == currentRun) messagesStateHolder.setRealtimeConnected(false)
        }
    }

    private companion object {
        const val TYPING_EXPIRY_SWEEP_MS = 1_000L
        const val INBOX_DEBOUNCE_MS = 500L
    }
}

/**
 * One message delta. MC-4 (M1): a MESSAGE_READ (a read receipt, the viewer's own or someone else's) refetches the
 * open thread WITHOUT a read mark of its own; answering it with POST /read is what made two open chats ping-pong.
 * MC-4 (M10): the open thread first, so its read mark lands before the inbox fetch and the row never flashes unread.
 * MC-8 (M18): [refreshInbox] is how the inbox catches up; the coordinator passes its debounced one, and with it
 * [threadRefreshLock], held around the thread refresh, which that debounced fetch also takes, so M10 still holds.
 */
internal suspend fun applyMessageDelta(
    delta: MessageDeltaDto,
    messagesStateHolder: MessagesStateHolder,
    conversationStateHolder: ConversationStateHolder,
    threadRefreshLock: Mutex? = null,
    refreshInbox: suspend () -> Unit = { messagesStateHolder.refreshSilently() },
) {
    when (delta.type) {
        MessageDeltaType.TYPING_STARTED ->
            conversationStateHolder.applyTypingStarted(
                conversationId = delta.conversationId,
                actorUserId = delta.actorUserId,
                actorDisplayName = delta.actorDisplayName,
            )
        MessageDeltaType.TYPING_STOPPED ->
            conversationStateHolder.applyTypingStopped(
                conversationId = delta.conversationId,
                actorUserId = delta.actorUserId,
            )
        else -> {
            val refreshThread: suspend () -> Unit = {
                conversationStateHolder.refreshOpenConversationIfConversationId(
                    conversationId = delta.conversationId,
                    markRead = delta.type != MessageDeltaType.MESSAGE_READ,
                )
            }
            // Only a delta for the open chat refreshes (and marks read) anything, so only it waits for the lock: other
            // deltas mark the inbox stale even while its fetch is in flight.
            if (threadRefreshLock != null && conversationStateHolder.isOpenConversation(delta.conversationId)) {
                threadRefreshLock.withLock { refreshThread() }
            } else {
                refreshThread()
            }
            refreshInbox()
        }
    }
}
