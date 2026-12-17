package com.pynapli.app.conversation

import com.pynapli.shared.core.result.AppResult

internal class ConversationPartnerActionCoordinator(
    private val repository: ConversationRepository,
    private val state: ConversationStateAccess,
    // MC-4: the conversation that ended, read before the request (it may no longer be the open one when it returns).
    private val dismissConversation: (conversationId: String) -> Unit,
) {
    suspend fun inviteLinkedPartner() {
        val current = state.current
        if (current.isInvitingPartner || current.isOpening || current.isViewerInvited) return
        val conversationId = current.detail?.conversation?.conversationId ?: return

        state.update {
            it.copy(
                isInvitingPartner = true,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.inviteLinkedPartner(conversationId)) {
            is AppResult.Success -> {
                updateIfStillOpen(conversationId) { existing ->
                    val existingDetail = existing.detail
                    existing.copy(
                        detail = existingDetail?.copy(conversation = result.value),
                        titleOverride = result.value.titleFor(existing.viewerUserId),
                        isInvitingPartner = false,
                        partnerInviteFeedback = "Partner invited",
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        isInvitingPartner = false,
                        partnerInviteFeedback = null,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun acceptPartnerInvite() {
        val current = state.current
        if (current.isRespondingToInvite || !current.canRespondToPartnerInvite) return
        val conversationId = current.detail?.conversation?.conversationId ?: return

        state.update {
            it.copy(
                isRespondingToInvite = true,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }

        val inviteId = current.actionablePartnerInvite?.inviteId
        when (val result = repository.acceptPartnerInvite(conversationId, inviteId)) {
            is AppResult.Success -> {
                val detail = result.value.withReadConversation(repository)
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        detail = detail,
                        titleOverride = detail.conversation.titleFor(existing.viewerUserId),
                        isRespondingToInvite = false,
                        partnerInviteFeedback = current.partnerInviteAcceptedFeedback(detail),
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        isRespondingToInvite = false,
                        partnerInviteFeedback = null,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun declinePartnerInvite() {
        val current = state.current
        if (current.isRespondingToInvite || !current.canRespondToPartnerInvite) return
        val conversationId = current.detail?.conversation?.conversationId ?: return

        state.update {
            it.copy(
                isRespondingToInvite = true,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }

        val inviteId = current.actionablePartnerInvite?.inviteId
        when (val result = repository.declinePartnerInvite(conversationId, inviteId)) {
            is AppResult.Success -> {
                if (current.isViewerInvited) {
                    dismissConversation(conversationId)
                } else {
                    refreshOpenConversationAfterInviteDecline(conversationId)
                }
            }
            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        isRespondingToInvite = false,
                        partnerInviteFeedback = null,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun leaveConversation() {
        val current = state.current
        if (current.isLeaving || current.isOpening) return
        val conversationId = current.detail?.conversation?.conversationId ?: return

        state.update {
            it.copy(
                isLeaving = true,
                partnerInviteFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.leaveConversation(conversationId)) {
            is AppResult.Success -> dismissConversation(conversationId)
            is AppResult.Failure -> {
                state.update { existing ->
                    // The leave never blocks navigation: its error never lands on a chat opened since.
                    if (existing.detail?.conversation?.conversationId != conversationId) {
                        existing
                    } else {
                        existing.copy(
                            isLeaving = false,
                            partnerInviteFeedback = null,
                            errorMessage = result.error.message,
                        )
                    }
                }
            }
        }
    }

    // MC-4: a late answer lands only on the chat it was asked for: never on another chat opened since, and it never
    // reopens one that was dismissed (an empty state has no conversation id).
    private fun updateIfStillOpen(
        conversationId: String,
        transform: (ConversationUiState) -> ConversationUiState,
    ) {
        state.update { existing ->
            if (existing.detail?.conversation?.conversationId != conversationId) existing else transform(existing)
        }
    }

    private suspend fun refreshOpenConversationAfterInviteDecline(conversationId: String) {
        when (val detailResult = repository.getConversationDetail(conversationId)) {
            is AppResult.Success -> {
                val detail = detailResult.value.withReadConversation(repository)
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        detail = detail,
                        titleOverride = detail.conversation.titleFor(existing.viewerUserId),
                        isRespondingToInvite = false,
                        partnerInviteFeedback = "Invite declined",
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                updateIfStillOpen(conversationId) { existing ->
                    existing.copy(
                        isRespondingToInvite = false,
                        partnerInviteFeedback = null,
                        errorMessage = detailResult.error.message,
                    )
                }
            }
        }
    }
}
