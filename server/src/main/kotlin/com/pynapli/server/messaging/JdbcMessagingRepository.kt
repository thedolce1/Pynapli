package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.viewerTokenIfTargeted
import com.pynapli.server.db.withConnection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcMessagingRepository(
    private val dataSource: DataSource,
    // "Hide from people you know": the viewer's reads (inbox, thread, read mark, offers) leave out
    // anyone hiding from the viewer. Required, so a dropped wiring fails the build instead of filtering nothing.
    private val contactBlockTokens: ContactBlockTokens,
) : MessagingRepository {
    private suspend fun tokenFor(viewerUserId: UUID): String = dataSource.viewerTokenIfTargeted(contactBlockTokens, viewerUserId)

    override suspend fun listConversations(
        userId: UUID,
        limit: Int,
        after: ConversationPageCursor?,
    ): List<ConversationRecord> = dataSource.listMessagingConversations(userId, limit, after, tokenFor(userId)).withOwnViewOnceSpendOfLast(userId)

    override suspend fun getOrCreateDirectConversation(
        viewerUserId: UUID,
        targetUserId: UUID,
        origin: String,
        conversationIdFactory: () -> UUID,
    ): ConversationRecord? =
        dataSource
            .getOrCreateDirectMessagingConversation(
                viewerUserId = viewerUserId,
                targetUserId = targetUserId,
                origin = origin,
                conversationIdFactory = conversationIdFactory,
            )?.withOwnViewOnceSpendOfLast(viewerUserId)

    override suspend fun openPsyncGroupConversation(
        userA: UUID,
        userB: UUID,
        onlyIfDeliveryPending: Boolean,
    ): PsyncGroupOpening =
        dataSource.openPsyncGroupConversation(
            userA = userA,
            userB = userB,
            tokens = contactBlockTokens,
            onlyIfDeliveryPending = onlyIfDeliveryPending,
        )

    override suspend fun isPsyncGroupCreationPending(
        userA: UUID,
        userB: UUID,
    ): Boolean = dataSource.withConnection { connection -> connection.psyncGroupCreationPending(userA, userB) }

    override suspend fun findPsyncGroupConversationId(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): UUID? = dataSource.withConnection { connection -> connection.findPsyncGroupFor(viewerUserId, otherUserId) }

    override suspend fun getConversationDetail(
        userId: UUID,
        conversationId: UUID,
        limit: Int,
        before: MessagePageCursor?,
    ): ConversationDetailRecord? =
        dataSource
            .getMessagingConversationDetail(
                userId = userId,
                conversationId = conversationId,
                limit = limit,
                before = before,
                viewerContactToken = tokenFor(userId),
            )?.withOwnViewOnceSpend(userId)

    override suspend fun getConversationParticipants(
        userId: UUID,
        conversationId: UUID,
    ): ConversationRecord? = dataSource.getMessagingConversationParticipants(userId, conversationId)

    override suspend fun markConversationRead(
        userId: UUID,
        conversationId: UUID,
    ): ConversationRecord? = dataSource.markMessagingConversationRead(userId, conversationId, tokenFor(userId))?.withOwnViewOnceSpendOfLast(userId)

    override suspend fun sendMessage(
        userId: UUID,
        conversationId: UUID,
        body: String,
        moderationStatus: String,
        bodyFingerprint: String?,
        safetyReason: String?,
        clientIdempotencyKey: String?,
        messageIdFactory: () -> UUID,
    ): MessageRecord? =
        dataSource
            .sendMessagingTextMessage(
                userId = userId,
                conversationId = conversationId,
                body = body,
                moderationStatus = moderationStatus,
                bodyFingerprint = bodyFingerprint,
                safetyReason = safetyReason,
                clientIdempotencyKey = clientIdempotencyKey,
                messageIdFactory = messageIdFactory,
            ).withOwnViewOnceSpend(userId)

    override suspend fun deleteOwnMessage(
        userId: UUID,
        messageId: UUID,
    ): MessageRecord? = dataSource.deleteOwnMessagingMessage(userId, messageId)

    override suspend fun countRecentMessagesByFingerprint(
        userId: UUID,
        bodyFingerprint: String,
        since: Instant,
    ): Int = dataSource.countRecentMessagingMessagesByFingerprint(userId, bodyFingerprint, since)

    override suspend fun hasSentMessageInConversation(
        userId: UUID,
        conversationId: UUID,
    ): Boolean = dataSource.hasSentMessagingMessageInConversation(userId, conversationId)

    override suspend fun firstMessageStillAllowed(
        userId: UUID,
        conversationId: UUID,
    ): Boolean = dataSource.withConnection { connection -> connection.firstGridMessageAllowed(userId, conversationId) }

    override suspend fun getActiveLinkedPartnerUserId(userId: UUID): UUID? = dataSource.getActiveLinkedPartnerUserId(userId)

    override suspend fun inviteLinkedPartner(
        inviterUserId: UUID,
        conversationId: UUID,
        partnerUserId: UUID,
    ): PartnerInviteResult =
        when (
            val result =
                dataSource.inviteLinkedMessagingPartner(
                    inviterUserId = inviterUserId,
                    conversationId = conversationId,
                    partnerUserId = partnerUserId,
                )
        ) {
            is PartnerInviteResult.Invited -> result.copy(conversation = result.conversation.withOwnViewOnceSpendOfLast(inviterUserId))
            else -> result
        }

    override suspend fun acceptPartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID?,
    ): ConversationDetailRecord? = dataSource.acceptMessagingPartnerInvite(userId, conversationId, inviteId)?.withOwnViewOnceSpend(userId)

    override suspend fun declinePartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID?,
    ): Boolean = dataSource.declineMessagingPartnerInvite(userId, conversationId, inviteId)

    override suspend fun leaveConversation(
        userId: UUID,
        conversationId: UUID,
    ): Boolean = dataSource.leaveMessagingConversation(userId, conversationId, contactBlockTokens)

    override suspend fun loadPartnerOffers(
        viewerUserId: UUID,
        conversation: ConversationRecord,
    ): ConversationPartnerOffersRecord? = dataSource.loadMessagingPartnerOffers(viewerUserId, conversation, tokenFor(viewerUserId))

    override suspend fun isOwnPartnerInviteCoolingDown(
        viewerUserId: UUID,
        conversationId: UUID,
    ): Boolean = dataSource.isOwnPartnerInviteCoolingDown(viewerUserId, conversationId)

    override suspend fun sendMediaMessage(
        userId: UUID,
        conversationId: UUID,
        mediaAssetId: UUID,
        contentType: String?,
        pixelWidth: Int?,
        pixelHeight: Int?,
        body: String,
        moderationStatus: String,
        bodyFingerprint: String?,
        safetyReason: String?,
        clientIdempotencyKey: String?,
        messageIdFactory: () -> UUID,
        viewOnce: Boolean,
    ): MessageRecord? =
        dataSource
            .sendMessagingMediaMessage(
                userId = userId,
                conversationId = conversationId,
                mediaAssetId = mediaAssetId,
                contentType = contentType,
                pixelWidth = pixelWidth,
                pixelHeight = pixelHeight,
                body = body,
                moderationStatus = moderationStatus,
                bodyFingerprint = bodyFingerprint,
                safetyReason = safetyReason,
                clientIdempotencyKey = clientIdempotencyKey,
                messageIdFactory = messageIdFactory,
                viewOnce = viewOnce,
            ).withOwnViewOnceSpend(userId)

    override suspend fun isMediaAssetAlreadySent(
        userId: UUID,
        conversationId: UUID,
        mediaAssetId: UUID,
        clientIdempotencyKey: String?,
    ): Boolean = dataSource.isMessagingMediaAssetSpent(userId, conversationId, mediaAssetId)

    override suspend fun recordMediaReveal(
        userId: UUID,
        messageId: UUID,
    ): MessageRecord? = dataSource.recordMessagingMediaReveal(userId, messageId).withOwnViewOnceSpend(userId)

    override suspend fun findViewOnceOpenTarget(
        userId: UUID,
        messageId: UUID,
    ): ViewOnceOpenTarget? = dataSource.findMessagingViewOnceOpenTarget(userId, messageId, tokenFor(userId))

    override suspend fun claimViewOnceOpen(
        userId: UUID,
        messageId: UUID,
    ): ViewOnceClaim = dataSource.claimMessagingViewOnceOpen(userId, messageId, contactBlockTokens, tokenFor(userId))

    override suspend fun findMessageConversationId(
        userId: UUID,
        messageId: UUID,
    ): UUID? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.conversation_id
                    FROM messages m
                    JOIN conversation_participants cp
                      ON cp.conversation_id = m.conversation_id
                     AND cp.user_id = ?
                     AND cp.left_at IS NULL
                     AND cp.invitation_status IN ('active', 'invited')
                    WHERE m.id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, messageId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
                }
        }

    // MC-VO: the one place the sender's hide-aware "Opened" ([spentOwnViewOncePhotoIds]) is applied: every record
    // this repository returns goes through these, so the thread, the inbox's last messages, single-message reads and
    // replayed sends agree. Each call checks all its records on one connection, and a call with none of the viewer's
    // own outstanding view-once photos costs nothing.
    private suspend fun spentOwnViewOnce(
        viewerUserId: UUID,
        records: List<MessageRecord>,
    ): Set<UUID> {
        if (records.none { it.needsOwnViewOnceRecheck(viewerUserId) }) return emptySet()
        return dataSource.withConnection { connection -> connection.spentOwnViewOncePhotoIds(viewerUserId, records, contactBlockTokens) }
    }

    private suspend fun MessageRecord?.withOwnViewOnceSpend(viewerUserId: UUID): MessageRecord? {
        val message = this ?: return null
        return message.withOwnViewOnceSpendFrom(spentOwnViewOnce(viewerUserId, listOf(message)))
    }

    private suspend fun ConversationRecord.withOwnViewOnceSpendOfLast(viewerUserId: UUID): ConversationRecord = listOf(this).withOwnViewOnceSpendOfLast(viewerUserId).single()

    private suspend fun List<ConversationRecord>.withOwnViewOnceSpendOfLast(viewerUserId: UUID): List<ConversationRecord> {
        val spent = spentOwnViewOnce(viewerUserId, mapNotNull { it.lastMessage })
        if (spent.isEmpty()) return this
        return map { conversation -> conversation.copy(lastMessage = conversation.lastMessage?.withOwnViewOnceSpendFrom(spent)) }
    }

    private suspend fun ConversationDetailRecord.withOwnViewOnceSpend(viewerUserId: UUID): ConversationDetailRecord {
        val spent = spentOwnViewOnce(viewerUserId, messages + listOfNotNull(conversation.lastMessage))
        if (spent.isEmpty()) return this
        return copy(
            conversation = conversation.copy(lastMessage = conversation.lastMessage?.withOwnViewOnceSpendFrom(spent)),
            messages = messages.map { it.withOwnViewOnceSpendFrom(spent) },
        )
    }
}
