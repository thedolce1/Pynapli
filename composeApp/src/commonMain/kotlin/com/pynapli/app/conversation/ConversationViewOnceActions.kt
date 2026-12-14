package com.pynapli.app.conversation

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.delay

/** MC-VO: how long an opened view-once photo stays on screen. */
const val VIEW_ONCE_SECONDS: Int = 10

/** MC-VO: the open view-once viewer. Closing it (state set to null) releases the photo's bytes. */
@Immutable
data class ViewOnceViewerState(
    val messageId: String,
    val phase: ViewOncePhase,
)

@Immutable
sealed interface ViewOncePhase {
    /** The secure sheet is up; the bytes are on their way. */
    data object Loading : ViewOncePhase

    /** On screen, counting down. Not a data class: the bytes compare by identity, never by content. */
    class Showing(
        val bytes: ByteArray,
        val secondsLeft: Int,
    ) : ViewOncePhase

    data class Error(
        val message: String,
    ) : ViewOncePhase
}

/**
 * MC-VO: the view-once side of the open conversation: the composer's "View once" chip and the recipient's
 * one-time viewer. The server spends the view when it hands the bytes over (not when the viewer closes), so
 * every path that gets bytes marks the bubble "Opened" at once; the canonical refetch confirms it.
 */
internal class ConversationViewOnceActions(
    private val repository: ConversationRepository,
    private val state: ConversationStateAccess,
    private val refreshOpenConversation: suspend () -> Unit,
) {
    // Bumped on every open and close, so a countdown (or a load) that outlived its viewer stops touching state.
    private var session = 0

    fun setPendingPhotoViewOnce(enabled: Boolean) {
        state.update { it.copy(pendingPhotoViewOnce = enabled) }
    }

    suspend fun open(messageId: String) {
        val current = state.current
        if (current.viewOnceViewer != null) return
        val message = current.detail?.messages?.firstOrNull { it.messageId == messageId } ?: return
        val canOpen =
            message.viewOnce &&
                !message.viewOnceOpened &&
                message.deletedAt == null &&
                message.senderUserId != current.viewerUserId
        if (!canOpen) return
        val token = ++session
        state.update {
            it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Loading), errorMessage = null)
        }
        when (val result = repository.openViewOncePhoto(messageId)) {
            is ViewOnceOpenResult.Opened -> {
                markOpened(messageId)
                if (session != token) return
                showCountdown(token, messageId, result.photo.bytes)
            }

            ViewOnceOpenResult.AlreadyOpened -> {
                markOpened(messageId)
                closeIfCurrent(token)
                refreshOpenConversation()
            }

            ViewOnceOpenResult.Unavailable -> {
                closeIfCurrent(token)
                state.update { it.copy(errorMessage = "This photo is no longer available.") }
                refreshOpenConversation()
            }

            is ViewOnceOpenResult.Failed -> {
                if (session != token) return
                state.update {
                    it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Error(result.message)))
                }
            }
        }
    }

    fun close() {
        session++
        if (state.current.viewOnceViewer != null) state.update { it.copy(viewOnceViewer = null) }
    }

    private suspend fun showCountdown(
        token: Int,
        messageId: String,
        bytes: ByteArray,
    ) {
        for (secondsLeft in VIEW_ONCE_SECONDS downTo 1) {
            if (session != token) return
            state.update {
                it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Showing(bytes, secondsLeft)))
            }
            delay(ONE_SECOND_MILLIS)
        }
        closeIfCurrent(token)
    }

    private fun closeIfCurrent(token: Int) {
        if (session == token) close()
    }

    private fun markOpened(messageId: String) {
        state.update { existing ->
            val detail = existing.detail ?: return@update existing
            val message = detail.messages.firstOrNull { it.messageId == messageId } ?: return@update existing
            existing.copy(detail = detail.withUpdatedMessage(message.copy(viewOnceOpened = true)))
        }
    }

    private companion object {
        const val ONE_SECOND_MILLIS = 1_000L
    }
}
