package com.pynapli.server.messaging

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.MessageDeltaType
import java.util.UUID

internal class MessagingPartnerConversationActions(
    private val repository: MessagingRepository,
    private val dtoMapper: MessagingDtoMapper,
    private val conversationGuard: MessagingConversationGuard,
    private val realtimePublisher: MessagingRealtimePublisher,
    private val notificationDispatcher: MessagingNotificationDispatcher,
    private val activityService: ActivityService?,
    private val riskPolicyService: RiskPolicyService?,
) {
    suspend fun inviteLinkedPartnerToConversation(
        userId: UUID,
        conversationId: UUID,
    ): ConversationDto {
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) {
            throw MessagingException("RISK_RESTRICTED")
        }
        val partnerUserId =
            repository.getActiveLinkedPartnerUserId(userId)
                ?: throw MessagingException("LINKED_PARTNER_NOT_FOUND")

        val detail =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireVisibleToViewer(detail.conversation, userId)
        conversationGuard.requireMessagingAllowed(detail.conversation, partnerUserId)
        // Unmatch (S2-1): never bring a partner into a conversation with someone they unmatched.
        conversationGuard.requireNoUnmatchedParticipant(detail.conversation, partnerUserId)

        return when (
            val result =
                repository.inviteLinkedPartner(
                    inviterUserId = userId,
                    conversationId = conversationId,
                    partnerUserId = partnerUserId,
                )
        ) {
            is PartnerInviteResult.Invited -> {
                realtimePublisher.publishDelta(
                    type = MessageDeltaType.CONVERSATION_UPDATED,
                    conversation = result.conversation,
                    statuses = MessagingParticipantStatuses.visible,
                    // The change is about the invited partner: no hint to anyone that partner hides from.
                    actorUserId = partnerUserId,
                )
                activityService?.recordPartnerChatInvite(
                    inviterUserId = userId,
                    inviteeUserId = partnerUserId,
                    conversationId = conversationId,
                )
                notificationDispatcher.enqueuePartnerChatInvite(
                    inviterUserId = userId,
                    inviteeUserId = partnerUserId,
                    conversationId = conversationId,
                )
                dtoMapper.toDto(result.conversation, userId)
            }
            PartnerInviteResult.ConversationNotFound -> throw MessagingException("CONVERSATION_NOT_FOUND")
            PartnerInviteResult.AlreadyInConversation -> throw MessagingException("PARTNER_ALREADY_IN_CONVERSATION")
            PartnerInviteResult.AlreadyInvited -> throw MessagingException("PARTNER_INVITE_ALREADY_SENT")
            PartnerInviteResult.CooldownActive -> throw MessagingException("PARTNER_INVITE_COOLDOWN")
            PartnerInviteResult.NoLinkedPartner -> throw MessagingException("LINKED_PARTNER_NOT_FOUND")
        }
    }

    suspend fun acceptPartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID? = null,
    ): ConversationDetailDto {
        val detail =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("PARTNER_INVITE_NOT_FOUND")
        // Several invites can be open; the repository decides which one this person acts on.
        val invites = detail.conversation.partnerInvites.ifEmpty { listOfNotNull(detail.conversation.partnerInvite) }
        val viewerParticipant = detail.conversation.participants.firstOrNull { it.userId == userId }
        val viewerIsInvitedPartner = invites.any { it.invitedPartnerUserId == userId }
        val viewerCanApproveAsThirdParty =
            !viewerIsInvitedPartner &&
                viewerParticipant?.status == ConversationParticipantStatus.ACTIVE &&
                invites.any { invite -> userId != invite.inviterUserId && (inviteId == null || invite.inviteId == inviteId) }
        if (!viewerIsInvitedPartner && !viewerCanApproveAsThirdParty) {
            throw MessagingException("PARTNER_INVITE_NOT_FOUND")
        }
        conversationGuard.requireMessagingAllowed(detail.conversation, userId)
        // Unmatch (S2-1): nobody joins a conversation holding someone they unmatched (or were unmatched
        // by), whether they accept for themselves or approve someone else's joining.
        invites
            .filter { invite -> inviteId == null || invite.inviteId == inviteId }
            .forEach { invite -> conversationGuard.requireNoUnmatchedParticipant(detail.conversation, invite.invitedPartnerUserId) }

        val accepted =
            repository.acceptPartnerInvite(userId, conversationId, inviteId)
                ?: throw MessagingException("PARTNER_INVITE_NOT_FOUND")
        realtimePublisher.publishDelta(
            type = MessageDeltaType.CONVERSATION_UPDATED,
            conversation = accepted.conversation,
            statuses = MessagingParticipantStatuses.visible,
            actorUserId = userId,
        )
        return dtoMapper.toDto(accepted, userId)
    }

    suspend fun declinePartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID? = null,
    ): ConversationPartnerInviteResponseDto {
        val detailBeforeDecline =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("PARTNER_INVITE_NOT_FOUND")
        // A thread hidden from this person by a block is not theirs to act on (as for accept and detail).
        conversationGuard.requireVisibleToViewer(detailBeforeDecline.conversation, userId, "PARTNER_INVITE_NOT_FOUND")
        if (!repository.declinePartnerInvite(userId, conversationId, inviteId)) {
            throw MessagingException("PARTNER_INVITE_NOT_FOUND")
        }
        // The membership before the decline: a recipient the inbox rule closed it for still hears nothing.
        realtimePublisher.publishDelta(
            type = MessageDeltaType.CONVERSATION_UPDATED,
            conversation = detailBeforeDecline.conversation,
            statuses = MessagingParticipantStatuses.visible,
            actorUserId = userId,
        )
        return ConversationPartnerInviteResponseDto(status = ConversationParticipantStatus.DECLINED)
    }

    suspend fun leaveConversation(
        userId: UUID,
        conversationId: UUID,
    ): ConversationPartnerInviteResponseDto {
        val detailBeforeLeave =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        // Not a conversation of theirs if everyone else in it hides from them.
        if (detailBeforeLeave.conversation.isHiddenConversationFor(userId, conversationGuard.hiddenFrom(userId))) {
            throw MessagingException("CONVERSATION_NOT_FOUND")
        }
        if (!repository.leaveConversation(userId, conversationId)) {
            throw MessagingException("CONVERSATION_NOT_FOUND")
        }
        // Everyone who was in it may hear of the leave, but the inbox rule (MC-1, M6) is judged on who is left.
        val before = detailBeforeLeave.conversation
        realtimePublisher.publishDelta(
            type = MessageDeltaType.CONVERSATION_UPDATED,
            conversation = before,
            statuses = MessagingParticipantStatuses.visible,
            actorUserId = userId,
            closureConversation = before.copy(participants = before.participants.filterNot { it.userId == userId }),
        )
        return ConversationPartnerInviteResponseDto(status = ConversationParticipantStatus.LEFT)
    }
}
