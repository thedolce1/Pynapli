package com.pynapli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.conversation.MetInPersonCallbacks
import com.pynapli.app.conversation.PendingMessageActions
import com.pynapli.app.conversation.ViewOnceCallbacks
import com.pynapli.app.messages.MessagesStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The conversation action callbacks the open-conversation UI fires, bundled out of the App.kt
 * shell. Behavior-preserving: each lambda does exactly what its inline `val` did. `dismiss`
 * reads the current conversation id from the holder's state at call time, so the bundle stays
 * stable across recompositions (no per-frame relocation).
 */
@Immutable
internal data class ConversationActions(
    val dismiss: () -> Unit,
    val onDraftChanged: (String) -> Unit,
    val onSend: () -> Unit,
    val onLoadOlder: () -> Unit,
    val onInvitePartner: () -> Unit,
    val onAcceptInvite: () -> Unit,
    val onDeclineInvite: () -> Unit,
    val onLeave: () -> Unit,
    val onDeleteMessage: (String) -> Unit,
    val onRevealMedia: (String) -> Unit,
    val onReportMessage: (messageId: String, category: String) -> Unit = { _, _ -> },
    val onOpenStore: () -> Unit = {},
    val metInPerson: MetInPersonCallbacks = MetInPersonCallbacks(),
    // MC-VO: the composer's "View once" chip and the recipient's one-time viewer.
    val viewOnce: ViewOnceCallbacks = ViewOnceCallbacks(),
    // MC-6 (M31): Retry and Delete on a "Not sent" bubble.
    val pendingMessages: PendingMessageActions = PendingMessageActions(),
    // Unmatch (S2-1): ends the match, closes the chat, refetches the inbox.
    val onUnmatch: () -> Unit = {},
    // "Unmatch and report" (S2-1): a profile report with this category, then the unmatch.
    val onUnmatchAndReport: (category: String) -> Unit = {},
    // MC-2 (M7): Block from the 1:1 overflow menu: blocks, closes the chat, refetches the inbox.
    val onBlockParticipant: () -> Unit = {},
    // MC-2 (M7): Report from the 1:1 overflow menu: a profile report on the other person.
    val onReportParticipant: (category: String) -> Unit = {},
)

@Composable
internal fun rememberConversationActions(
    scope: CoroutineScope,
    conversationStateHolder: ConversationStateHolder,
    messagesStateHolder: MessagesStateHolder,
    onOpenStore: () -> Unit = {},
): ConversationActions =
    remember(scope, conversationStateHolder, messagesStateHolder) {
        ConversationActions(
            dismiss = {
                val conversationId =
                    conversationStateHolder.state.value.detail
                        ?.conversation
                        ?.conversationId
                scope.launch { conversationStateHolder.sendTypingStopped(conversationId) }
                conversationStateHolder.dismiss()
            },
            onDraftChanged = { value ->
                conversationStateHolder.updateDraft(value)
                scope.launch { conversationStateHolder.sendTypingSignal(value.isNotBlank()) }
            },
            onSend = { scope.launch { conversationStateHolder.sendDraft() } },
            onLoadOlder = { scope.launch { conversationStateHolder.loadOlderMessages() } },
            onInvitePartner = {
                scope.launch {
                    conversationStateHolder.inviteLinkedPartner()
                    messagesStateHolder.refreshSilently()
                }
            },
            onAcceptInvite = {
                scope.launch {
                    conversationStateHolder.acceptPartnerInvite()
                    messagesStateHolder.refreshSilently()
                }
            },
            onDeclineInvite = {
                scope.launch {
                    conversationStateHolder.declinePartnerInvite()
                    messagesStateHolder.refreshSilently()
                }
            },
            onLeave = {
                scope.launch {
                    conversationStateHolder.leaveConversation()
                    messagesStateHolder.refreshSilently()
                }
            },
            onDeleteMessage = { messageId ->
                scope.launch {
                    conversationStateHolder.deleteMessage(messageId)
                    messagesStateHolder.refreshSilently()
                }
            },
            onOpenStore = {
                conversationStateHolder.dismiss()
                onOpenStore()
            },
            onReportMessage = { messageId, category ->
                scope.launch { conversationStateHolder.reportMessage(messageId, category) }
            },
            onRevealMedia = { messageId ->
                scope.launch { conversationStateHolder.revealMedia(messageId) }
            },
            onUnmatch = {
                scope.launch {
                    if (conversationStateHolder.unmatch()) messagesStateHolder.refreshSilently()
                }
            },
            onUnmatchAndReport = { category ->
                scope.launch {
                    if (conversationStateHolder.unmatchAndReport(category)) messagesStateHolder.refreshSilently()
                }
            },
            onBlockParticipant = {
                scope.launch {
                    if (conversationStateHolder.blockParticipant()) messagesStateHolder.refreshSilently()
                }
            },
            onReportParticipant = { category ->
                scope.launch { conversationStateHolder.reportParticipant(category) }
            },
            viewOnce =
                ViewOnceCallbacks(
                    onPendingChange = conversationStateHolder::setPendingPhotoViewOnce,
                    onOpen = { messageId ->
                        scope.launch {
                            conversationStateHolder.openViewOnce(messageId)
                            messagesStateHolder.refreshSilently()
                        }
                    },
                    onDismissViewer = conversationStateHolder::closeViewOnce,
                ),
            pendingMessages =
                PendingMessageActions(
                    onRetry = { key -> scope.launch { conversationStateHolder.retryPendingMessage(key) } },
                    onDiscard = conversationStateHolder::discardPendingMessage,
                ),
            metInPerson =
                MetInPersonCallbacks(
                    onMenuOpened = { scope.launch { conversationStateHolder.loadMetInPersonOffers() } },
                    onOpen = conversationStateHolder::openMetInPerson,
                    onIncludePartnerChange = conversationStateHolder::setMetInPersonIncludePartner,
                    onConfirm = { scope.launch { conversationStateHolder.confirmMetInPerson() } },
                    onTakeBack = { scope.launch { conversationStateHolder.takeBackMetInPerson() } },
                    onDismiss = conversationStateHolder::dismissMetInPerson,
                ),
        )
    }
