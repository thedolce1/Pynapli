package com.pynapli.app.conversation

import com.pynapli.app.media.PickedMediaForUpload
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MESSAGE_BODY_MAX_LENGTH
import com.pynapli.shared.network.dto.MessageDto
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ConversationMessageActions(
    private val repository: ConversationRepository,
    private val state: ConversationStateAccess,
    private val idempotencyKeyFactory: () -> String,
    private val sendTypingStopped: suspend (String?) -> Unit,
    // MC-4 (M11): a refused send, so the holder can close a chat that ended under it (a block, an unmatch).
    private val onSendRefused: suspend (conversationId: String, error: AppError) -> Unit = { _, _ -> },
) {
    // MC-6 (M31): unconfirmed text sends, per conversation. They outlive one open of a chat (closing it, switching away
    // and reopening keep them), so every answer lands somewhere; the open chat's state shows its own entry.
    private val pendingByConversation = mutableMapOf<String, List<PendingMessageUi>>()

    // MC-6 (M31): sends go out one at a time per chat, in the order they were typed (order only matters within a
    // chat, so a hung send in one never holds up another). A chat's lock and count leave once it is idle.
    private val sendLocks = mutableMapOf<String, Mutex>()
    private val sendsInFlight = mutableMapOf<String, Int>()

    // MC-6: bumped by [clearAll] (sign-out). A send queued before it is never made, and an answer landing after it is
    // dropped, so nothing typed by one account is sent or shown under the next.
    private var accountGeneration = 0

    /** MC-6: the unconfirmed sends of [conversationId], oldest first; an opened chat shows them again. */
    fun pendingFor(conversationId: String): List<PendingMessageUi> = pendingByConversation[conversationId].orEmpty()

    /** MC-6: whether a send of [conversationId] is queued or on the wire. */
    fun isSending(conversationId: String): Boolean = (sendsInFlight[conversationId] ?: 0) > 0

    /** MC-6: [conversationId] ended for the viewer (unmatch, leave, block, gone): its unsent bubbles go with it. */
    fun forget(conversationId: String) {
        pendingByConversation.remove(conversationId)
    }

    /** MC-6: sign-out. Every unsent bubble is dropped and every queued send is cancelled before it goes out. */
    fun clearAll() {
        accountGeneration++
        pendingByConversation.clear()
        // A send the old account still has on the wire neither holds the next account's chat as sending nor makes its
        // sends queue behind it: its finally sees the new generation and leaves these alone.
        sendsInFlight.clear()
        sendLocks.clear()
    }

    /**
     * MC-6: the server already has the sends keyed [deliveredKeys] (their keys came back on the viewer's own messages),
     * so their bubbles leave, a "Not sent" one included: the answer was lost, not the message.
     */
    fun dropDelivered(
        conversationId: String,
        deliveredKeys: Set<String>,
    ) {
        val entries = pendingByConversation[conversationId] ?: return
        if (entries.none { it.idempotencyKey in deliveredKeys }) return
        setPending(conversationId, entries.filterNot { it.idempotencyKey in deliveredKeys })
    }

    fun updateDraft(value: String) {
        state.update { current ->
            current.copy(
                draft = value,
                errorMessage = null,
            )
        }
    }

    /**
     * MC-6 (M31): the draft leaves the composer at once as a pending bubble ([PendingMessageUi]) and is sent behind any
     * earlier one of this chat. Confirmed, the server's message replaces the bubble; refused (or unanswered), the bubble
     * turns "Not sent" and keeps its key for [retryPendingMessage], even if the chat was closed or switched meanwhile.
     * The field keeps focus and whatever is typed meanwhile (M15).
     */
    suspend fun sendDraft() {
        val current = state.current
        if (current.isViewerInvited) return
        val conversationId = current.detail?.conversation?.conversationId ?: return
        val body = current.draft.trim()
        when {
            body.isEmpty() -> {
                state.update { existing -> existing.copy(errorMessage = "Enter a message before sending.") }
                return
            }

            current.draftOverLimit -> {
                state.update { existing ->
                    existing.copy(errorMessage = "Message is too long. Keep it under $MESSAGE_BODY_MAX_LENGTH characters.")
                }
                return
            }
        }

        val pending = PendingMessageUi(idempotencyKey = idempotencyKeyFactory(), body = body)
        setPending(conversationId, pendingFor(conversationId) + pending)
        publish(conversationId) { existing ->
            existing.copy(
                draft = "",
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }
        deliver(conversationId, pending)
    }

    /** MC-6 (M31): sends a "Not sent" bubble again under the same idempotency key, so it can never post twice. */
    suspend fun retryPendingMessage(idempotencyKey: String) {
        val conversationId =
            state.current.detail
                ?.conversation
                ?.conversationId ?: return
        val entries = pendingByConversation[conversationId] ?: return
        val pending = entries.firstOrNull { it.idempotencyKey == idempotencyKey && it.failed } ?: return
        setPending(conversationId, entries.withFailed(idempotencyKey, failed = false))
        publish(conversationId) { existing -> existing.copy(errorMessage = null) }
        deliver(conversationId, pending.copy(failed = false))
    }

    /** MC-6 (M31): drops a "Not sent" bubble the person gave up on. */
    fun discardPendingMessage(idempotencyKey: String) {
        val conversationId =
            state.current.detail
                ?.conversation
                ?.conversationId ?: return
        val entries = pendingByConversation[conversationId] ?: return
        setPending(conversationId, entries.filterNot { it.idempotencyKey == idempotencyKey && it.failed })
        publish(conversationId)
    }

    private suspend fun deliver(
        conversationId: String,
        pending: PendingMessageUi,
    ) {
        val generation = accountGeneration
        sendsInFlight[conversationId] = (sendsInFlight[conversationId] ?: 0) + 1
        publish(conversationId)
        val lock = sendLocks.getOrPut(conversationId) { Mutex() }
        var result: AppResult<MessageDto>? = null
        var requested = false
        try {
            // Sent even if the chat closed or changed while it waited its turn: the person pressed Send. Never once
            // the account that typed it signed out (MC-6): the next account's session would send it as theirs.
            result =
                lock.withLock {
                    if (generation != accountGeneration) {
                        null
                    } else {
                        requested = true
                        repository.sendMessage(conversationId, pending.body, pending.idempotencyKey)
                    }
                }
        } finally {
            if (generation == accountGeneration) {
                val remaining = (sendsInFlight[conversationId] ?: 1) - 1
                if (remaining > 0) {
                    sendsInFlight[conversationId] = remaining
                } else {
                    sendsInFlight.remove(conversationId)
                    sendLocks.remove(conversationId)
                }
            }
            if (generation == accountGeneration) {
                applySendOutcome(conversationId, pending.idempotencyKey, result)
            } else {
                publish(conversationId)
            }
        }
        if (!requested || generation != accountGeneration) return
        when (val outcome = result) {
            is AppResult.Success -> sendTypingStopped(conversationId)
            is AppResult.Failure -> onSendRefused(conversationId, outcome.error)
            null -> Unit
        }
    }

    /**
     * MC-6 (M31): the server's answer for one pending bubble, applied to its chat's entry whatever chat is open.
     * Confirmed: the bubble leaves and, if that chat is open, the message joins the thread (by id, so a refetch that
     * already brought it never doubles it). Refused, or no answer at all (cancelled): the bubble stays as "Not sent".
     * A bubble already gone (its chat ended, it was delivered by a refetch) is never brought back.
     */
    private fun applySendOutcome(
        conversationId: String,
        idempotencyKey: String,
        result: AppResult<MessageDto>?,
    ) {
        val entries = pendingFor(conversationId)
        val known = entries.any { it.idempotencyKey == idempotencyKey }
        when (result) {
            is AppResult.Success -> {
                setPending(conversationId, entries.filterNot { it.idempotencyKey == idempotencyKey })
                publish(conversationId) { existing ->
                    existing.copy(detail = existing.detail?.withAppendedMessage(result.value), errorMessage = null)
                }
            }

            is AppResult.Failure -> {
                if (known) setPending(conversationId, entries.withFailed(idempotencyKey, failed = true))
                publish(conversationId) { existing -> if (known) existing.copy(errorMessage = result.error.message) else existing }
            }

            null -> {
                if (known) setPending(conversationId, entries.withFailed(idempotencyKey, failed = true))
                publish(conversationId)
            }
        }
    }

    private fun setPending(
        conversationId: String,
        entries: List<PendingMessageUi>,
    ) {
        if (entries.isEmpty()) {
            pendingByConversation.remove(conversationId)
        } else {
            pendingByConversation[conversationId] = entries
        }
    }

    /** Shows [conversationId]'s pending bubbles and send flag (after [transform]) if it is the open chat; else nothing. */
    private fun publish(
        conversationId: String,
        transform: (ConversationUiState) -> ConversationUiState = { it },
    ) {
        state.update { existing ->
            if (existing.detail?.conversation?.conversationId != conversationId) {
                existing
            } else {
                transform(existing).copy(
                    pendingMessages = pendingFor(conversationId),
                    isSending = isSending(conversationId),
                )
            }
        }
    }

    suspend fun sendPhoto(media: PickedMediaForUpload) {
        val current = state.current
        if (current.isSendingPhoto || current.isViewerInvited) return
        val conversationId = current.detail?.conversation?.conversationId ?: return
        // MC-VO: "View once" applies to this photo only; the chip turns off once it is sent.
        val viewOnce = current.pendingPhotoViewOnce
        // MC-6 (M31): one key per picked photo, so a send whose answer was lost never posts it twice.
        val idempotencyKey = idempotencyKeyFactory()

        state.update { it.copy(isSendingPhoto = true, partnerInviteFeedback = null, errorMessage = null) }
        when (
            val result =
                repository.sendPhoto(
                    conversationId = conversationId,
                    contentType = media.contentType,
                    byteSize = media.byteSize,
                    pixelWidth = media.pixelWidth,
                    pixelHeight = media.pixelHeight,
                    bytes = media.bytes,
                    viewOnce = viewOnce,
                    clientIdempotencyKey = idempotencyKey,
                )
        ) {
            is AppResult.Success -> {
                sendTypingStopped(conversationId)
                state.update { existing ->
                    if (existing.detail?.conversation?.conversationId != conversationId) {
                        existing.copy(isSendingPhoto = false)
                    } else {
                        existing.copy(
                            detail = existing.detail?.withAppendedMessage(result.value),
                            isSendingPhoto = false,
                            pendingPhotoViewOnce = false,
                            errorMessage = null,
                        )
                    }
                }
            }

            is AppResult.Failure -> {
                state.update { existing ->
                    existing.copy(isSendingPhoto = false, errorMessage = result.error.message)
                }
                onSendRefused(conversationId, result.error)
            }
        }
    }

    suspend fun revealMedia(messageId: String) {
        val current = state.current
        if (messageId in current.revealingMessageIds) return
        state.update { existing ->
            existing.copy(revealingMessageIds = existing.revealingMessageIds + messageId, errorMessage = null)
        }
        when (val result = repository.revealMedia(messageId)) {
            is AppResult.Success -> {
                state.update { existing ->
                    existing.copy(
                        detail = existing.detail?.withUpdatedMessage(result.value),
                        revealingMessageIds = existing.revealingMessageIds - messageId,
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                state.update { existing ->
                    existing.copy(
                        revealingMessageIds = existing.revealingMessageIds - messageId,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun deleteMessage(messageId: String) {
        val current = state.current
        val detail = current.detail ?: return
        val message = detail.messages.firstOrNull { it.messageId == messageId } ?: return
        if (message.senderUserId != current.viewerUserId || message.deletedAt != null) return
        if (messageId in current.isDeletingMessageIds) return

        state.update { existing ->
            existing.copy(
                isDeletingMessageIds = existing.isDeletingMessageIds + messageId,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.deleteMessage(messageId)) {
            is AppResult.Success -> {
                state.update { existing ->
                    existing.copy(
                        detail = existing.detail?.withUpdatedMessage(result.value),
                        isDeletingMessageIds = existing.isDeletingMessageIds - messageId,
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                state.update { existing ->
                    existing.copy(
                        isDeletingMessageIds = existing.isDeletingMessageIds - messageId,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun reportMessage(
        messageId: String,
        category: String,
    ) {
        val current = state.current
        val message = current.detail?.messages?.firstOrNull { it.messageId == messageId } ?: return
        // Only someone else's message, once.
        if (message.senderUserId == current.viewerUserId || messageId in current.reportedMessageIds) return
        when (val result = repository.reportMessage(message.senderUserId, messageId, category)) {
            is AppResult.Success ->
                state.update { existing ->
                    existing.copy(
                        reportedMessageIds = existing.reportedMessageIds + messageId,
                        reportFeedback = "Thanks, we'll review that message. You can also block them from their profile.",
                        errorMessage = null,
                    )
                }

            is AppResult.Failure -> state.update { existing -> existing.copy(errorMessage = result.error.message) }
        }
    }
}

private fun List<PendingMessageUi>.withFailed(
    idempotencyKey: String,
    failed: Boolean,
): List<PendingMessageUi> = map { if (it.idempotencyKey == idempotencyKey) it.copy(failed = failed) else it }
