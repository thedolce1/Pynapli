package com.pynapli.app.messages

import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.shared.network.MessageStreamClient
import com.pynapli.shared.network.dto.MessageDeltaDto
import com.pynapli.shared.network.dto.MessageDeltaType
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MessagesRealtimeCoordinator(
    private val client: MessageStreamClient,
    private val messagesStateHolder: MessagesStateHolder,
    private val conversationStateHolder: ConversationStateHolder,
) {
    suspend fun run() {
        coroutineScope {
            launch {
                while (true) {
                    delay(TYPING_EXPIRY_SWEEP_MS)
                    conversationStateHolder.clearExpiredTypingIndicators()
                }
            }
            // Back after a drop: messages sent meanwhile had no delta, so refetch the inbox and thread. Quiet: a
            // reconnect races the app resume (web: a tab wake), whose missed messages the push already told.
            val onReconnected: suspend () -> Unit = {
                messagesStateHolder.refreshSilently(announce = false)
                conversationStateHolder.refreshOpenConversation()
            }
            client.connect(onReconnected = onReconnected).collect { delta ->
                applyMessageDelta(delta, messagesStateHolder, conversationStateHolder)
            }
        }
    }

    private companion object {
        const val TYPING_EXPIRY_SWEEP_MS = 1_000L
    }
}

/**
 * One message delta. MC-4 (M1): a MESSAGE_READ (a read receipt, the viewer's own or someone else's) refetches the
 * open thread WITHOUT a read mark of its own; answering it with POST /read is what made two open chats ping-pong.
 * MC-4 (M10): the open thread first, so its read mark lands before the inbox fetch and the row never flashes unread.
 */
internal suspend fun applyMessageDelta(
    delta: MessageDeltaDto,
    messagesStateHolder: MessagesStateHolder,
    conversationStateHolder: ConversationStateHolder,
) {
    when (delta.type) {
        MessageDeltaType.TYPING_STARTED ->
            conversationStateHolder.applyTypingStarted(
                conversationId = delta.conversationId,
                actorUserId = delta.actorUserId,
                actorDisplayName = delta.actorDisplayName,
                expiresAt = delta.expiresAt,
            )
        MessageDeltaType.TYPING_STOPPED ->
            conversationStateHolder.applyTypingStopped(
                conversationId = delta.conversationId,
                actorUserId = delta.actorUserId,
            )
        else -> {
            conversationStateHolder.refreshOpenConversationIfConversationId(
                conversationId = delta.conversationId,
                markRead = delta.type != MessageDeltaType.MESSAGE_READ,
            )
            messagesStateHolder.refreshSilently()
        }
    }
}
