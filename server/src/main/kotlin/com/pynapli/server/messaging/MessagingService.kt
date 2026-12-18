package com.pynapli.server.messaging

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.metrics.ProductMetrics
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.MessageReviewRiskSignalPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SendTypingIndicatorRequestDto
import java.time.Clock
import java.util.UUID

class MessagingService(
    private val repository: MessagingRepository,
    blockRepository: BlockRepository? = null,
    notificationPublisher: NotificationPublisher? = null,
    messageBroadcaster: MessageBroadcaster? = null,
    rateLimitService: RateLimitService? = null,
    messageSafetyPolicy: MessageSafetyPolicy = MessageSafetyPolicy(),
    messageReviewRiskSignalPublisher: MessageReviewRiskSignalPublisher? = null,
    riskPolicyService: RiskPolicyService? = null,
    subscriptionService: SubscriptionService? = null,
    clock: Clock = Clock.systemUTC(),
    activityService: ActivityService? = null,
    messageMediaGateway: MessageMediaGateway? = null,
    private val productMetrics: ProductMetrics? = null,
    // "Hide from people you know" (viewer side only): pair with JdbcMessagingRepository's tokens.
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G3-C: reaching people in another city is Select (DestinationReachPolicy).
    destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // Unmatch (S2-1): conversations with an unmatched person are hidden and closed, as with a block.
    unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
    // Participant avatars: the Grid thumbnail when ready (MessagingDtoMapper).
    mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
) {
    private val featureAccess = MessagingFeatureAccess(subscriptionService)
    private val dtoMapper = MessagingDtoMapper(featureAccess, messageMediaGateway, contactBlockVisibility, mediaImages)
    private val conversationGuard = MessagingConversationGuard(blockRepository, contactBlockVisibility, unmatchLookup)
    private val realtimePublisher =
        MessagingRealtimePublisher(messageBroadcaster, clock, conversationGuard, contactBlockVisibility, blockRepository, unmatchLookup)
    private val notificationDispatcher = MessagingNotificationDispatcher(notificationPublisher)
    private val conversationActions =
        MessagingConversationActions(
            repository = repository,
            dtoMapper = dtoMapper,
            conversationGuard = conversationGuard,
            realtimePublisher = realtimePublisher,
            featureAccess = featureAccess,
            riskPolicyService = riskPolicyService,
            destinationReachPolicy = destinationReachPolicy,
        )
    private val messageActions =
        MessagingMessageActions(
            repository = repository,
            dtoMapper = dtoMapper,
            conversationGuard = conversationGuard,
            realtimePublisher = realtimePublisher,
            notificationDispatcher = notificationDispatcher,
            rateLimitService = rateLimitService,
            messageSafetyPolicy = messageSafetyPolicy,
            messageReviewRiskSignalPublisher = messageReviewRiskSignalPublisher,
            riskPolicyService = riskPolicyService,
            clock = clock,
            messageMediaGateway = messageMediaGateway,
        )
    private val partnerActions =
        MessagingPartnerConversationActions(
            repository = repository,
            dtoMapper = dtoMapper,
            conversationGuard = conversationGuard,
            realtimePublisher = realtimePublisher,
            notificationDispatcher = notificationDispatcher,
            activityService = activityService,
            riskPolicyService = riskPolicyService,
        )

    /** [MatchConversationOpener] backed by this service; see [openMatchConversation]. */
    val matchConversationOpener: MatchConversationOpener = MatchConversationOpener { a, b -> openMatchConversation(a, b) }

    /**
     * Get or create the swipe-origin direct conversation for a new match and tell both people's
     * Messages to refetch. A conversation that already exists (they talked from the Grid) is reused
     * and moved up to the match time; it shows in both rails until each person opens it.
     * Blocked pairs get nothing. A failure is thrown: the caller delivers this through the match
     * side-effect outbox, which keeps it for a retry (the match itself already stands).
     */
    suspend fun openMatchConversation(
        userA: UUID,
        userB: UUID,
    ) {
        if (userA == userB) return
        val conversation =
            repository.getOrCreateDirectConversation(
                viewerUserId = userA,
                targetUserId = userB,
                origin = MATCH_CONVERSATION_ORIGIN,
            ) ?: return
        realtimePublisher.publishDelta(
            type = MessageDeltaType.CONVERSATION_UPDATED,
            conversation = conversation,
            statuses = MessagingParticipantStatuses.visible,
            // Nobody made this change: no hint to either person if the other hides from them (a Psync
            // together match can pair someone with a person hiding from them).
            subjectUserIds = listOf(userA, userB),
        )
    }

    /** [PsyncGroupConversationOpener] backed by this service; see [openPsyncGroupConversation]. */
    val psyncGroupConversationOpener: PsyncGroupConversationOpener =
        PsyncGroupConversationOpener { a, b -> openPsyncGroupConversation(a, b) }

    /**
     * Psync couple group (P-8): get-or-create the group of the together match [userA] and [userB] belong to,
     * then tell all three people's Messages to refetch (as [openMatchConversation] does for a pair). Nobody
     * made this change, so the delta names all three as its subjects and hints nothing about who hides from
     * whom. A group that can't be made is reported back ([PsyncGroupOpening.Refused]); the caller opens the
     * ordinary 1:1s.
     */
    suspend fun openPsyncGroupConversation(
        userA: UUID,
        userB: UUID,
        onlyIfDeliveryPending: Boolean = false,
    ): PsyncGroupOpening {
        if (userA == userB) return PsyncGroupOpening.NotTogether
        val opening = repository.openPsyncGroupConversation(userA, userB, onlyIfDeliveryPending)
        // Only a group made now is news: a repeat (the second effect, a retry, a lookup) publishes nothing.
        if (opening is PsyncGroupOpening.Opened && opening.created) {
            val conversation =
                opening.participantUserIds.firstNotNullOfOrNull { viewer ->
                    repository.getConversationDetail(viewer, opening.conversationId, limit = 1)?.conversation
                }
            if (conversation != null) {
                realtimePublisher.publishDelta(
                    type = MessageDeltaType.CONVERSATION_UPDATED,
                    conversation = conversation,
                    statuses = MessagingParticipantStatuses.visible,
                    subjectUserIds = opening.participantUserIds,
                )
            }
        }
        return opening
    }

    /** [PsyncGroupConversationLookup] backed by this service; see [resolvePsyncGroupConversationId]. */
    val psyncGroupConversationLookup: PsyncGroupConversationLookup =
        PsyncGroupConversationLookup { viewer, other -> resolvePsyncGroupConversationId(viewer, other) }

    /**
     * What the Swipe / like-back responses, the match moment and the recap name: the live Psync couple group the
     * viewer is in for their together match with [otherUserId]. When the together match's group is still owed
     * (its MATCH effect not delivered yet: the fast path failed and the drainer hasn't run), the idempotent,
     * locked opener runs first, so "Send a message" never falls back to minting a 1:1 beside a group the
     * drainer makes a moment later. If the gates refuse (the delivery will open the 1:1s), null is right. A
     * group whose delivery already ran is never made here, so a fallback the delivery chose is never re-decided.
     */
    suspend fun resolvePsyncGroupConversationId(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): UUID? {
        if (viewerUserId == otherUserId) return null
        if (repository.isPsyncGroupCreationPending(viewerUserId, otherUserId)) {
            openPsyncGroupConversation(viewerUserId, otherUserId, onlyIfDeliveryPending = true)
        }
        return repository.findPsyncGroupConversationId(viewerUserId, otherUserId)
    }

    /** The live Psync couple group the viewer is in for their together match with [otherUserId], if any (read only). */
    suspend fun findPsyncGroupConversationId(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): UUID? = repository.findPsyncGroupConversationId(viewerUserId, otherUserId)

    suspend fun listConversations(
        userId: UUID,
        cursorText: String? = null,
    ): ConversationListResponseDto = conversationActions.listConversations(userId, cursorText)

    suspend fun createDirectConversation(
        viewerUserId: UUID,
        request: CreateDirectConversationRequestDto,
    ): ConversationDetailDto = conversationActions.createDirectConversation(viewerUserId, request)

    suspend fun getConversationDetail(
        userId: UUID,
        conversationIdText: String,
        beforeCursorText: String? = null,
        limitText: String? = null,
    ): ConversationDetailDto =
        conversationActions.getConversationDetail(
            userId = userId,
            conversationIdText = conversationIdText,
            beforeCursorText = beforeCursorText,
            limitText = limitText,
        )

    suspend fun markConversationRead(
        userId: UUID,
        conversationIdText: String,
    ): ConversationDto = conversationActions.markConversationRead(userId, conversationIdText)

    suspend fun sendMessage(
        userId: UUID,
        conversationIdText: String,
        request: SendMessageRequestDto,
    ): MessageDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        val message = messageActions.sendText(userId, conversationId, request)
        productMetrics?.record(ProductMetrics.MESSAGE_SENT)
        return message
    }

    suspend fun createMessageMediaUploadSlot(
        userId: UUID,
        request: com.pynapli.shared.network.dto.CreateMessageMediaUploadRequestDto,
    ): com.pynapli.shared.network.dto.MessageMediaUploadSlotDto = messageActions.createMediaUploadSlot(userId, request)

    suspend fun sendMediaMessage(
        userId: UUID,
        conversationIdText: String,
        request: com.pynapli.shared.network.dto.SendMediaMessageRequestDto,
    ): MessageDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        val message = messageActions.sendMedia(userId, conversationId, request)
        productMetrics?.record(ProductMetrics.MESSAGE_SENT)
        return message
    }

    suspend fun revealMessageMedia(
        userId: UUID,
        messageIdText: String,
    ): MessageDto {
        val messageId = messageIdText.toMessagingUuidOrThrow()
        return messageActions.revealMedia(userId, messageId)
    }

    /** MC-VO: a view-once photo's bytes, once (see [MessagingMessageActions.openViewOnce]). */
    suspend fun openViewOncePhoto(
        userId: UUID,
        messageIdText: String,
    ): MessageMediaBytes {
        val messageId = messageIdText.toMessagingUuidOrThrow()
        return messageActions.openViewOnce(userId, messageId)
    }

    suspend fun deleteOwnMessage(
        userId: UUID,
        messageIdText: String,
    ): MessageDto {
        val messageId = messageIdText.toMessagingUuidOrThrow()
        return messageActions.deleteOwnMessage(userId, messageId)
    }

    suspend fun inviteLinkedPartnerToConversation(
        userId: UUID,
        conversationIdText: String,
    ): ConversationDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        return partnerActions.inviteLinkedPartnerToConversation(userId, conversationId)
    }

    /**
     * [inviteIdText] (optional `inviteId` query parameter) names the invite a third party approves when
     * several are open; without it the server resolves the invite from who is acting.
     */
    suspend fun acceptPartnerInvite(
        userId: UUID,
        conversationIdText: String,
        inviteIdText: String? = null,
    ): ConversationDetailDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        return partnerActions.acceptPartnerInvite(userId, conversationId, inviteIdText.toInviteIdOrThrow())
    }

    suspend fun declinePartnerInvite(
        userId: UUID,
        conversationIdText: String,
        inviteIdText: String? = null,
    ): ConversationPartnerInviteResponseDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        return partnerActions.declinePartnerInvite(userId, conversationId, inviteIdText.toInviteIdOrThrow())
    }

    private fun String?.toInviteIdOrThrow(): UUID? =
        this?.takeIf { it.isNotBlank() }?.let { text ->
            runCatching { UUID.fromString(text) }.getOrElse { throw MessagingException("PARTNER_INVITE_NOT_FOUND") }
        }

    suspend fun leaveConversation(
        userId: UUID,
        conversationIdText: String,
    ): ConversationPartnerInviteResponseDto {
        val conversationId = conversationIdText.toMessagingUuidOrThrow()
        return partnerActions.leaveConversation(userId, conversationId)
    }

    suspend fun sendTypingIndicator(
        userId: UUID,
        conversationIdText: String,
        request: SendTypingIndicatorRequestDto,
    ) = conversationActions.sendTypingIndicator(userId, conversationIdText, request)
}

class MessagingException(
    val code: String,
) : RuntimeException(code)

// The origin a match opens its conversation with. The new-matches rail itself is decided by the
// server per viewer (ConversationRecord.newMatch), not by origin.
internal const val MATCH_CONVERSATION_ORIGIN = "swipe"

// The origin of a Psync couple group (P-8). Server-made only: never accepted from a client
// (MessagingServiceDefaults.origins).
internal const val PSYNC_CONVERSATION_ORIGIN = "psync"
