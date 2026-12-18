package com.pynapli.server.messaging

import com.pynapli.server.location.DestinationReachDecision
import com.pynapli.server.location.DestinationReachPolicy
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.SendTypingIndicatorRequestDto
import java.util.UUID

internal class MessagingConversationActions(
    private val repository: MessagingRepository,
    private val dtoMapper: MessagingDtoMapper,
    private val conversationGuard: MessagingConversationGuard,
    private val realtimePublisher: MessagingRealtimePublisher,
    private val featureAccess: MessagingFeatureAccess,
    private val riskPolicyService: RiskPolicyService?,
    // G3-C: starting a chat with someone in another city needs Select (DestinationReachPolicy).
    private val destinationReachPolicy: DestinationReachPolicy? = null,
) {
    /**
     * One page of the inbox, newest activity first. [cursorText] continues after the previous
     * page; `nextCursor` is null on the last page. Blocked threads are filtered after paging, so a
     * page can be short without being the last.
     */
    suspend fun listConversations(
        userId: UUID,
        cursorText: String? = null,
    ): ConversationListResponseDto {
        val after = cursorText?.takeIf { it.isNotBlank() }?.toConversationCursorOrThrow()
        val limit = MessagingServiceDefaults.ThreadLimit
        val fetched = repository.listConversations(userId, limit + 1, after)
        val page = fetched.take(limit)
        val nextCursor =
            if (fetched.size > limit) {
                page.last().let { ConversationPageCursor(it.updatedAt, it.conversationId).toToken() }
            } else {
                null
            }
        val visible = conversationGuard.filterBlockedConversations(userId, page)
        val readReceiptCache = mutableMapOf<UUID, Boolean>()
        return ConversationListResponseDto(
            items = dtoMapper.toDtos(visible, userId, readReceiptCache),
            nextCursor = nextCursor,
        )
    }

    suspend fun createDirectConversation(
        viewerUserId: UUID,
        request: CreateDirectConversationRequestDto,
    ): ConversationDetailDto {
        val targetUserId = request.targetUserId.toMessagingUuidOrThrow()
        if (targetUserId == viewerUserId) throw MessagingException("INVALID_CONVERSATION_TARGET")
        conversationGuard.requireNoDirectBlock(viewerUserId, targetUserId)

        val origin = request.origin.trim().lowercase()
        if (origin !in MessagingServiceDefaults.origins) throw MessagingException("INVALID_CONVERSATION_ORIGIN")
        if (riskPolicyService?.isSocialActionRestricted(viewerUserId) == true) {
            throw MessagingException("RISK_RESTRICTED")
        }
        // G3-C: Free and Social can browse another city but not open a chat there. A tie the viewer
        // can already see (a thread in their inbox, a match, a profile link, an announced trip) is
        // never refused. Nothing the target sent them (a view, Spark, like) counts: allowing the chat
        // for it would reveal the paid Viewed Me / Likes You. After the block, hide and risk checks;
        // refusals are capped.
        when (destinationReachPolicy?.decide(viewerUserId, targetUserId)) {
            DestinationReachDecision.SELECT_REQUIRED -> throw MessagingException("DESTINATION_SELECT_REQUIRED")
            DestinationReachDecision.RATE_LIMITED -> throw MessagingException("RATE_LIMITED")
            else -> Unit
        }

        val conversation =
            repository.getOrCreateDirectConversation(
                viewerUserId = viewerUserId,
                targetUserId = targetUserId,
                origin = origin,
            ) ?: throw MessagingException("MESSAGING_NOT_ALLOWED")
        // No noteActToward here: an empty conversation is invisible to the target until the opener
        // writes (the inbox lists it only for its creator), so opening is neither an interaction at
        // resolution nor a flip. The first message is (MessagingMessageActions).

        val detail =
            repository.getConversationDetail(
                viewerUserId,
                conversation.conversationId,
                MessagingServiceDefaults.MessagePageLimit,
            )
        return detail?.let { dtoMapper.toDto(it, viewerUserId) }
            ?: ConversationDetailDto(conversation = dtoMapper.toDto(conversation, viewerUserId), messages = emptyList())
    }

    suspend fun getConversationDetail(
        userId: UUID,
        conversationIdText: String,
        beforeCursorText: String? = null,
        limitText: String? = null,
    ): ConversationDetailDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        val before = beforeCursorText?.takeIf { it.isNotBlank() }?.toMessageCursorOrThrow()
        val limit = limitText.toMessageLimitOrThrow()
        val detail =
            repository.getConversationDetail(userId, conversationId, limit, before)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireVisibleToViewer(detail.conversation, userId)
        return dtoMapper.toDto(detail, userId)
    }

    suspend fun markConversationRead(
        userId: UUID,
        conversationIdText: String,
    ): ConversationDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        conversationGuard.requireOpenConversation(repository, userId, conversationId)
        val conversation =
            repository.markConversationRead(userId, conversationId)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        val readReceiptCache = mutableMapOf<UUID, Boolean>()
        // MC-4 (M1): a repeat mark (nothing new to read) publishes nothing, so a client that refetches on a
        // MESSAGE_READ can't loop with the other side's read mark.
        if (conversation.readMarkMoved && featureAccess.readReceiptsAllowed(userId, readReceiptCache)) {
            // SEC-5 (#34): the socket hint is a read receipt too, so a participant whose plan has no read
            // receipts (Free) never gets it, exactly as the HTTP DTO masks `read` for them.
            val audience =
                conversation.participants
                    .filter { participant ->
                        participant.userId == userId || featureAccess.readReceiptsAllowed(participant.userId, readReceiptCache)
                    }.map { it.userId }
                    .toSet()
            realtimePublisher.publishDelta(
                type = MessageDeltaType.MESSAGE_READ,
                conversation = conversation,
                statuses = MessagingParticipantStatuses.active,
                actorUserId = userId,
                audience = audience,
            )
        }
        // Every client open and refresh of a thread ends with this read mark, whose conversation replaces
        // the open one, so only it carries the "Bring your partner" offer (one query per open).
        val partnerOffers = repository.loadPartnerOffers(userId, conversation)
        val coolingDown = repository.isOwnPartnerInviteCoolingDown(userId, conversationId)
        return dtoMapper.toDto(
            conversation.copy(partnerOffers = partnerOffers, ownPartnerInviteCoolingDown = coolingDown),
            userId,
        )
    }

    suspend fun sendTypingIndicator(
        userId: UUID,
        conversationIdText: String,
        request: SendTypingIndicatorRequestDto,
    ) {
        if (!featureAccess.typingIndicatorsAllowed(userId)) return
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        // MC-8: typing reads the members only (no last message, unread count or match facts).
        val conversation = repository.getConversationParticipants(userId, conversationId) ?: return
        runCatching { conversationGuard.requireMessagingAllowed(conversation, userId) }.getOrElse { return }

        val actor =
            conversation.participants.firstOrNull { participant ->
                participant.userId == userId && participant.status == ConversationParticipantStatus.ACTIVE
            } ?: return
        val recipientIds =
            conversation.participants
                .filter { participant ->
                    participant.userId != userId &&
                        participant.status == ConversationParticipantStatus.ACTIVE &&
                        featureAccess.typingIndicatorsAllowed(participant.userId)
                }.map { it.userId }
                .distinct()
        if (recipientIds.isEmpty()) return

        realtimePublisher.publishTyping(
            conversation = conversation,
            actor = actor,
            recipientIds = recipientIds,
            isTyping = request.isTyping,
        )
    }
}
