package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.contactblocks.ContactBlockTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.listMessagingConversations(
    userId: UUID,
    limit: Int,
    after: ConversationPageCursor? = null,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): List<ConversationRecord> =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            // MC-8 (M18): the page in a fixed number of queries, whatever its size (loadConversations).
            val ids = connection.listConversationIds(userId, limit, after, viewerContactToken)
            connection.loadConversations(userId, ids, viewerContactToken)
        }
    }

/** MC-8: [loadConversationParticipants] (members only) for paths that read nothing else. */
internal suspend fun DataSource.getMessagingConversationParticipants(
    userId: UUID,
    conversationId: UUID,
): ConversationRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.loadConversationParticipants(userId, conversationId) }
    }

internal suspend fun DataSource.getMessagingConversationDetail(
    userId: UUID,
    conversationId: UUID,
    limit: Int,
    before: MessagePageCursor?,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ConversationDetailRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            val conversation = connection.loadConversation(userId, conversationId, viewerContactToken) ?: return@withContext null
            val page = connection.loadMessages(userId, conversationId, limit, before, viewerContactToken)
            ConversationDetailRecord(
                conversation = conversation,
                messages = page.messages,
                nextCursor = page.nextCursor,
            )
        }
    }

internal suspend fun DataSource.markMessagingConversationRead(
    userId: UUID,
    conversationId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ConversationRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            if (!connection.hasReadableSeat(userId, conversationId)) return@withContext null
            val moved = connection.markRead(userId, conversationId)
            // Opening a conversation marks it read: that is the viewer acting on a new match.
            connection.acknowledgeMatchInInbox(userId, conversationId)
            connection.acknowledgePsyncGroupInInbox(userId, conversationId, viewerContactToken)
            connection.loadConversation(userId, conversationId, viewerContactToken)?.copy(readMarkMoved = moved)
        }
    }

internal suspend fun DataSource.countRecentMessagingMessagesByFingerprint(
    userId: UUID,
    bodyFingerprint: String,
    since: Instant,
): Int =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.countRecentMessagesByFingerprint(userId, bodyFingerprint, since)
        }
    }

internal suspend fun DataSource.hasSentMessagingMessageInConversation(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.hasSentMessageInConversation(userId, conversationId)
        }
    }

internal suspend fun DataSource.loadMessagingPartnerOffers(
    viewerUserId: UUID,
    conversation: ConversationRecord,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ConversationPartnerOffersRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.loadPartnerOffers(viewerUserId, conversation, viewerContactToken) }
    }

internal suspend fun DataSource.isOwnPartnerInviteCoolingDown(
    viewerUserId: UUID,
    conversationId: UUID,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection -> connection.isOwnPartnerInviteCoolingDown(viewerUserId, conversationId) }
    }

internal suspend fun DataSource.getActiveLinkedPartnerUserId(userId: UUID): UUID? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.loadActiveLinkedPartnerUserId(userId)
        }
    }

/**
 * MC-VO: which of [viewerUserId]'s own view-once photos in [messages] are spent, by message id. The SQL flag
 * ([VIEW_ONCE_ALL_OPENED]) counts everyone who could read the photo; one the sender hides from ("Hide from people
 * you know") is never shown it, so they never open it and the photo would read "Sent" for good. Only the sender's
 * own photos the SQL still reads as outstanding ([needsOwnViewOnceRecheck]) are candidates, deduplicated by id;
 * one query drops those nobody has opened yet (never spent), and only the rest pay [spentViewOnceAssetId]'s
 * hide-aware check. So a page of unopened photos costs one query, and none costs nothing. JdbcMessagingRepository
 * applies it once per call to every record it returns (thread, inbox last messages, single-message reads,
 * replays), so all paths agree.
 */
internal fun java.sql.Connection.spentOwnViewOncePhotoIds(
    viewerUserId: UUID,
    messages: List<MessageRecord>,
    tokens: ContactBlockTokens,
): Set<UUID> {
    val candidates = messages.filter { it.needsOwnViewOnceRecheck(viewerUserId) }.map { it.messageId }.distinct()
    if (candidates.isEmpty()) return emptySet()
    val opened =
        prepareStatement("SELECT DISTINCT message_id FROM message_media_reveals WHERE message_id = ANY(?)").use { statement ->
            statement.setArray(1, createArrayOf("uuid", candidates.toTypedArray()))
            statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }
    return candidates.filter { it in opened && spentViewOnceAssetId(it, tokens) != null }.toSet()
}

/** MC-VO: this record with the sender's "Opened" set when [spent] ([spentOwnViewOncePhotoIds]) holds it. */
internal fun MessageRecord.withOwnViewOnceSpendFrom(spent: Set<UUID>): MessageRecord = if (messageId in spent) copy(viewOnceAllOpened = true) else this

/** MC-VO: [viewerUserId]'s own live view-once photo that the SQL flag still reads as not opened by everyone. */
internal fun MessageRecord.needsOwnViewOnceRecheck(viewerUserId: UUID): Boolean = viewOnce && !viewOnceAllOpened && senderUserId == viewerUserId && deletedAt == null
