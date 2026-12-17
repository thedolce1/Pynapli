package com.pynapli.app.messages

import androidx.compose.runtime.Immutable
import com.pynapli.app.conversation.actionablePartnerInvite
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Immutable
data class MessagesUiState(
    val conversations: List<ConversationDto> = emptyList(),
    val mutatingPartnerInviteConversationIds: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    // Paging: the server returns the inbox newest-first in pages; null when everything is loaded.
    val nextCursor: String? = null,
    val isLoadingMore: Boolean = false,
    val pagesLoaded: Int = 0,
    val errorMessage: String? = null,
    // MC-4 (M10): false when the newest page came from a quiet refresh (app resume, socket reconnect), whose unread
    // rises were already told by a push: the in-app message banner re-baselines on it instead of announcing.
    val announceUnread: Boolean = true,
    // MC-6: a pull to refresh is running (its own flag, so entering the tab never spins the pull indicator).
    val isPullRefreshing: Boolean = false,
) {
    val unreadCount: Int
        get() = conversations.sumOf { conversation -> conversation.unreadCount }

    fun partnerChatInvites(viewerUserId: String?): List<ConversationDto> =
        conversations.filter { conversation ->
            conversation.viewerParticipantStatus(viewerUserId) == ConversationParticipantStatus.INVITED
        }
}

class MessagesStateHolder(
    private val repository: MessagesRepository,
) {
    private val _state = MutableStateFlow(MessagesUiState())
    val state: StateFlow<MessagesUiState> = _state.asStateFlow()

    // MC-5 (P6): true while the message socket is open. The inbox and open-chat polls slow to a safety net while it is up.
    private val _realtimeConnected = MutableStateFlow(false)
    val realtimeConnected: StateFlow<Boolean> = _realtimeConnected.asStateFlow()

    fun setRealtimeConnected(connected: Boolean) {
        _realtimeConnected.value = connected
    }

    private var refreshInFlight = false

    // A refresh asked for while one is in flight runs once more after it (requests coalesce into
    // that one trailing run): the in-flight fetch may have been served before the message that
    // triggered the new request landed. The flags OR together, so a loud load() queued behind a
    // silent refresh still shows loading and surfaces its error.
    private var refreshQueued = false
    private var queuedShowLoading = false
    private var queuedSurfaceErrors = false

    // MC-4 (M10): a quiet request makes the run it joins quiet too (the banner never announces across a resume).
    private var queuedQuiet = false

    // MC-6: bumped by [clearForSignOut], so an answer fetched for the account that left never lands in the next one's.
    private var accountGeneration = 0

    /**
     * MC-6: sign-out (or a session that died) empties the inbox, so the unread count behind the web tab title, the
     * installed app's badge and the nav badge drops to nothing at once, and the next account never starts from the
     * last one's rows. A fetch still on the wire for the old account is dropped when it lands.
     */
    fun clearForSignOut() {
        accountGeneration++
        refreshQueued = false
        queuedShowLoading = false
        queuedSurfaceErrors = false
        queuedQuiet = false
        _state.value = MessagesUiState()
    }

    suspend fun load() = refresh(showLoading = true, surfaceErrors = true, announce = true)

    /**
     * MC-6: pull to refresh (phones; the header button on tablets and computers). The list stays in place under the
     * pull indicator, and a failure shows in the inbox banner (M16).
     */
    suspend fun pullToRefresh() {
        if (_state.value.isPullRefreshing) return
        _state.update { it.copy(isPullRefreshing = true) }
        try {
            refresh(showLoading = false, surfaceErrors = true, announce = true)
        } finally {
            _state.update { it.copy(isPullRefreshing = false) }
        }
    }

    /**
     * [announce] false is the quiet refresh of an app resume or a socket reconnect: what came in meanwhile was told
     * by a push, so the message banner takes this page as its new baseline (MC-4, M10; Activity's A6 rule).
     */
    suspend fun refreshSilently(announce: Boolean = true) = refresh(showLoading = false, surfaceErrors = false, announce = announce)

    private suspend fun refresh(
        showLoading: Boolean,
        surfaceErrors: Boolean,
        announce: Boolean,
    ) {
        if (refreshInFlight) {
            refreshQueued = true
            queuedShowLoading = queuedShowLoading || showLoading
            queuedSurfaceErrors = queuedSurfaceErrors || surfaceErrors
            queuedQuiet = queuedQuiet || !announce
            return
        }
        refreshInFlight = true
        var runShowLoading = showLoading
        var runSurfaceErrors = surfaceErrors
        var runAnnounce = announce
        try {
            do {
                fetchFirstPage(showLoading = runShowLoading, surfaceErrors = runSurfaceErrors, announce = runAnnounce)
                val again = refreshQueued
                runShowLoading = queuedShowLoading
                runSurfaceErrors = queuedSurfaceErrors
                runAnnounce = !queuedQuiet
                refreshQueued = false
                queuedShowLoading = false
                queuedSurfaceErrors = false
                queuedQuiet = false
            } while (again)
        } finally {
            refreshInFlight = false
            refreshQueued = false
            queuedShowLoading = false
            queuedSurfaceErrors = false
            queuedQuiet = false
        }
    }

    private suspend fun fetchFirstPage(
        showLoading: Boolean,
        surfaceErrors: Boolean,
        announce: Boolean,
    ) {
        val generation = accountGeneration
        if (showLoading) {
            _state.update { it.copy(isLoading = true, errorMessage = null) }
        }
        val result = repository.listConversations()
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success -> {
                _state.update { current -> current.withFirstPage(result.value).copy(announceUnread = announce) }
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isLoading = false,
                        errorMessage =
                            if (surfaceErrors || current.conversations.isEmpty()) {
                                result.error.message
                            } else {
                                current.errorMessage
                            },
                    )
                }
            }
        }
    }

    /** Loads the next inbox page (the list's footer calls this when it scrolls into view). */
    suspend fun loadMore() {
        val cursor = _state.value.nextCursor ?: return
        if (_state.value.isLoadingMore) return
        val generation = accountGeneration
        _state.update { it.copy(isLoadingMore = true) }
        val result = repository.listConversationsAfter(cursor)
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success ->
                _state.update { current ->
                    val known = current.conversations.mapTo(mutableSetOf()) { it.conversationId }
                    current.copy(
                        conversations = current.conversations + result.value.items.filter { it.conversationId !in known },
                        nextCursor = result.value.nextCursor,
                        isLoadingMore = false,
                        pagesLoaded = current.pagesLoaded + 1,
                    )
                }
            // Keep the cursor: scrolling back to the footer tries again.
            is AppResult.Failure -> _state.update { it.copy(isLoadingMore = false) }
        }
    }

    fun markConversationReadLocal(conversationId: String) {
        _state.update { current ->
            current.copy(
                conversations =
                    current.conversations.map { conversation ->
                        if (conversation.conversationId == conversationId) {
                            conversation.copy(unreadCount = 0)
                        } else {
                            conversation
                        }
                    },
            )
        }
    }

    /**
     * MC-4 (M20): the chat ended for the viewer (unmatch, leave, block, or the server no longer serving it). A row from
     * an older page would otherwise stay: a refresh only replaces the first page and keeps the rest.
     */
    fun removeConversationLocal(conversationId: String) {
        _state.update { current ->
            current.copy(conversations = current.conversations.filterNot { it.conversationId == conversationId })
        }
    }

    /**
     * MC-4 (M20): [userId] was blocked (from a profile sheet, or with "Also block" as the partner). A block closes every
     * conversation they are in for the viewer, a group included, so each of those rows leaves, older pages too.
     */
    fun removeConversationsWith(userId: String) {
        _state.update { current ->
            current.copy(
                conversations =
                    current.conversations.filterNot { conversation ->
                        conversation.participants.any { participant -> participant.userId == userId }
                    },
            )
        }
    }

    suspend fun acceptPartnerInvite(
        conversationId: String,
        viewerUserId: String? = null,
    ) {
        val inviteId = actionableInviteId(conversationId, viewerUserId)
        mutatePartnerInvite(conversationId) {
            when (val result = repository.acceptPartnerInvite(conversationId, inviteId)) {
                is AppResult.Success -> {
                    _state.update { current ->
                        current.copy(
                            conversations = current.conversations.upsert(result.value.conversation),
                            mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds - conversationId,
                            errorMessage = null,
                        )
                    }
                }

                is AppResult.Failure -> {
                    _state.update { current ->
                        current.copy(
                            mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds - conversationId,
                            errorMessage = result.error.message,
                        )
                    }
                }
            }
        }
    }

    suspend fun declinePartnerInvite(
        conversationId: String,
        viewerUserId: String? = null,
    ) {
        val removeConversation =
            state.value.conversations
                .firstOrNull {
                    it.conversationId == conversationId
                }?.viewerParticipantStatus(viewerUserId) == ConversationParticipantStatus.INVITED
        val inviteId = actionableInviteId(conversationId, viewerUserId)
        mutatePartnerInvite(conversationId) {
            when (val result = repository.declinePartnerInvite(conversationId, inviteId)) {
                is AppResult.Success -> {
                    if (removeConversation) {
                        _state.update { current ->
                            current.copy(
                                conversations = current.conversations.filterNot { it.conversationId == conversationId },
                                mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds - conversationId,
                                errorMessage = null,
                            )
                        }
                    } else {
                        _state.update { current ->
                            current.copy(
                                mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds - conversationId,
                                errorMessage = null,
                            )
                        }
                        refreshSilently()
                    }
                }

                is AppResult.Failure -> {
                    _state.update { current ->
                        current.copy(
                            mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds - conversationId,
                            errorMessage = result.error.message,
                        )
                    }
                }
            }
        }
    }

    // The invite the row's Accept/Decline answers (several can be open); null lets the server resolve it.
    private fun actionableInviteId(
        conversationId: String,
        viewerUserId: String?,
    ): String? =
        state.value.conversations
            .firstOrNull { it.conversationId == conversationId }
            ?.actionablePartnerInvite(viewerUserId)
            ?.inviteId

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private suspend fun mutatePartnerInvite(
        conversationId: String,
        call: suspend () -> Unit,
    ) {
        if (conversationId in state.value.mutatingPartnerInviteConversationIds) return
        _state.update { current ->
            current.copy(
                mutatingPartnerInviteConversationIds = current.mutatingPartnerInviteConversationIds + conversationId,
                errorMessage = null,
            )
        }
        call()
    }
}

interface MessagesRepository {
    suspend fun listConversations(): AppResult<ConversationListResponseDto>

    suspend fun listConversationsAfter(cursor: String): AppResult<ConversationListResponseDto> = AppResult.Success(ConversationListResponseDto(items = emptyList()))

    suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationDetailDto>

    suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationPartnerInviteResponseDto>
}

class ApiMessagesRepository(
    private val apiClient: PynapliApiClient,
) : MessagesRepository {
    override suspend fun listConversations(): AppResult<ConversationListResponseDto> = apiClient.listConversations()

    override suspend fun listConversationsAfter(cursor: String): AppResult<ConversationListResponseDto> = apiClient.listConversationsAfter(cursor)

    override suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> = apiClient.acceptConversationPartnerInvite(conversationId, inviteId)

    override suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> = apiClient.declineConversationPartnerInvite(conversationId, inviteId)
}

/**
 * MC-4 (M10): the conversation whose unread count rose since [previousUnread], for the in-app message banner. Never
 * the chat open on screen ([openConversationId]): the person is reading it, and its read mark lands just after.
 */
internal fun MessagesUiState.bannerConversation(
    previousUnread: Map<String, Int>,
    openConversationId: String?,
): ConversationDto? =
    conversations.firstOrNull { conversation ->
        conversation.conversationId != openConversationId &&
            conversation.unreadCount > (previousUnread[conversation.conversationId] ?: 0)
    }

private fun ConversationDto.viewerParticipantStatus(viewerUserId: String?): String? =
    viewerUserId?.let { userId ->
        participants.firstOrNull { participant -> participant.userId == userId }?.status
    }

private fun List<ConversationDto>.upsert(conversation: ConversationDto): List<ConversationDto> =
    if (any { it.conversationId == conversation.conversationId }) {
        map { existing ->
            if (existing.conversationId == conversation.conversationId) conversation else existing
        }
    } else {
        listOf(conversation) + this
    }

/**
 * A refresh brings back the first page. Pages the user already scrolled to stay (otherwise every
 * refresh would snap a long inbox back to its top 50): older threads not in the new first page are
 * kept after it, and the cursor continues from where they end.
 */
private fun MessagesUiState.withFirstPage(page: ConversationListResponseDto): MessagesUiState {
    val keepOlderPages = pagesLoaded > 1 && page.nextCursor != null
    val firstIds = page.items.mapTo(mutableSetOf()) { it.conversationId }
    val oldest = page.items.lastOrNull()?.updatedAt
    val older =
        if (keepOlderPages && oldest != null) {
            conversations.filter { it.conversationId !in firstIds && it.updatedAt <= oldest }
        } else {
            emptyList()
        }
    return copy(
        conversations = page.items + older,
        nextCursor = if (older.isNotEmpty()) nextCursor else page.nextCursor,
        pagesLoaded = if (older.isNotEmpty()) pagesLoaded else 1,
        isLoading = false,
        errorMessage = null,
    )
}
