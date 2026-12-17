package com.pynapli.app.conversation

import androidx.compose.runtime.Immutable
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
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

/**
 * MC-6 (M31): a text message on its way, drawn as the viewer's own bubble at the end of the thread before the server
 * answers. Keyed by its idempotency key, which a retry reuses, so a send whose answer was lost never posts twice.
 * [failed]: the server refused it or never answered; the bubble offers Retry and Delete.
 */
@Immutable
data class PendingMessageUi(
    val idempotencyKey: String,
    val body: String,
    val failed: Boolean = false,
)

@Immutable
data class ConversationUiState(
    val selectedCard: GridProfileCardUi? = null,
    val titleOverride: String? = null,
    val viewerUserId: String? = null,
    val detail: ConversationDetailDto? = null,
    val draft: String = "",
    val isOpening: Boolean = false,
    // A text send is in flight (MC-6: it no longer blocks the composer; a refetch waits for it, M23).
    val isSending: Boolean = false,
    // MC-6 (M31): text messages sent from this chat that the server hasn't confirmed yet, oldest first.
    val pendingMessages: List<PendingMessageUi> = emptyList(),
    val isInvitingPartner: Boolean = false,
    val isRespondingToInvite: Boolean = false,
    val isLeaving: Boolean = false,
    // Unmatch in flight (S2-1).
    val isUnmatching: Boolean = false,
    // MC-2 (M7): Block from the 1:1 overflow menu in flight.
    val isBlocking: Boolean = false,
    val isSendingPhoto: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val isDeletingMessageIds: Set<String> = emptySet(),
    // MC-VO: the composer's "View once" chip, armed for the next photo picked (off by default, per photo).
    val pendingPhotoViewOnce: Boolean = false,
    // MC-VO: the open view-once viewer (null when closed, which releases the photo's bytes).
    val viewOnceViewer: ViewOnceViewerState? = null,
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
                !isRespondingToInvite &&
                !isLeaving &&
                isDeletingMessageIds.isEmpty()

    /**
     * MC-2 (M7): the other person in a 1:1 chat, whom the overflow menu offers to block or report. Null for a group
     * (its members are reached from their profiles), for an invited viewer, while nothing is loaded, without a known
     * viewer, and unless exactly one other seat is in the chat at all (an invited partner never makes it ambiguous,
     * so Block can't land on the viewer's own partner).
     */
    val directCounterpart: ConversationParticipantDto?
        get() {
            val conversation = detail?.conversation ?: return null
            val viewer = viewerUserId ?: return null
            if (conversation.kind == "group" || isViewerInvited) return null
            val others = conversation.participants.filter { it.userId != viewer && it.status in visibleConversationParticipantStatuses }
            return others.singleOrNull()?.takeIf { it.status == ConversationParticipantStatus.ACTIVE }
        }

    /** MC-3 (M7): a group's active members other than the viewer, listed by the header's member sheet; empty otherwise. */
    val groupMembers: List<ConversationParticipantDto>
        get() {
            val conversation = detail?.conversation ?: return emptyList()
            val viewer = viewerUserId ?: return emptyList()
            if (conversation.kind != "group") return emptyList()
            return conversation.participants.filter { it.userId != viewer && it.status == ConversationParticipantStatus.ACTIVE }
        }

    /** MC-3 (M4): Leave is offered for a group the viewer is an active member of (never to an invited viewer). */
    val canLeaveGroup: Boolean
        get() = detail?.conversation?.kind == "group" && viewerParticipantStatus == ConversationParticipantStatus.ACTIVE
}
