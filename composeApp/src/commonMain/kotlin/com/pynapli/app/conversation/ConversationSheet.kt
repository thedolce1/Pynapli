package com.pynapli.app.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliConfirmDialog
import com.pynapli.app.design.PynapliContentWidth
import com.pynapli.app.design.PynapliMaxWidthColumn
import com.pynapli.app.profile.BlockConfirmDialog
import com.pynapli.app.profile.ReportCategoryDialog
import com.pynapli.shared.network.dto.ConversationParticipantDto

@Composable
fun ConversationSheet(
    state: ConversationUiState,
    onDismiss: () -> Unit,
    onDraftChanged: (String) -> Unit,
    onSend: () -> Unit,
    onLoadOlder: () -> Unit,
    linkedPartnerUserId: String? = null,
    onInvitePartner: () -> Unit = {},
    onAcceptInvite: () -> Unit = {},
    onDeclineInvite: () -> Unit = {},
    onLeaveConversation: () -> Unit = {},
    onDeleteMessage: (String) -> Unit = {},
    onReportMessage: (messageId: String, category: String) -> Unit = { _, _ -> },
    onOpenStore: () -> Unit = {},
    viewOnceCallbacks: ViewOnceCallbacks = ViewOnceCallbacks(),
    // MC-6 (M31): Retry and Delete on a "Not sent" bubble.
    pendingMessageActions: PendingMessageActions = PendingMessageActions(),
    onRevealMedia: (String) -> Unit = {},
    onPickPhoto: () -> Unit = {},
    onOpenParticipantProfile: ((ConversationParticipantDto) -> Unit)? = null,
    metInPersonCallbacks: MetInPersonCallbacks = MetInPersonCallbacks(),
    // Unmatch (S2-1): offered in the overflow menu for a matched chat, after a confirmation.
    onUnmatch: (() -> Unit)? = null,
    // "Unmatch and report" (S2-1): the same confirmation offers reporting them first.
    onUnmatchAndReport: ((category: String) -> Unit)? = null,
    // MC-2 (M7): Block and Report the other person of a 1:1 chat from the overflow menu, after a confirmation.
    onBlockParticipant: (() -> Unit)? = null,
    onReportParticipant: ((category: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (!state.visible) return
    MetInPersonSheetHost(state, metInPersonCallbacks)
    val unmatchAction = rememberUnmatchAction(state, onUnmatch, onUnmatchAndReport)
    val safetyMenu = rememberSafetyMenu(state, onBlockParticipant, onReportParticipant)
    val leaveAction = rememberLeaveAction(state, onLeaveConversation)
    val membersAction = rememberGroupMembersAction(state, onOpenParticipantProfile)

    val title = state.conversationTitle()

    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
        // Not secure, on purpose (founder, SEC-3 review): members need screenshots of a chat as
        // harassment evidence for a report, as on Grindr. Chat photos still skip the disk cache.
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ConversationHeader(
                title = title,
                onDismiss = onDismiss,
                participant = onOpenParticipantProfile?.let { state.detail?.conversation?.primaryOtherParticipant(state.viewerUserId) },
                onOpenParticipantProfile = onOpenParticipantProfile ?: {},
                metInPersonMenu = state.metInPersonMenuUi().takeIf { state.detail != null && !state.isViewerInvited },
                onMetInPersonMenuOpened = metInPersonCallbacks.onMenuOpened,
                onMetInPerson = metInPersonCallbacks.onOpen,
                onUnmatch = unmatchAction,
                safetyMenu = safetyMenu,
                leave = leaveAction,
                onOpenGroupMembers = membersAction,
            )

            ConversationContent(
                state = state,
                linkedPartnerUserId = linkedPartnerUserId,
                onDraftChanged = onDraftChanged,
                onSend = onSend,
                onLoadOlder = onLoadOlder,
                onInvitePartner = onInvitePartner,
                onAcceptInvite = onAcceptInvite,
                onDeclineInvite = onDeclineInvite,
                onDeleteMessage = onDeleteMessage,
                onReportMessage = onReportMessage,
                viewOnceCallbacks = viewOnceCallbacks,
                pendingMessageActions = pendingMessageActions,
                onRevealMedia = onRevealMedia,
                onPickPhoto = onPickPhoto,
                fillAvailableHeight = false,
                showPartnerStatusFeedback = true,
            )
        }
    }
}

@Composable
fun ConversationScreen(
    state: ConversationUiState,
    onBack: () -> Unit,
    onProfileIconClick: () -> Unit = {},
    onOpenParticipantProfile: (ConversationParticipantDto) -> Unit = {},
    onDraftChanged: (String) -> Unit,
    onSend: () -> Unit,
    onLoadOlder: () -> Unit,
    linkedPartnerUserId: String? = null,
    onInvitePartner: () -> Unit = {},
    onAcceptInvite: () -> Unit = {},
    onDeclineInvite: () -> Unit = {},
    onLeaveConversation: () -> Unit = {},
    onDeleteMessage: (String) -> Unit = {},
    onReportMessage: (messageId: String, category: String) -> Unit = { _, _ -> },
    onOpenStore: () -> Unit = {},
    viewOnceCallbacks: ViewOnceCallbacks = ViewOnceCallbacks(),
    // MC-6 (M31): Retry and Delete on a "Not sent" bubble.
    pendingMessageActions: PendingMessageActions = PendingMessageActions(),
    onRevealMedia: (String) -> Unit = {},
    onPickPhoto: () -> Unit = {},
    metInPersonCallbacks: MetInPersonCallbacks = MetInPersonCallbacks(),
    // Unmatch (S2-1): offered in the overflow menu for a matched chat, after a confirmation.
    onUnmatch: (() -> Unit)? = null,
    // "Unmatch and report" (S2-1): the same confirmation offers reporting them first.
    onUnmatchAndReport: ((category: String) -> Unit)? = null,
    // MC-2 (M7): Block and Report the other person of a 1:1 chat from the overflow menu, after a confirmation.
    onBlockParticipant: (() -> Unit)? = null,
    onReportParticipant: ((category: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    MetInPersonSheetHost(state, metInPersonCallbacks)
    val unmatchAction = rememberUnmatchAction(state, onUnmatch, onUnmatchAndReport)
    val safetyMenu = rememberSafetyMenu(state, onBlockParticipant, onReportParticipant)
    val leaveAction = rememberLeaveAction(state, onLeaveConversation)
    val membersAction = rememberGroupMembersAction(state, onOpenParticipantProfile)
    PynapliMaxWidthColumn(
        maxWidth = PynapliContentWidth.Conversation,
        modifier = modifier,
        columnModifier = Modifier.testTag(ConversationTestTags.fullScreen),
    ) {
        FullScreenConversationHeader(
            state = state,
            onBack = onBack,
            onOpenParticipantProfile = onOpenParticipantProfile,
            onMetInPerson = metInPersonCallbacks.onOpen,
            onMetInPersonMenuOpened = metInPersonCallbacks.onMenuOpened,
            onUnmatch = unmatchAction,
            safetyMenu = safetyMenu,
            leave = leaveAction,
            onOpenGroupMembers = membersAction,
        )
        ConversationContent(
            state = state,
            linkedPartnerUserId = linkedPartnerUserId,
            onDraftChanged = onDraftChanged,
            onSend = onSend,
            onLoadOlder = onLoadOlder,
            onInvitePartner = onInvitePartner,
            onAcceptInvite = onAcceptInvite,
            onDeclineInvite = onDeclineInvite,
            onDeleteMessage = onDeleteMessage,
            onReportMessage = onReportMessage,
            viewOnceCallbacks = viewOnceCallbacks,
            pendingMessageActions = pendingMessageActions,
            onRevealMedia = onRevealMedia,
            onPickPhoto = onPickPhoto,
            fillAvailableHeight = true,
            showPartnerStatusFeedback = false,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            onEscape = onBack,
        )
    }
}

@Composable
private fun ColumnScope.ConversationContent(
    state: ConversationUiState,
    linkedPartnerUserId: String?,
    onDraftChanged: (String) -> Unit,
    onSend: () -> Unit,
    onLoadOlder: () -> Unit,
    onInvitePartner: () -> Unit,
    onAcceptInvite: () -> Unit,
    onDeclineInvite: () -> Unit,
    onDeleteMessage: (String) -> Unit,
    onReportMessage: (messageId: String, category: String) -> Unit,
    viewOnceCallbacks: ViewOnceCallbacks,
    pendingMessageActions: PendingMessageActions,
    onRevealMedia: (String) -> Unit,
    onPickPhoto: () -> Unit,
    fillAvailableHeight: Boolean,
    showPartnerStatusFeedback: Boolean,
    modifier: Modifier = Modifier,
    onEscape: (() -> Unit)? = null,
) {
    // The message whose "Report" flag was tapped; the reason dialog shows while it is set.
    var reportingMessageId by remember { mutableStateOf<String?>(null) }
    // Deleting a message (for everyone) can't be undone: confirm first.
    var confirmDeleteMessageId by remember { mutableStateOf<String?>(null) }
    confirmDeleteMessageId?.let { messageId ->
        PynapliConfirmDialog(
            title = "Delete this message?",
            body = "It will be removed for everyone in this chat.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                confirmDeleteMessageId = null
                onDeleteMessage(messageId)
            },
            onDismiss = { confirmDeleteMessageId = null },
        )
    }
    when {
        state.isOpening -> {
            Box(
                modifier =
                    modifier
                        .fillMaxWidth()
                        .then(if (fillAvailableHeight) Modifier.weight(1f) else Modifier.heightIn(min = 180.dp)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }

        state.errorMessage != null && state.detail == null -> {
            Box(
                modifier =
                    modifier
                        .fillMaxWidth()
                        .then(if (fillAvailableHeight) Modifier.weight(1f) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = state.errorMessage,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        else -> {
            Column(
                modifier = modifier.then(if (fillAvailableHeight) Modifier.weight(1f) else Modifier),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConversationPartnerActions(
                    state = state,
                    linkedPartnerUserId = linkedPartnerUserId,
                    onInvitePartner = onInvitePartner,
                    onAcceptInvite = onAcceptInvite,
                    onDeclineInvite = onDeclineInvite,
                    showPartnerStatusFeedback = showPartnerStatusFeedback,
                )
                MessageList(
                    messages = state.detail?.messages.orEmpty(),
                    viewerUserId = state.viewerUserId,
                    senderDisplayNames =
                        state.detail
                            ?.conversation
                            ?.participants
                            ?.associate { participant -> participant.userId to participant.displayName }
                            .orEmpty(),
                    hasOlderMessages = state.detail?.nextCursor != null,
                    isLoadingOlder = state.isLoadingOlder,
                    isDeletingMessageIds = state.isDeletingMessageIds,
                    revealingMessageIds = state.revealingMessageIds,
                    onLoadOlder = onLoadOlder,
                    onDeleteMessage = { messageId -> confirmDeleteMessageId = messageId },
                    reportedMessageIds = state.reportedMessageIds,
                    onReportMessage = { messageId -> reportingMessageId = messageId },
                    onRevealMedia = onRevealMedia,
                    onOpenViewOnce = viewOnceCallbacks.onOpen,
                    isGroup = state.detail?.conversation?.kind == "group",
                    pendingMessages = state.pendingMessages,
                    pendingActions = pendingMessageActions,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .then(if (fillAvailableHeight) Modifier.weight(1f) else Modifier.heightIn(min = 220.dp, max = 430.dp)),
                )
                TypingIndicator(participants = state.typingParticipants)
                state.reportFeedback?.let { feedback ->
                    Text(
                        text = feedback,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                reportingMessageId?.let { messageId ->
                    ReportCategoryDialog(
                        isSubmitting = false,
                        title = "Report this message",
                        onSubmit = { category, _ ->
                            reportingMessageId = null
                            onReportMessage(messageId, category)
                        },
                        onDismiss = { reportingMessageId = null },
                    )
                }
                if (!state.isViewerInvited) {
                    Composer(
                        draft = state.draft,
                        canSend = state.canSend,
                        isSendingPhoto = state.isSendingPhoto,
                        isOverLimit = state.draftOverLimit,
                        remainingCharacters = state.draftRemaining,
                        errorMessage = state.errorMessage,
                        onDraftChanged = onDraftChanged,
                        onSend = onSend,
                        onPickPhoto = onPickPhoto,
                        photoViewOnce = state.pendingPhotoViewOnce,
                        onPhotoViewOnceChange = viewOnceCallbacks.onPendingChange,
                        onEscape = onEscape,
                    )
                }
                state.viewOnceViewer?.let { viewer ->
                    ViewOnceViewer(viewer = viewer, onDismiss = viewOnceCallbacks.onDismissViewer)
                }
            }
        }
    }
}

/** Callbacks for the "We've met in person" item and sheet; all default to no-ops. */
class MetInPersonCallbacks(
    val onMenuOpened: () -> Unit = {},
    val onOpen: (subjectUserId: String) -> Unit = {},
    val onIncludePartnerChange: (Boolean) -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onTakeBack: () -> Unit = {},
    val onDismiss: () -> Unit = {},
)

@Composable
private fun MetInPersonSheetHost(
    state: ConversationUiState,
    callbacks: MetInPersonCallbacks,
) {
    val ui = state.metInPersonSheetUi() ?: return
    MetInPersonSheet(
        ui = ui,
        onIncludePartnerChange = callbacks.onIncludePartnerChange,
        onConfirm = callbacks.onConfirm,
        onTakeBack = callbacks.onTakeBack,
        onDismiss = callbacks.onDismiss,
    )
}

/**
 * Unmatch (S2-1): the overflow menu's action for a chat the server says is a match
 * ([com.pynapli.shared.network.dto.ConversationDto.matchedUserId]), behind a confirmation. Null (no menu
 * item) when there is no match, the viewer is only invited, or the caller doesn't offer it.
 */
@Composable
private fun rememberUnmatchAction(
    state: ConversationUiState,
    onUnmatch: (() -> Unit)?,
    onUnmatchAndReport: ((category: String) -> Unit)?,
): (() -> Unit)? {
    val conversation = state.detail?.conversation
    // Keyed on the conversation, so a dialog left open never reappears over the next matched chat.
    var step by remember(conversation?.conversationId) { mutableStateOf(UnmatchStep.Closed) }
    // Set once the person confirmed: the dialog stays up (busy) until the request ends, then closes.
    var submitted by remember(conversation?.conversationId) { mutableStateOf(false) }
    LaunchedEffect(state.isUnmatching) {
        if (!state.isUnmatching && submitted) {
            submitted = false
            step = UnmatchStep.Closed
        }
    }
    if (conversation == null) return null
    val matchedUserId = conversation.matchedUserId
    if (onUnmatch == null || matchedUserId == null || state.isViewerInvited) return null
    val name =
        conversation.participants
            .firstOrNull { it.userId == matchedUserId }
            ?.displayName
            ?.takeIf { it.isNotBlank() }
    when (step) {
        UnmatchStep.Closed -> Unit
        // P-8: the target of a Psync couple group with both partners in it ends the match with BOTH (the server
        // decides, ConversationDto.unmatchEndsPsyncMatch). Named copy would name one partner while ending two,
        // and the combined report would file against a partner the person did not choose, so neither is offered:
        // reporting one person stays on the message and profile report paths.
        UnmatchStep.Confirm ->
            if (conversation.unmatchEndsPsyncMatch) {
                PynapliConfirmDialog(
                    title = "Unmatch this couple?",
                    body =
                        "This ends your match with both of them and closes this chat for everyone. You won't " +
                            "see them in Swipe again, and you can't message, flirt or ask for albums. They won't " +
                            "be notified. To report one of them, use Report on their message or profile.",
                    confirmLabel = "Unmatch",
                    destructive = true,
                    isBusy = state.isUnmatching,
                    onConfirm = {
                        submitted = true
                        onUnmatch()
                    },
                    onDismiss = { if (!state.isUnmatching) step = UnmatchStep.Closed },
                )
            } else {
                UnmatchNamedConfirmDialog(
                    name = name,
                    state = state,
                    onConfirm = {
                        submitted = true
                        onUnmatch()
                    },
                    onDismiss = { if (!state.isUnmatching) step = UnmatchStep.Closed },
                    onReport = onUnmatchAndReport?.let { { step = UnmatchStep.Report } },
                )
            }
        UnmatchStep.Report ->
            ReportCategoryDialog(
                isSubmitting = state.isUnmatching,
                title = if (name != null) "Report $name and unmatch" else "Report and unmatch",
                onSubmit = { category, _ ->
                    submitted = true
                    onUnmatchAndReport?.invoke(category)
                },
                onDismiss = { if (!state.isUnmatching) step = UnmatchStep.Closed },
            )
    }
    return { step = UnmatchStep.Confirm }
}

/** The ordinary Unmatch confirmation, naming the one person it ends the match with, with "Unmatch and report". */
@Composable
private fun UnmatchNamedConfirmDialog(
    name: String?,
    state: ConversationUiState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onReport: (() -> Unit)?,
) {
    PynapliConfirmDialog(
        title = if (name != null) "Unmatch $name?" else "Unmatch?",
        body =
            "This chat closes for both of you. You won't see each other in Swipe again, and you " +
                "can't message, flirt or ask for albums. They won't be notified. If they did something " +
                "wrong, choose Unmatch and report.",
        confirmLabel = "Unmatch",
        destructive = true,
        isBusy = state.isUnmatching,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        secondaryLabel = "Unmatch and report".takeIf { onReport != null },
        onSecondary = onReport,
    )
}

private enum class UnmatchStep { Closed, Confirm, Report }

/**
 * MC-2 (M7): the 1:1 overflow menu's Block and Report ([ConversationUiState.directCounterpart]), each behind the
 * same dialog the profile uses. Null (no items) for a group, an invited viewer, or a caller that doesn't offer them.
 * No "Also block {partner}" tick here: the chat has no profile loaded, so it can't know whether a partner is
 * visible to the viewer (the profile peek offers it).
 */
@Composable
private fun rememberSafetyMenu(
    state: ConversationUiState,
    onBlock: (() -> Unit)?,
    onReport: ((category: String) -> Unit)?,
): ConversationSafetyMenu? {
    val counterpart = state.directCounterpart
    var dialog by remember(state.detail?.conversation?.conversationId) { mutableStateOf(SafetyDialog.Closed) }
    if (onBlock == null || onReport == null || counterpart == null) return null
    val name = counterpart.displayName.takeIf { it.isNotBlank() } ?: "this person"
    when (dialog) {
        SafetyDialog.Closed -> Unit
        SafetyDialog.Block ->
            BlockConfirmDialog(
                displayName = name,
                isBlocking = state.isBlocking,
                onConfirm = {
                    dialog = SafetyDialog.Closed
                    onBlock()
                },
                onDismiss = { dialog = SafetyDialog.Closed },
            )
        SafetyDialog.Report ->
            ReportCategoryDialog(
                isSubmitting = false,
                title = "Report $name",
                onSubmit = { category, _ ->
                    dialog = SafetyDialog.Closed
                    onReport(category)
                },
                onDismiss = { dialog = SafetyDialog.Closed },
            )
    }
    return ConversationSafetyMenu(
        onBlock = { dialog = SafetyDialog.Block },
        onReport = { dialog = SafetyDialog.Report },
    )
}

private enum class SafetyDialog { Closed, Block, Report }

/**
 * MC-3 (M4): the overflow menu's "Leave chat" for a group the viewer is an active member of
 * ([ConversationUiState.canLeaveGroup]), behind the leave confirmation. Both the Messages tab's full-screen chat
 * and the overlay sheet use it. Null (no item) otherwise. While the request runs ([ConversationUiState.isLeaving])
 * the item is disabled and reads "Leaving…", and the header says so too. On success the chat closes and the inbox
 * refreshes (AppConversationActions.onLeave).
 */
@Composable
private fun rememberLeaveAction(
    state: ConversationUiState,
    onLeave: () -> Unit,
): ConversationLeaveItem? {
    // Keyed on the conversation, so a dialog left open never reappears over the next chat.
    var confirm by remember(state.detail?.conversation?.conversationId) { mutableStateOf(false) }
    if (!state.canLeaveGroup) return null
    if (confirm) {
        PynapliConfirmDialog(
            title = "Leave this chat?",
            body = "You won't see new messages here. Someone would need to invite you back.",
            confirmLabel = "Leave",
            destructive = true,
            onConfirm = {
                confirm = false
                onLeave()
            },
            onDismiss = { confirm = false },
        )
    }
    return ConversationLeaveItem(isLeaving = state.isLeaving, onLeave = { if (!state.isLeaving) confirm = true })
}

object ConversationTestTags {
    fun deleteMessage(messageId: String): String = "conversation-delete-message-$messageId"

    fun reportMessage(messageId: String): String = "conversation-report-message-$messageId"

    fun messageBubble(messageId: String): String = "conversation-message-$messageId"

    fun pendingMessage(idempotencyKey: String): String = "conversation-pending-$idempotencyKey"

    fun retryMessage(idempotencyKey: String): String = "conversation-retry-$idempotencyKey"

    fun discardMessage(idempotencyKey: String): String = "conversation-discard-$idempotencyKey"

    fun senderLabel(messageId: String): String = "conversation-sender-label-$messageId"

    fun groupMember(userId: String): String = "conversation-group-member-$userId"

    const val typingIndicator: String = "conversation-typing-indicator"
    const val fullScreen: String = "conversation-full-screen"
    const val fullScreenHeader: String = "conversation-full-screen-header"
    const val unmatchMenuItem: String = "conversation-unmatch"
    const val blockMenuItem: String = "conversation-block"
    const val reportMenuItem: String = "conversation-report"
    const val leaveMenuItem: String = "conversation-leave"
    const val leavingStatus: String = "conversation-leaving"
    const val groupMembersSheet: String = "conversation-group-members"
}
