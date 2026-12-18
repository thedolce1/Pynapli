package com.pynapli.app.conversation

import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.media.PickedMediaForUpload
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.MatchDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class ConversationStateHolder(
    private val repository: ConversationRepository,
    private val idempotencyKeyFactory: () -> String = ::newMessageIdempotencyKey,
    // MC-2 (M7): the person a chat-overflow block removed, handed to the app-wide removal path
    // (ProfileDetailStateHolder.notifyBlocked) so their Grid and Favorites tiles and other chats leave without a refetch.
    private val onParticipantBlocked: (userId: String) -> Unit = {},
    // MC-4 (M9): whether the app (web: the browser tab) is visible. Hidden, a delta never refetches (and so never marks
    // read) the open chat: nobody is looking at it. The resume refresh marks it read on return.
    private val appVisible: () -> Boolean = { true },
    // MC-4 (M10): a read mark went through for this conversation; the inbox clears the row's unread locally.
    private val onConversationRead: (conversationId: String) -> Unit = {},
    // MC-4 (M11, M20): the chat ended for the viewer (unmatch, leave, block, or the server answering it is gone);
    // the inbox drops the row locally, older pages included.
    private val onConversationEnded: (conversationId: String) -> Unit = {},
) {
    private val _state = MutableStateFlow(ConversationUiState())
    val state: StateFlow<ConversationUiState> = _state.asStateFlow()

    private val stateAccess =
        object : ConversationStateAccess {
            override val current: ConversationUiState
                get() = _state.value

            override fun update(transform: (ConversationUiState) -> ConversationUiState) {
                _state.update(transform)
                retireDeliveredPending()
            }

            override fun set(value: ConversationUiState) {
                _state.value = value
                retireDeliveredPending()
            }
        }

    /**
     * MC-6: a pending or "Not sent" bubble whose key came back on one of the viewer's own messages (a refetch, a delta's
     * refetch, an open, a send's answer) was delivered, its answer only lost: it leaves, so the thread never shows the
     * message twice, once delivered and once "Not sent".
     */
    private fun retireDeliveredPending() {
        val current = _state.value
        val detail = current.detail ?: return
        val delivered = detail.messages.mapNotNullTo(mutableSetOf()) { it.clientIdempotencyKey }
        if (delivered.isEmpty()) return
        val conversationId = detail.conversation.conversationId
        messageActions.dropDelivered(conversationId, delivered)
        if (current.pendingMessages.none { it.idempotencyKey in delivered }) return
        _state.update { existing ->
            if (existing.detail?.conversation?.conversationId != conversationId) {
                existing
            } else {
                existing.copy(pendingMessages = existing.pendingMessages.filterNot { it.idempotencyKey in delivered })
            }
        }
    }

    private val typingCoordinator = ConversationTypingCoordinator(repository, stateAccess)
    private val messageActions =
        ConversationMessageActions(
            repository = repository,
            state = stateAccess,
            idempotencyKeyFactory = idempotencyKeyFactory,
            sendTypingStopped = typingCoordinator::sendTypingStopped,
            onSendRefused = { conversationId, error -> onSendRefused(conversationId, error) },
        )
    private val partnerActions =
        ConversationPartnerActionCoordinator(
            repository = repository,
            state = stateAccess,
            dismissConversation = ::endConversation,
        )
    private val viewOnceActions =
        ConversationViewOnceActions(
            repository = repository,
            state = stateAccess,
            refreshOpenConversation = { refreshOpenConversation() },
        )
    private val metInPersonActions =
        ConversationMetInPersonActions(
            repository = repository,
            state = stateAccess,
        )

    suspend fun openDirect(
        card: GridProfileCardUi,
        viewerUserId: String?,
    ) {
        startConversation(
            ConversationUiState(
                selectedCard = card,
                viewerUserId = viewerUserId,
                isOpening = true,
            ),
        )
        openWithResult(resultProvider = { repository.createDirectConversation(card.id) })
    }

    /**
     * The Grid profile's "Say something…" send (MESSAGING_SPEC "Starting from a profile"): gets or
     * creates the Grid direct conversation (the same server gate as the Message button, so the
     * recipient's first-message setting still decides) and posts [body] with the caller's
     * [idempotencyKey]. Leaves the open-conversation state alone; the caller opens the returned
     * conversation id afterwards, which refetches it over HTTP.
     */
    suspend fun sendFirstGridMessage(
        targetUserId: String,
        body: String,
        idempotencyKey: String,
    ): AppResult<String> {
        val conversationId =
            when (val opened = repository.createDirectConversation(targetUserId)) {
                is AppResult.Success -> opened.value.conversation.conversationId
                is AppResult.Failure -> return opened
            }
        return when (val sent = repository.sendMessage(conversationId, body, idempotencyKey)) {
            is AppResult.Success -> AppResult.Success(conversationId)
            is AppResult.Failure -> sent
        }
    }

    suspend fun openSwipeMatch(
        match: MatchDto,
        viewerUserId: String?,
    ) {
        // P-8: a Psync together match's ONE group (the couple and the target), named by the server: open it by
        // id. Get-or-create by user id would mint a 1:1 beside it. Older servers send no id: the 1:1, as before.
        match.conversationId?.let { conversationId ->
            openConversationById(
                conversationId = conversationId,
                viewerUserId = viewerUserId,
                title = match.matchedDisplayName ?: "Match",
            )
            return
        }
        startConversation(
            ConversationUiState(
                titleOverride = match.matchedDisplayName ?: "Match",
                viewerUserId = viewerUserId,
                isOpening = true,
            ),
        )
        openWithResult(
            resultProvider = { repository.createDirectConversation(match.matchedUserId, origin = "swipe") },
            titleForDetail = { detail, _ -> detail.conversation.titleFor(viewerUserId) },
        )
    }

    suspend fun openConversation(
        conversation: ConversationDto,
        viewerUserId: String?,
    ) {
        startConversation(
            ConversationUiState(
                titleOverride = conversation.titleFor(viewerUserId),
                viewerUserId = viewerUserId,
                detail =
                    ConversationDetailDto(
                        conversation = conversation,
                        messages = emptyList(),
                    ),
                isOpening = true,
            ),
        )
        openConversationDetail(conversation.conversationId, viewerUserId)
    }

    suspend fun openConversationById(
        conversationId: String,
        viewerUserId: String?,
        title: String = "Conversation",
    ) {
        startConversation(
            ConversationUiState(
                titleOverride = title,
                viewerUserId = viewerUserId,
                isOpening = true,
            ),
        )
        openConversationDetail(conversationId, viewerUserId)
    }

    /**
     * Refetches the open chat and marks it read. [markRead] false (MC-4, M1) only refetches: the answer to a
     * MESSAGE_READ, which must never post a read mark of its own. Skipped while the app is hidden (M9). A chat the
     * server no longer serves (blocked, unmatched, left) closes and leaves the inbox (M11). Asked while an open, a send
     * or an older-page load is in flight, it runs once that ends (MC-5, M23): the in-flight fetch may predate the delta.
     */
    suspend fun refreshOpenConversation(
        silent: Boolean = true,
        markRead: Boolean = true,
    ) {
        val current = state.value
        if (!current.visible) return
        if (current.isOpening || current.isSending || current.isLoadingOlder) {
            if (current.detail != null || current.isOpening) {
                refreshQueued = true
                // A queued MESSAGE_READ alone never posts a read mark of its own (M1); any other delta does.
                queuedMarkRead = queuedMarkRead || markRead
            }
            return
        }
        val conversationId = current.detail?.conversation?.conversationId ?: return
        if (!appVisible()) {
            refetchSkippedWhileHidden = true
            return
        }
        refetchSkippedWhileHidden = false

        when (val result = repository.getConversationDetail(conversationId)) {
            is AppResult.Success -> {
                // MC-5 (M27): the chat closed or another opened while this fetch ran: never mark the old one read.
                if (stateAccess.current.detail
                        ?.conversation
                        ?.conversationId != conversationId
                ) {
                    return
                }
                val detail =
                    if (markRead) {
                        result.value.withReadConversation(repository, onConversationRead)
                    } else {
                        result.value
                    }
                stateAccess.update { existing ->
                    val existingDetail = existing.detail ?: return@update existing
                    if (existingDetail.conversation.conversationId != conversationId) {
                        existing
                    } else {
                        existing.copy(
                            detail = detail.withMergedMessagesFrom(existingDetail, keepReadMarkExtras = !markRead),
                            titleOverride = detail.conversation.titleFor(existing.viewerUserId),
                            partnerInviteFeedback = if (silent) existing.partnerInviteFeedback else null,
                            errorMessage = null,
                        )
                    }
                }
            }

            is AppResult.Failure -> {
                if (result.error.code == CONVERSATION_NOT_FOUND) {
                    endConversation(conversationId)
                } else if (!silent) {
                    stateAccess.update { existing -> existing.copy(errorMessage = result.error.message) }
                }
            }
        }
    }

    // MC-4 (M9): a refetch was skipped because the app was hidden; [catchUpAfterHidden] owes it on return.
    private var refetchSkippedWhileHidden = false

    // MC-5 (M23): a refetch asked for while the chat was busy (opening, sending, loading older), run once it is not.
    // The read-mark flags OR together, like MessagesStateHolder's queued refresh.
    private var refreshQueued = false
    private var queuedMarkRead = false

    // MC-5 (M23): the chat an open by id is fetching, so a delta for it queues a refetch before its detail is there.
    private var openingConversationId: String? = null

    /** MC-5 (M23): the refetch a busy chat put off, if any. Re-queues itself if the chat is still busy. */
    private suspend fun runQueuedRefresh() {
        if (!refreshQueued) return
        val markRead = queuedMarkRead
        refreshQueued = false
        queuedMarkRead = false
        refreshOpenConversation(markRead = markRead)
    }

    /**
     * MC-4 (M9): the app is visible again. When a refetch was skipped while it was hidden, the open chat refetches and
     * marks read now, whatever the resume throttle decides (a quick web tab switch never gets a resume refresh).
     * True when it caught up, so the caller refreshes the inbox quietly too.
     */
    suspend fun catchUpAfterHidden(): Boolean {
        if (!refetchSkippedWhileHidden || !appVisible()) return false
        refreshOpenConversation()
        return true
    }

    suspend fun refreshOpenConversationIfConversationId(
        conversationId: String,
        markRead: Boolean = true,
    ) {
        if (isOpenConversation(conversationId)) refreshOpenConversation(markRead = markRead)
    }

    /** [conversationId] is the chat on screen, or the one being opened. */
    fun isOpenConversation(conversationId: String): Boolean {
        val current = state.value
        val openId = current.detail?.conversation?.conversationId
        return openId == conversationId || (openId == null && current.isOpening && openingConversationId == conversationId)
    }

    /**
     * MC-4 (M11): a send the server refused. Gone (CONVERSATION_NOT_FOUND) closes the chat. "Not allowed" is also what a
     * block answers, but a first Grid message the recipient no longer accepts says it too, so the chat refetches
     * and closes only if the server no longer serves it.
     */
    private suspend fun onSendRefused(
        conversationId: String,
        error: AppError,
    ) {
        when (error.code) {
            CONVERSATION_NOT_FOUND -> endConversation(conversationId)
            MESSAGING_NOT_ALLOWED -> {
                refreshOpenConversationIfConversationId(conversationId)
                // Still open: the refresh cleared the error, but the refusal is what the person needs to read.
                if (_state.value.detail
                        ?.conversation
                        ?.conversationId == conversationId
                ) {
                    _state.update { it.copy(errorMessage = error.message) }
                }
            }
        }
    }

    /**
     * [endedId] ended for the viewer (MC-4, M11/M20): the inbox always drops its row, and the chat closes only if it is
     * still the open one. Callers read the id before their request, so a late answer never closes a newer chat.
     */
    private fun endConversation(endedId: String) {
        // MC-6: its unsent bubbles end with it, whether or not it is the open chat.
        messageActions.forget(endedId)
        if (_state.value.detail
                ?.conversation
                ?.conversationId == endedId
        ) {
            dismiss()
        }
        onConversationEnded(endedId)
    }

    /**
     * MC-4 (M20): [userId] was blocked from somewhere else (a profile sheet over this chat): a block closes every chat
     * they are in for the viewer, so the open one closes now instead of at the next poll's "gone".
     */
    fun endConversationWith(userId: String) {
        val conversation = _state.value.detail?.conversation ?: return
        if (conversation.participants.any { it.userId == userId }) endConversation(conversation.conversationId)
    }

    suspend fun loadOlderMessages() {
        val current = state.value
        if (current.isLoadingOlder || current.isOpening) return
        val detail = current.detail ?: return
        val cursor = detail.nextCursor ?: return
        val conversationId = detail.conversation.conversationId

        stateAccess.update { it.copy(isLoadingOlder = true, errorMessage = null) }
        when (val result = repository.getConversationDetail(conversationId, before = cursor)) {
            is AppResult.Success -> {
                stateAccess.update { existing ->
                    val existingDetail = existing.detail
                    if (existingDetail?.conversation?.conversationId != conversationId) {
                        existing.copy(isLoadingOlder = false)
                    } else {
                        existing.copy(
                            detail = existingDetail.withPrependedPage(result.value),
                            isLoadingOlder = false,
                            errorMessage = null,
                        )
                    }
                }
            }

            is AppResult.Failure -> {
                stateAccess.update { existing ->
                    existing.copy(
                        isLoadingOlder = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
        runQueuedRefresh()
    }

    fun updateDraft(value: String) = messageActions.updateDraft(value)

    suspend fun sendTypingSignal(
        isTyping: Boolean,
        force: Boolean = false,
    ) = typingCoordinator.sendTypingSignal(isTyping, force)

    suspend fun sendTypingStopped(conversationId: String?) = typingCoordinator.sendTypingStopped(conversationId)

    fun applyTypingStarted(
        conversationId: String,
        actorUserId: String?,
        actorDisplayName: String?,
    ) = typingCoordinator.applyTypingStarted(conversationId, actorUserId, actorDisplayName)

    fun applyTypingStopped(
        conversationId: String,
        actorUserId: String?,
    ) = typingCoordinator.applyTypingStopped(conversationId, actorUserId)

    fun clearExpiredTypingIndicators(nowMillis: Long = currentTimeMillis()) = typingCoordinator.clearExpiredTypingIndicators(nowMillis)

    suspend fun inviteLinkedPartner() = partnerActions.inviteLinkedPartner()

    suspend fun acceptPartnerInvite() = partnerActions.acceptPartnerInvite()

    suspend fun declinePartnerInvite() = partnerActions.declinePartnerInvite()

    suspend fun leaveConversation() = partnerActions.leaveConversation()

    /**
     * Unmatch (S2-1): ends the match with the server-named counterpart ([ConversationDto.matchedUserId]).
     * On success the chat closes (it is gone for both people; the caller refetches the inbox) and
     * true comes back. The other person is not told. A failure stays on the open chat as an error.
     */
    suspend fun unmatch(): Boolean {
        val current = _state.value
        if (current.isUnmatching || current.isOpening) return false
        val conversation = current.detail?.conversation ?: return false
        val targetUserId = conversation.matchedUserId ?: return false
        _state.update { it.copy(isUnmatching = true, errorMessage = null) }
        return finishUnmatch(targetUserId, conversation.conversationId)
    }

    /** The unmatch request itself, with [ConversationUiState.isUnmatching] already set. */
    private suspend fun finishUnmatch(
        targetUserId: String,
        conversationId: String,
    ): Boolean =
        // P-8: the open conversation goes with it, so in a Psync couple group the target ends both matches.
        when (val result = repository.unmatch(targetUserId, conversationId = conversationId)) {
            is AppResult.Success -> {
                endConversation(conversationId)
                true
            }
            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { it.copy(isUnmatching = false, errorMessage = result.error.message) }
                false
            }
        }

    /**
     * "Unmatch and report" (S2-1): files a profile report on the match counterpart with [category], then
     * unmatches. The report goes first, while the chat is still open: if it fails, nothing is ended and
     * the error stays on the chat so the person can try again. True when both went through.
     */
    suspend fun unmatchAndReport(category: String): Boolean {
        val current = _state.value
        if (current.isUnmatching || current.isOpening) return false
        val conversation = current.detail?.conversation ?: return false
        // P-8: an Unmatch that ends both partners' matches names nobody, so there is no one person to report
        // here; reporting one of them goes through the message / profile report paths.
        if (conversation.unmatchEndsPsyncMatch) return false
        val targetUserId = conversation.matchedUserId ?: return false
        _state.update { it.copy(isUnmatching = true, errorMessage = null) }
        when (val report = repository.reportProfile(targetUserId, category)) {
            is AppResult.Success -> Unit
            is AppResult.Failure -> {
                updateIfStillOpen(conversation.conversationId) {
                    it.copy(isUnmatching = false, errorMessage = report.error.message)
                }
                return false
            }
        }
        // Still busy: the dialog shows one continuous request.
        return finishUnmatch(targetUserId, conversation.conversationId)
    }

    /**
     * MC-2 (M7): Block from the 1:1 overflow menu ([ConversationUiState.directCounterpart]). On success the chat
     * closes (a block hides it for both; the caller refetches the inbox) and true comes back. The chat has no
     * profile loaded, so it never offers "Also block {partner}": that stays on the profile, where the server says
     * whether a partner is visible. A failure stays on the chat as an error.
     */
    suspend fun blockParticipant(): Boolean {
        val current = _state.value
        if (current.isBlocking || current.isOpening) return false
        val targetUserId = current.directCounterpart?.userId ?: return false
        val conversationId = current.detail?.conversation?.conversationId ?: return false
        _state.update { it.copy(isBlocking = true, errorMessage = null) }
        return when (val result = repository.blockUser(targetUserId)) {
            is AppResult.Success -> {
                endConversation(conversationId)
                onParticipantBlocked(targetUserId)
                true
            }
            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { it.copy(isBlocking = false, errorMessage = result.error.message) }
                false
            }
        }
    }

    // MC-4: a failure that comes back after the chat closed or another one opened leaves that state alone.
    private fun updateIfStillOpen(
        conversationId: String,
        transform: (ConversationUiState) -> ConversationUiState,
    ) {
        _state.update { existing ->
            if (existing.detail?.conversation?.conversationId != conversationId) existing else transform(existing)
        }
    }

    /** MC-2 (M7): Report from the 1:1 overflow menu: a profile report on the other person; the chat stays open. */
    suspend fun reportParticipant(category: String) {
        val targetUserId = _state.value.directCounterpart?.userId ?: return
        when (val result = repository.reportProfile(targetUserId, category)) {
            is AppResult.Success ->
                _state.update {
                    it.copy(reportFeedback = "Thanks, we'll review this. You can also block them from this menu.", errorMessage = null)
                }
            is AppResult.Failure -> _state.update { it.copy(errorMessage = result.error.message) }
        }
    }

    /**
     * "We've met in person" sheet: open for one person the server offered, tick their partner, act.
     * Called when the overflow menu opens; a failure only leaves the menu empty.
     */
    suspend fun loadMetInPersonOffers() = metInPersonActions.load()

    fun openMetInPerson(subjectUserId: String) = metInPersonActions.open(subjectUserId)

    fun setMetInPersonIncludePartner(include: Boolean) = metInPersonActions.setIncludePartner(include)

    fun dismissMetInPerson() = metInPersonActions.dismiss()

    suspend fun confirmMetInPerson() = metInPersonActions.confirm()

    suspend fun takeBackMetInPerson() = metInPersonActions.takeBack()

    suspend fun sendDraft() {
        messageActions.sendDraft()
        runQueuedRefresh()
    }

    /** MC-6 (M31): sends a "Not sent" bubble again under its own idempotency key. */
    suspend fun retryPendingMessage(idempotencyKey: String) {
        messageActions.retryPendingMessage(idempotencyKey)
        runQueuedRefresh()
    }

    /** MC-6 (M31): drops a "Not sent" bubble. */
    fun discardPendingMessage(idempotencyKey: String) = messageActions.discardPendingMessage(idempotencyKey)

    suspend fun sendPhoto(media: PickedMediaForUpload) = messageActions.sendPhoto(media)

    /** MC-VO: arms (or disarms) "View once" for the next photo picked. */
    fun setPendingPhotoViewOnce(enabled: Boolean) = viewOnceActions.setPendingPhotoViewOnce(enabled)

    /**
     * MC-VO: opens a view-once photo someone sent the viewer, shows it for ten seconds, then closes the viewer and
     * releases the bytes. Suspends for the whole countdown; [closeViewOnce] ends it early.
     */
    suspend fun openViewOnce(messageId: String) = viewOnceActions.open(messageId)

    /** MC-VO: closes the viewer (dismissed, app backgrounded, signed out) and releases the photo's bytes. */
    fun closeViewOnce() = viewOnceActions.close()

    suspend fun revealMedia(messageId: String) = messageActions.revealMedia(messageId)

    suspend fun deleteMessage(messageId: String) = messageActions.deleteMessage(messageId)

    suspend fun reportMessage(
        messageId: String,
        category: String,
    ) = messageActions.reportMessage(messageId, category)

    /** Closes the chat. Its unsent bubbles stay (MC-6): reopening it shows them, and a late "Not sent" lands there. */
    fun dismiss() {
        typingCoordinator.reset()
        startConversation(ConversationUiState())
    }

    /**
     * MC-6: sign-out (or a session that died). The chat closes, and every unsent bubble and queued send of the account
     * is dropped, so the next account on this device never sees that text or sends it as theirs.
     */
    fun clearForSignOut() {
        messageActions.clearAll()
        dismiss()
    }

    // Bumped by every startConversation, so an open's fetch that lands after a newer open (or a dismiss) is dropped.
    private var openGeneration = 0

    /**
     * MC-VO: every fresh conversation state (another chat opened from a push, a match or the inbox; or none) goes
     * through here, so an open view-once viewer is closed and its bytes dropped first; it never carries over.
     */
    private fun startConversation(fresh: ConversationUiState) {
        openGeneration++
        refetchSkippedWhileHidden = false
        refreshQueued = false
        queuedMarkRead = false
        openingConversationId = null
        viewOnceActions.close()
        // MC-6: a chat opened with its id already known shows the sends still pending from an earlier open.
        stateAccess.set(fresh.withPendingSendsOf(fresh.detail?.conversation?.conversationId))
    }

    private fun ConversationUiState.withPendingSendsOf(conversationId: String?): ConversationUiState =
        if (conversationId == null) {
            this
        } else {
            copy(pendingMessages = messageActions.pendingFor(conversationId), isSending = messageActions.isSending(conversationId))
        }

    private suspend fun openConversationDetail(
        conversationId: String,
        viewerUserId: String?,
    ) {
        openingConversationId = conversationId
        openWithResult(
            resultProvider = { repository.getConversationDetail(conversationId) },
            titleForDetail = { detail, _ -> detail.conversation.titleFor(viewerUserId) },
            openedConversationId = conversationId,
        )
    }

    /**
     * [openedConversationId]: the existing chat being opened by id. MC-4 (M20): if the server answers it is gone (a
     * stale inbox row of a chat the other side ended), the chat closes and the row leaves instead of an error.
     */
    private suspend fun openWithResult(
        resultProvider: suspend () -> AppResult<ConversationDetailDto>,
        titleForDetail: (ConversationDetailDto, ConversationUiState) -> String? = { _, current -> current.titleOverride },
        openedConversationId: String? = null,
    ) {
        // Every caller has just called startConversation: this fetch belongs to that open and no later one.
        val generation = openGeneration
        when (val result = resultProvider()) {
            is AppResult.Success -> {
                // A superseded open neither marks its never-shown thread read nor writes it.
                if (generation != openGeneration) return
                val detail = result.value.withReadConversation(repository, onConversationRead)
                // MC-VO review: a slow fetch from a superseded open never overwrites the newer conversation.
                if (generation != openGeneration) return
                stateAccess.update { current ->
                    current
                        .copy(
                            detail = detail,
                            titleOverride = titleForDetail(detail, current),
                            isOpening = false,
                            partnerInviteFeedback = null,
                            errorMessage = null,
                        ).withPendingSendsOf(detail.conversation.conversationId)
                }
                runQueuedRefresh()
            }

            is AppResult.Failure -> {
                if (openedConversationId != null && result.error.code == CONVERSATION_NOT_FOUND) {
                    // Its row leaves even when a newer open superseded this one; only a current open closes.
                    messageActions.forget(openedConversationId)
                    if (generation == openGeneration) dismiss()
                    onConversationEnded(openedConversationId)
                    return
                }
                if (generation != openGeneration) return
                stateAccess.update { current ->
                    current.copy(
                        isOpening = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }
}

private const val CONVERSATION_NOT_FOUND = "CONVERSATION_NOT_FOUND"
private const val MESSAGING_NOT_ALLOWED = "MESSAGING_NOT_ALLOWED"
