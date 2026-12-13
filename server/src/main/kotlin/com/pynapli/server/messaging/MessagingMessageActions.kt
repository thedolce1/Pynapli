package com.pynapli.server.messaging

import com.pynapli.server.safety.MessageReviewRiskSignalPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.CreateMessageMediaUploadRequestDto
import com.pynapli.shared.network.dto.MESSAGE_BODY_MAX_LENGTH
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MessageMediaUploadSlotDto
import com.pynapli.shared.network.dto.SendMediaMessageRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

internal class MessagingMessageActions(
    private val repository: MessagingRepository,
    private val dtoMapper: MessagingDtoMapper,
    private val conversationGuard: MessagingConversationGuard,
    private val realtimePublisher: MessagingRealtimePublisher,
    private val notificationDispatcher: MessagingNotificationDispatcher,
    private val rateLimitService: RateLimitService?,
    private val messageSafetyPolicy: MessageSafetyPolicy,
    private val messageReviewRiskSignalPublisher: MessageReviewRiskSignalPublisher?,
    private val riskPolicyService: RiskPolicyService?,
    private val clock: Clock,
    private val messageMediaGateway: MessageMediaGateway?,
) {
    suspend fun sendText(
        userId: UUID,
        conversationId: UUID,
        request: SendMessageRequestDto,
    ): MessageDto {
        val body = request.body.trim()
        if (body.isEmpty()) throw MessagingException("MESSAGE_BODY_EMPTY")
        if (body.length > MESSAGE_BODY_MAX_LENGTH) throw MessagingException("MESSAGE_BODY_TOO_LONG")
        val clientIdempotencyKey = request.clientIdempotencyKey.toClientIdempotencyKeyOrThrow()
        requireUnrestrictedSocialAction(userId)

        val detail =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireMessagingAllowed(detail.conversation, userId)
        requireFirstMessageStillAllowed(userId, conversationId)

        val isFirstMessage = !repository.hasSentMessageInConversation(userId, conversationId)
        if (isFirstMessage && rateLimitService?.check(userId, RateLimitedAction.FIRST_MESSAGE)?.allowed == false) {
            throw MessagingException("RATE_LIMITED")
        }

        val safetyDecision = evaluateMessageSafety(userId, body, isFirstMessage)
        val messageRecord =
            repository.sendMessage(
                userId = userId,
                conversationId = conversationId,
                body = body,
                moderationStatus = safetyDecision.moderationStatus,
                // RT-4 review: only a first message is fingerprinted, so ordinary reuse inside started
                // chats never feeds the first-message duplicate hold.
                bodyFingerprint = safetyDecision.bodyFingerprint.takeIf { isFirstMessage },
                safetyReason = safetyDecision.safetyReason,
                clientIdempotencyKey = clientIdempotencyKey,
            ) ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        val conversation = repository.getConversationDetail(userId, conversationId, limit = 1)?.conversation
        val message =
            dtoMapper.toDto(
                record = messageRecord,
                viewerUserId = userId,
                conversation = conversation,
                readReceiptCache = mutableMapOf(),
            )

        // RT-4 review: a replay answers with the original, which already published whatever it could.
        if (messageRecord.replayed) return message
        if (message.status == MessageModerationStatus.HELD) {
            recordHeldMessageRiskSignal(userId, message, safetyDecision)
            return message
        }

        publishCreatedMessage(userId, conversationId, message, conversation)
        return message
    }

    suspend fun createMediaUploadSlot(
        userId: UUID,
        request: CreateMessageMediaUploadRequestDto,
    ): MessageMediaUploadSlotDto {
        val gateway = messageMediaGateway ?: throw MessagingException("MEDIA_NOT_AVAILABLE")
        requireUnrestrictedSocialAction(userId)
        return gateway.createUploadSlot(userId, request)
    }

    suspend fun sendMedia(
        userId: UUID,
        conversationId: UUID,
        request: SendMediaMessageRequestDto,
    ): MessageDto {
        val gateway = messageMediaGateway ?: throw MessagingException("MEDIA_NOT_AVAILABLE")
        val mediaAssetId = request.mediaAssetId.toMessagingUuidOrThrow()
        val caption = request.body.trim()
        if (caption.length > MESSAGE_BODY_MAX_LENGTH) throw MessagingException("MESSAGE_BODY_TOO_LONG")
        val clientIdempotencyKey = request.clientIdempotencyKey.toClientIdempotencyKeyOrThrow()
        requireUnrestrictedSocialAction(userId)

        val detail =
            repository.getConversationDetail(userId, conversationId, limit = 1)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireMessagingAllowed(detail.conversation, userId)
        requireFirstMessageStillAllowed(userId, conversationId)

        // RT-4 (R5): a photo as the first message passes the same first-message gates as text: the
        // first-message rate limit here, and the link / duplicate hold on its caption below. All before
        // the asset is prepared (which marks it ready), so a refused send changes nothing.
        val isFirstMessage = !repository.hasSentMessageInConversation(userId, conversationId)
        if (isFirstMessage && rateLimitService?.check(userId, RateLimitedAction.FIRST_MESSAGE)?.allowed == false) {
            throw MessagingException("RATE_LIMITED")
        }
        // RT-4 (R5): a chat photo goes out once. Read here so a reuse is refused before any work; the
        // send transaction's ledger row (V171) stays the authority for races.
        if (repository.isMediaAssetAlreadySent(userId, conversationId, mediaAssetId, clientIdempotencyKey)) {
            throw MessagingException(MEDIA_ALREADY_SENT)
        }
        // An empty caption has nothing to hold, and every caption-less photo would share one fingerprint
        // (the third would be held as a duplicate), so only a caption is judged and fingerprinted.
        val safetyDecision = if (caption.isEmpty()) null else evaluateMessageSafety(userId, caption, isFirstMessage)

        val prepared =
            gateway.prepareOutboundMedia(userId, mediaAssetId)
                ?: throw MessagingException("INVALID_MEDIA")

        val messageRecord =
            repository.sendMediaMessage(
                userId = userId,
                conversationId = conversationId,
                mediaAssetId = mediaAssetId,
                contentType = prepared.contentType,
                pixelWidth = prepared.pixelWidth,
                pixelHeight = prepared.pixelHeight,
                body = caption,
                moderationStatus = safetyDecision?.moderationStatus ?: MessageModerationStatus.VISIBLE,
                bodyFingerprint = safetyDecision?.bodyFingerprint?.takeIf { isFirstMessage },
                safetyReason = safetyDecision?.safetyReason,
                clientIdempotencyKey = clientIdempotencyKey,
            ) ?: throw MessagingException("CONVERSATION_NOT_FOUND")

        val conversation = repository.getConversationDetail(userId, conversationId, limit = 1)?.conversation
        val message = dtoMapper.toDto(record = messageRecord, viewerUserId = userId, conversation = conversation)
        // RT-4 review: a replay (a keyed retry, or the sender's own keyless retry of this photo) answers
        // with the original and publishes nothing: no delta, no push, no act toward the recipient. The
        // original send already published if it was visible. A replay of a held, moderator-removed or
        // deleted message is answered with that message as stored (the sender's own; the canonical
        // refetch shows what is left of it) and is never turned into a fresh notification.
        if (messageRecord.replayed) return message
        if (message.status == MessageModerationStatus.HELD) {
            // Held like text: no delta, no push; the recipient sees nothing until a moderator releases it.
            safetyDecision?.let { recordHeldMessageRiskSignal(userId, message, it) }
            return message
        }
        publishCreatedMessage(userId, conversationId, message, conversation)
        return message
    }

    suspend fun revealMedia(
        userId: UUID,
        messageId: UUID,
    ): MessageDto {
        // A view-once reveal can't be undone: check the conversation is still open for this person (no
        // block, no unmatch, not hidden from them) before it is written.
        requireMessageConversationOpen(userId, messageId)
        val revealed =
            repository.recordMediaReveal(userId, messageId)
                ?: throw MessagingException("MESSAGE_NOT_FOUND")
        val conversation = repository.getConversationDetail(userId, revealed.conversationId, limit = 1)?.conversation
        return dtoMapper.toDto(record = revealed, viewerUserId = userId, conversation = conversation)
    }

    suspend fun deleteOwnMessage(
        userId: UUID,
        messageId: UUID,
    ): MessageDto {
        requireMessageConversationOpen(userId, messageId)
        val deleted =
            repository.deleteOwnMessage(userId, messageId)
                ?: throw MessagingException("MESSAGE_NOT_FOUND")
        val participants =
            repository
                .getConversationDetail(userId, deleted.conversationId, limit = 1)
                ?.conversation
                ?.participants
                .orEmpty()
        realtimePublisher.publishDelta(
            type = MessageDeltaType.MESSAGE_DELETED,
            conversationId = deleted.conversationId,
            participants = participants,
            messageId = deleted.messageId,
            statuses = MessagingParticipantStatuses.active,
            actorUserId = userId,
        )
        return dtoMapper.toDto(deleted, userId)
    }

    /**
     * A message action on a conversation that is closed for [userId] (a block, an unmatch, or hidden
     * from them) is MESSAGE_NOT_FOUND, exactly like a message they can't see.
     */
    private suspend fun requireMessageConversationOpen(
        userId: UUID,
        messageId: UUID,
    ) {
        val conversationId = repository.findMessageConversationId(userId, messageId) ?: return
        val conversation = repository.getConversationDetail(userId, conversationId, limit = 1)?.conversation ?: return
        conversationGuard.requireVisibleToViewer(conversation, userId, "MESSAGE_NOT_FOUND")
    }

    private suspend fun publishCreatedMessage(
        userId: UUID,
        conversationId: UUID,
        message: MessageDto,
        conversation: ConversationRecord?,
    ) {
        val everyone = conversation?.participants.orEmpty()
        // A message in a one-to-one conversation is an act the other person sees: if they hide from the
        // sender (a bind that raced it), the pair is exempt from now on. In a group the other people's
        // view of the sender doesn't depend on the block, so nothing changes there.
        val others = everyone.filter { it.userId != userId }.map { it.userId }.distinct()
        if (others.size == 1) conversationGuard.noteActToward(userId, others.single())
        // MC-1 (M6): no delta and no push to anyone the conversation is closed for (the inbox rule): in a
        // group where two members blocked each other, a third member's message reaches neither of them.
        val participants =
            if (conversation == null) {
                everyone
            } else {
                everyone.filterNot { it.userId != userId && conversationGuard.isClosedFor(conversation, it.userId) }
            }
        realtimePublisher.publishDelta(
            type = MessageDeltaType.MESSAGE_CREATED,
            conversationId = conversationId,
            participants = participants,
            messageId = UUID.fromString(message.messageId),
            statuses = MessagingParticipantStatuses.active,
            actorUserId = userId,
        )
        notificationDispatcher.enqueueMessageNotifications(
            actorUserId = userId,
            conversationId = conversationId,
            messageId = message.messageId,
            participants = participants,
        )
    }

    private suspend fun evaluateMessageSafety(
        userId: UUID,
        body: String,
        isFirstMessage: Boolean,
    ): MessageSafetyDecision {
        val bodyFingerprint = messageSafetyPolicy.fingerprint(body)
        if (!isFirstMessage) return MessageSafetyDecision.visible(bodyFingerprint)

        val recentDuplicateCount =
            repository.countRecentMessagesByFingerprint(
                userId = userId,
                bodyFingerprint = bodyFingerprint,
                since = clock.instant().minusSeconds(MessageSafetyPolicy.DUPLICATE_LOOKBACK_SECONDS),
            )
        return messageSafetyPolicy.evaluateFirstMessage(
            body = body,
            recentDuplicateCount = recentDuplicateCount,
            bodyFingerprint = bodyFingerprint,
        )
    }

    /**
     * RT-1 (R10): the first message of an empty Grid thread re-reads the recipient's "who can message me",
     * so opening a thread never pre-authorises a later message the recipient no longer allows. The same
     * refusal as a refused open.
     */
    private suspend fun requireFirstMessageStillAllowed(
        userId: UUID,
        conversationId: UUID,
    ) {
        if (!repository.firstMessageStillAllowed(userId, conversationId)) {
            throw MessagingException("MESSAGING_NOT_ALLOWED")
        }
    }

    private suspend fun requireUnrestrictedSocialAction(userId: UUID) {
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) {
            throw MessagingException("RISK_RESTRICTED")
        }
    }

    private suspend fun recordHeldMessageRiskSignal(
        userId: UUID,
        message: MessageDto,
        safetyDecision: MessageSafetyDecision,
    ) {
        safetyDecision.safetyReason?.let { reason ->
            runCatching {
                messageReviewRiskSignalPublisher?.recordMessageHeld(
                    userId = userId,
                    messageId = UUID.fromString(message.messageId),
                    reason = reason,
                )
            }.onFailure { error ->
                logger.warn("Failed to record held-message risk signal for message {}", message.messageId, error)
            }
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(MessagingMessageActions::class.java)
    }
}
