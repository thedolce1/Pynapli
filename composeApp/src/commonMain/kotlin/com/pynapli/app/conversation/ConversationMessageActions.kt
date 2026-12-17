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
    // MC-6 (M31): text sends go out one at a time, in the order they were typed, while the composer stays free.
    private val sendMutex = Mutex()
    private var sendsInFlight = 0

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
     * earlier one. Confirmed, the server's message replaces the bubble; refused (or unanswered), the bubble turns
     * "Not sent" and keeps its key for [retryPendingMessage]. The field keeps focus and whatever is typed meanwhile
     * (M15).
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
        state.update { existing ->
            existing.copy(
                draft = "",
                pendingMessages = existing.pendingMessages + pending,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }
        deliver(conversationId, pending)
    }

    /** MC-6 (M31): sends a "Not sent" bubble again under the same idempotency key, so it can never post twice. */
    suspend fun retryPendingMessage(idempotencyKey: String) {
        val current = state.current
        val conversationId = current.detail?.conversation?.conversationId ?: return
        val pending = current.pendingMessages.firstOrNull { it.idempotencyKey == idempotencyKey && it.failed } ?: return
        state.update { existing ->
            existing.copy(
                pendingMessages = existing.pendingMessages.withFailed(idempotencyKey, failed = false),
                errorMessage = null,
            )
        }
        deliver(conversationId, pending.copy(failed = false))
    }

    /** MC-6 (M31): drops a "Not sent" bubble the person gave up on. */
    fun discardPendingMessage(idempotencyKey: String) {
        state.update { existing ->
            val kept = existing.pendingMessages.filterNot { it.idempotencyKey == idempotencyKey && it.failed }
            existing.copy(pendingMessages = kept)
        }
    }

    private suspend fun deliver(
        conversationId: String,
        pending: PendingMessageUi,
    ) {
        sendsInFlight += 1
        state.update { it.copy(isSending = true) }
        var result: AppResult<MessageDto>? = null
        try {
            result =
                sendMutex.withLock {
                    // Waited its turn: skip it if the chat closed or changed, or the bubble is gone.
                    if (state.current.ownsPending(conversationId, pending.idempotencyKey)) {
                        repository.sendMessage(conversationId, pending.body, pending.idempotencyKey)
                    } else {
                        null
                    }
                }
        } finally {
            sendsInFlight -= 1
            val idle = sendsInFlight == 0
            state.update { existing ->
                val settled = if (idle) existing.copy(isSending = false) else existing
                if (settled.detail?.conversation?.conversationId != conversationId) {
                    settled
                } else {
                    settled.withSendOutcome(pending.idempotencyKey, result)
                }
            }
        }
        when (val outcome = result) {
            is AppResult.Success -> sendTypingStopped(conversationId)
            is AppResult.Failure -> onSendRefused(conversationId, outcome.error)
            null -> Unit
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

/** MC-6 (M31): [idempotencyKey] is still a bubble of [conversationId], the open chat, waiting to be sent. */
private fun ConversationUiState.ownsPending(
    conversationId: String,
    idempotencyKey: String,
): Boolean =
    detail?.conversation?.conversationId == conversationId &&
        pendingMessages.any { it.idempotencyKey == idempotencyKey && !it.failed }

/**
 * MC-6 (M31): the server's answer for one pending bubble. Confirmed: the bubble leaves and the message joins the
 * thread (by id, so a refetch that already brought it never doubles it). Refused, or no answer at all (cancelled): the
 * bubble stays as "Not sent" with the server's reason.
 */
private fun ConversationUiState.withSendOutcome(
    idempotencyKey: String,
    result: AppResult<MessageDto>?,
): ConversationUiState =
    when (result) {
        is AppResult.Success ->
            copy(
                detail = detail?.withAppendedMessage(result.value),
                pendingMessages = pendingMessages.filterNot { it.idempotencyKey == idempotencyKey },
                errorMessage = null,
            )
        is AppResult.Failure ->
            copy(
                pendingMessages = pendingMessages.withFailed(idempotencyKey, failed = true),
                errorMessage = result.error.message,
            )
        null -> copy(pendingMessages = pendingMessages.withFailed(idempotencyKey, failed = true))
    }

private fun List<PendingMessageUi>.withFailed(
    idempotencyKey: String,
    failed: Boolean,
): List<PendingMessageUi> = map { if (it.idempotencyKey == idempotencyKey) it.copy(failed = failed) else it }
