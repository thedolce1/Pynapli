package com.pynapli.app.conversation

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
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
 *
 * [close] ends the viewer for good and drops the bytes: the holder calls it before any other conversation (or
 * none) takes the screen, and the shells call it on any trip to the background or loss of focus and on sign-out.
 * A load or countdown that outlives its viewer (another open, a conversation change) never writes the photo back:
 * it checks its session and that the viewer still shows its photo in the conversation it was opened from. It fails
 * closed: while it still owns the viewer (no close or newer open since) but that check fails, or it is cancelled,
 * it closes the viewer instead of leaving the photo up with no countdown.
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
        val conversationId = current.detail?.conversation?.conversationId ?: return
        val token = ++session
        state.update {
            it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Loading), errorMessage = null)
        }
        val result =
            try {
                repository.openViewOncePhoto(messageId)
            } catch (cancelled: CancellationException) {
                closeIfOwned(token)
                throw cancelled
            }
        // The bubble is spent whatever happened to the viewer meanwhile; markOpened touches only this conversation.
        if (result is ViewOnceOpenResult.Opened || result is ViewOnceOpenResult.AlreadyOpened) markOpened(messageId)
        // Closed, backgrounded, another photo or another conversation meanwhile: nothing of this open is shown.
        if (!isCurrent(token, conversationId, messageId)) {
            closeIfOwned(token)
            return
        }
        when (result) {
            is ViewOnceOpenResult.Opened -> showCountdown(token, conversationId, messageId, result.photo.bytes)

            ViewOnceOpenResult.AlreadyOpened -> {
                close()
                refreshOpenConversation()
            }

            ViewOnceOpenResult.Unavailable -> {
                close()
                state.update { it.copy(errorMessage = "This photo is no longer available.") }
                refreshOpenConversation()
            }

            is ViewOnceOpenResult.Failed ->
                state.update {
                    it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Error(result.message)))
                }
        }
    }

    /** Ends the viewer (if any) and drops its bytes; a pending load or countdown never brings it back. */
    fun close() {
        session++
        if (state.current.viewOnceViewer != null) state.update { it.copy(viewOnceViewer = null) }
    }

    // Fail closed: the open behind [token] still owns the viewer (no close or newer open since), so it ends it.
    private fun closeIfOwned(token: Int) {
        if (session == token) close()
    }

    private suspend fun showCountdown(
        token: Int,
        conversationId: String,
        messageId: String,
        bytes: ByteArray,
    ) {
        // However it ends (the 10 seconds, the conversation no longer its own, cancelled), the photo goes with it.
        try {
            for (secondsLeft in VIEW_ONCE_SECONDS downTo 1) {
                if (!isCurrent(token, conversationId, messageId)) return
                state.update {
                    it.copy(viewOnceViewer = ViewOnceViewerState(messageId, ViewOncePhase.Showing(bytes, secondsLeft)))
                }
                delay(ONE_SECOND_MILLIS)
            }
        } finally {
            closeIfOwned(token)
        }
    }

    // This open is still the one on screen: no close or newer open since, and its conversation is still the open one.
    private fun isCurrent(
        token: Int,
        conversationId: String,
        messageId: String,
    ): Boolean {
        val current = state.current
        return session == token &&
            current.viewOnceViewer?.messageId == messageId &&
            current.detail?.conversation?.conversationId == conversationId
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
