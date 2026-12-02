package com.pynapli.app.conversation

import androidx.compose.runtime.Immutable
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MESSAGE_BODY_MAX_LENGTH
import com.pynapli.shared.network.dto.MetInPersonOfferDto
import com.pynapli.shared.network.dto.PartnerChatInviteDto

@Immutable
data class TypingParticipantUi(
    val userId: String,
    val displayName: String,
    val expiresAtMillis: Long,
)

@Immutable
data class ConversationUiState(
    val selectedCard: GridProfileCardUi? = null,
    val titleOverride: String? = null,
    val viewerUserId: String? = null,
    val detail: ConversationDetailDto? = null,
    val draft: String = "",
    val isOpening: Boolean = false,
    val isSending: Boolean = false,
    val isInvitingPartner: Boolean = false,
    val isRespondingToInvite: Boolean = false,
    val isLeaving: Boolean = false,
    // Unmatch in flight (S2-1).
    val isUnmatching: Boolean = false,
    val isSettingExpiry: Boolean = false,
    val isSendingPhoto: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val isDeletingMessageIds: Set<String> = emptySet(),
    // Turning on disappearing messages needs Social or Select; the chat shows a way to the plans.
    val expiryNeedsUpgrade: Boolean = false,
    // Messages reported from this device; their flag button is replaced by "Reported".
    val reportedMessageIds: Set<String> = emptySet(),
    val reportFeedback: String? = null,
    val revealingMessageIds: Set<String> = emptySet(),
    val typingParticipants: List<TypingParticipantUi> = emptyList(),
    val partnerInviteFeedback: String? = null,
    // The open "We've met in person" sheet, if any (server-decided offers; see ConversationMetInPerson).
    val metInPersonSheet: MetInPersonSheetState? = null,
    // The viewer's "Met in person" actions, fetched when the overflow menu opens (null: not fetched).
    val metInPersonOffers: List<MetInPersonOfferDto>? = null,
    val isLoadingMetInPersonOffers: Boolean = false,
    val errorMessage: String? = null,
) {
    val visible: Boolean
        get() = selectedCard != null || titleOverride != null || detail != null || isOpening

    val draftLength: Int
        get() = draft.length

    val draftRemaining: Int
        get() = MESSAGE_BODY_MAX_LENGTH - draftLength

    val draftOverLimit: Boolean
        get() = draftLength > MESSAGE_BODY_MAX_LENGTH

    /** The conversation's effective disappearing-messages timer in seconds, or null when off. */
    val effectiveExpirySeconds: Int?
        get() = detail?.conversation?.effectiveMessageExpirySeconds

    /** The viewer's own disappearing-messages timer in seconds, or null when off. */
    val viewerExpirySeconds: Int?
        get() = detail?.conversation?.messageExpirySeconds

    val viewerParticipantStatus: String?
        get() =
            viewerUserId?.let { userId ->
                detail
                    ?.conversation
                    ?.participants
                    ?.firstOrNull { participant -> participant.userId == userId }
                    ?.status
            }

    val isViewerInvited: Boolean
        get() = viewerParticipantStatus == ConversationParticipantStatus.INVITED

    /** The open partner invite the viewer answers next (several can be open; see actionablePartnerInvite). */
    val actionablePartnerInvite: PartnerChatInviteDto?
        get() = detail?.conversation?.actionablePartnerInvite(viewerUserId)

    val canRespondToPartnerInvite: Boolean
        get() = actionablePartnerInvite != null

    val canSend: Boolean
        get() =
            detail != null &&
                !isViewerInvited &&
                draft.trim().isNotEmpty() &&
                !draftOverLimit &&
                !isOpening &&
                !isSending &&
                !isRespondingToInvite &&
                !isLeaving &&
                isDeletingMessageIds.isEmpty()
}
