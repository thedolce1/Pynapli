package com.pynapli.app.messages

import com.pynapli.app.conversation.actionablePartnerInvite
import com.pynapli.app.conversation.openPartnerInvites
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.PartnerChatInviteStatus

internal data class PartnerInviteUiState(
    val label: String,
    val preview: String,
    val showActions: Boolean,
)

internal fun ConversationDto.partnerInviteUiState(viewerUserId: String?): PartnerInviteUiState? {
    if (viewerUserId == null) return null
    // With several open invites the row speaks for the one the viewer answers first (their own, else
    // one awaiting their approval), then any other they are party to.
    val invite = actionablePartnerInvite(viewerUserId) ?: openPartnerInvites().firstOrNull() ?: return null
    val viewerParticipant = participants.firstOrNull { participant -> participant.userId == viewerUserId }
    val viewerIsInvitedPartner = viewerUserId == invite.invitedPartnerUserId
    val viewerCanApproveAsThirdParty =
        viewerParticipant?.status == ConversationParticipantStatus.ACTIVE &&
            viewerUserId != invite.inviterUserId &&
            viewerUserId != invite.invitedPartnerUserId

    return when {
        viewerIsInvitedPartner && invite.partnerStatus == PartnerChatInviteStatus.PENDING ->
            PartnerInviteUiState(
                label = "Invite",
                preview = "You were invited to join this chat",
                showActions = true,
            )

        viewerIsInvitedPartner && invite.partnerStatus == PartnerChatInviteStatus.ACCEPTED ->
            PartnerInviteUiState(
                label = "Waiting",
                preview = "Waiting for chat approval",
                showActions = false,
            )

        viewerCanApproveAsThirdParty && invite.thirdPartyStatus == PartnerChatInviteStatus.PENDING ->
            PartnerInviteUiState(
                label = "Approval",
                preview = "Partner invite needs your approval",
                showActions = true,
            )

        viewerCanApproveAsThirdParty && invite.thirdPartyStatus == PartnerChatInviteStatus.ACCEPTED ->
            PartnerInviteUiState(
                label = "Waiting",
                preview = "Waiting for partner response",
                showActions = false,
            )

        viewerUserId == invite.inviterUserId ->
            PartnerInviteUiState(
                label = "Pending",
                preview = "Partner invite pending",
                showActions = false,
            )

        else ->
            PartnerInviteUiState(
                label = "Invite",
                preview = "Partner invite pending",
                showActions = false,
            )
    }
}

// Only origins worth calling out get a chip; a plain Grid chat (most of the inbox) gets none. Any other value
// (the retired `intro_note`, or an origin a newer server adds) gets no chip rather than failing the row.
internal fun String.originLabel(): String? =
    when (this) {
        "swipe" -> "Match"
        "psync" -> "Psync match"
        else -> null
    }

/**
 * MC-VO: the text a message previews as (inbox row, in-app notification). A photo sent without a caption reads
 * "Photo" ("View-once photo" for a view-once one) instead of an empty line. A view-once photo never carries a
 * caption, so nothing of it shows outside the viewer.
 */
internal fun MessageDto.previewBody(): String =
    when {
        viewOnce -> "View-once photo"
        body.isNotBlank() -> body
        mediaAssetId != null -> "Photo"
        else -> body
    }

internal fun MessageDto.previewText(
    conversation: ConversationDto,
    viewerUserId: String?,
): String =
    if (deletedAt == null) {
        previewBody()
    } else {
        val senderName =
            conversation.participants
                .firstOrNull { participant ->
                    participant.userId == senderUserId
                }?.displayName
        "${if (senderUserId == viewerUserId) "You" else senderName ?: "Someone"} deleted a message"
    }
