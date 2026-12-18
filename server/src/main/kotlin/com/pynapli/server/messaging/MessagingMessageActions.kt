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
    private val viewOnceOpenGate = ViewOnceOpenGate()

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

        // MC-8: the members only (no message page): the guard and the sender's own DTO read this. The fan-out
        // re-reads the members after the write (publishCreatedMessage): a leave can commit between here and the insert.
        val conversation =
            repository.getConversationParticipants(userId, conversationId)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireMessagingAllowed(conversation, userId)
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

        publishCreatedMessage(userId, conversationId, message)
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
        // MC-VO: a view-once photo carries no caption, so no text sits outside the view-once guarantee
        // (inbox preview, export).
        if (request.viewOnce && caption.isNotEmpty()) throw MessagingException(VIEW_ONCE_NO_CAPTION)
        val clientIdempotencyKey = request.clientIdempotencyKey.toClientIdempotencyKeyOrThrow()
        requireUnrestrictedSocialAction(userId)

        // MC-8: the members only (no message page): the guard and the sender's own DTO read this. The fan-out
        // re-reads the members after the write (publishCreatedMessage): a leave can commit between here and the insert.
        val conversation =
            repository.getConversationParticipants(userId, conversationId)
                ?: throw MessagingException("CONVERSATION_NOT_FOUND")
        conversationGuard.requireMessagingAllowed(conversation, userId)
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
                viewOnce = request.viewOnce,
            ) ?: throw MessagingException("CONVERSATION_NOT_FOUND")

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
        publishCreatedMessage(userId, conversationId, message)
        return message
    }

    suspend fun revealMedia(
        userId: UUID,
        messageId: UUID,
    ): MessageDto {
        // A view-once reveal can't be undone: check the conversation is still open for this person (no
        // block, no unmatch, not hidden from them) before it is written.
        val conversation = requireMessageConversationOpen(userId, messageId)
        val revealed =
            repository.recordMediaReveal(userId, messageId)
                ?: throw MessagingException("MESSAGE_NOT_FOUND")
        // MC-VO: a view-once photo is never revealed here (the SQL writes no row for it either); its only way in
        // is the open route, so an old or modded client gets neither a URL nor a ledger row.
        if (revealed.viewOnce) throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        // MC-8: the conversation the guard just loaded (a reveal changes no membership), not a second load.
        return dtoMapper.toDto(
            record = revealed,
            viewerUserId = userId,
            conversation = conversation?.takeIf { it.conversationId == revealed.conversationId },
        )
    }

    /**
     * MC-VO: the single enforcement point of a view-once photo. Returns its bytes (never a URL) to a recipient
     * once: the open is claimed per recipient in `message_media_reveals`. The bytes are read before the claim, so
     * a storage failure never spends the view and the claim transaction stays short. The same viewer may be
     * served the same bytes again for [VIEW_ONCE_GRACE_SECONDS] after their open (a response lost on the wire);
     * after that it is VIEW_ONCE_ALREADY_OPENED. The sender, a joiner after the photo, a deleted photo and a closed
     * conversation are refused. A won claim tells the conversation (ids only) so the sender's canonical refetch
     * shows "Opened"; published after the claim commits. One open per (viewer, photo) runs at a time
     * ([ViewOnceOpenGate]), so parallel opens never each hold a copy of the bytes; the request limit
     * (RateLimitedAction.VIEW_ONCE_OPEN) is counted before the route runs.
     */
    suspend fun openViewOnce(
        userId: UUID,
        messageId: UUID,
    ): MessageMediaBytes = viewOnceOpenGate.withOpen(userId, messageId) { openViewOnceGated(userId, messageId) }

    private suspend fun openViewOnceGated(
        userId: UUID,
        messageId: UUID,
    ): MessageMediaBytes {
        val gateway = messageMediaGateway ?: throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        val target =
            repository.findViewOnceOpenTarget(userId, messageId)
                ?: throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        // Blocked, unmatched or hidden: the existing refusal, as for every message action. Stricter than
        // requireMessageConversationOpen: a conversation that can't be loaded for the viewer refuses too.
        val conversation =
            repository.getConversationParticipants(userId, target.conversationId)
                ?: throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        conversationGuard.requireVisibleToViewer(conversation, userId, "MESSAGE_NOT_FOUND")
        if (target.openedAt != null) {
            // Grace first: a just-spent photo's asset is already soft-deleted, but its bytes are still stored.
            if (!target.withinGrace) throw MessagingException(VIEW_ONCE_ALREADY_OPENED)
            if (target.assetPurged) throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
            return gateway.readBytes(target.mediaAssetId) ?: throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        }
        if (target.assetUnavailable) throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        val bytes = gateway.readBytes(target.mediaAssetId) ?: throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        return when (repository.claimViewOnceOpen(userId, messageId)) {
            ViewOnceClaim.Won -> {
                publishViewOnceOpened(userId, target.conversationId)
                bytes
            }
            // A concurrent open by the same viewer won: these are the same bytes it served.
            ViewOnceClaim.WithinGrace -> bytes
            ViewOnceClaim.Spent -> throw MessagingException(VIEW_ONCE_ALREADY_OPENED)
            ViewOnceClaim.NotAvailable -> throw MessagingException(VIEW_ONCE_NOT_AVAILABLE)
        }
    }

    /**
     * MC-8: the members are re-read after the claim commits (the guard's load can predate a leave); nothing is
     * published when the conversation no longer loads for [userId].
     */
    private suspend fun publishViewOnceOpened(
        userId: UUID,
        conversationId: UUID,
    ) {
        val conversation = repository.getConversationParticipants(userId, conversationId) ?: return
        realtimePublisher.publishDelta(
            type = MessageDeltaType.CONVERSATION_UPDATED,
            conversation = conversation,
            statuses = MessagingParticipantStatuses.active,
            actorUserId = userId,
        )
    }

    suspend fun deleteOwnMessage(
        userId: UUID,
        messageId: UUID,
    ): MessageDto {
        requireMessageConversationOpen(userId, messageId)
        val deleted =
            repository.deleteOwnMessage(userId, messageId)
                ?: throw MessagingException("MESSAGE_NOT_FOUND")
        // MC-8: the members re-read after the delete commits (members only, no message page), so a member who left
        // since the guard's load hears nothing; nothing is published when the conversation no longer loads.
        repository.getConversationParticipants(userId, deleted.conversationId)?.let { conversation ->
            realtimePublisher.publishDelta(
                type = MessageDeltaType.MESSAGE_DELETED,
                conversation = conversation,
                messageId = deleted.messageId,
                statuses = MessagingParticipantStatuses.active,
                actorUserId = userId,
            )
        }
        return dtoMapper.toDto(deleted, userId)
    }

    /**
     * A message action on a conversation that is closed for [userId] (a block, an unmatch, or hidden
     * from them) is MESSAGE_NOT_FOUND, exactly like a message they can't see. Returns the conversation it
     * checked (members only, MC-8), or null when none loads (the action's own write then answers).
     */
    private suspend fun requireMessageConversationOpen(
        userId: UUID,
        messageId: UUID,
    ): ConversationRecord? {
        val conversationId = repository.findMessageConversationId(userId, messageId) ?: return null
        val conversation = repository.getConversationParticipants(userId, conversationId) ?: return null
        conversationGuard.requireVisibleToViewer(conversation, userId, "MESSAGE_NOT_FOUND")
        return conversation
    }

    private suspend fun publishCreatedMessage(
        userId: UUID,
        conversationId: UUID,
        message: MessageDto,
    ) {
        // MC-8: the members as they are after the send committed, not the guard's earlier load: a leave or a Psync
        // group's end that landed in between is seen here. A conversation that no longer loads publishes nothing.
        val conversation = repository.getConversationParticipants(userId, conversationId) ?: return
        // A message in a one-to-one conversation is an act the other person sees: if they hide from the
        // sender (a bind that raced it), the pair is exempt from now on. In a group the other people's
        // view of the sender doesn't depend on the block, so nothing changes there. Before the recipients
        // are worked out, so an exemption made here counts.
        val others =
            conversation.participants
                .filter { it.userId != userId }
                .map { it.userId }
                .distinct()
        if (others.size == 1) conversationGuard.noteActToward(userId, others.single())
        // MC-1 (M6): the push goes to exactly the delta's recipients, so nobody the conversation is closed for
        // (the inbox rule: in a group where two members blocked each other, neither hears of a third member's
        // message) and nobody the sender hides from (they are never shown the message) gets either.
        val recipients =
            realtimePublisher.publishDelta(
                type = MessageDeltaType.MESSAGE_CREATED,
                conversation = conversation,
                messageId = UUID.fromString(message.messageId),
                statuses = MessagingParticipantStatuses.active,
                actorUserId = userId,
            )
        notificationDispatcher.enqueueMessageNotifications(
            actorUserId = userId,
            conversationId = conversationId,
            messageId = message.messageId,
            participants = recipients,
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

/** MC-VO: not a view-once photo the caller may open (any guard), or its bytes are gone. 404. */
internal const val VIEW_ONCE_NOT_AVAILABLE = "VIEW_ONCE_NOT_AVAILABLE"

/** MC-VO: the caller already opened this view-once photo (past the 30 s re-serve window). 410. */
internal const val VIEW_ONCE_ALREADY_OPENED = "VIEW_ONCE_ALREADY_OPENED"

/** MC-VO: a view-once photo was sent with a caption. 400. */
internal const val VIEW_ONCE_NO_CAPTION = "VIEW_ONCE_NO_CAPTION"
