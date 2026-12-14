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
            connection.listConversationIds(userId, limit, after, viewerContactToken).mapNotNull { conversationId ->
                connection.loadConversation(userId, conversationId, viewerContactToken)
            }
        }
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
            val updatedRows = connection.markRead(userId, conversationId)
            if (updatedRows == 0) return@withContext null
            // Opening a conversation marks it read: that is the viewer acting on a new match.
            connection.acknowledgeMatchInInbox(userId, conversationId)
            connection.acknowledgePsyncGroupInInbox(userId, conversationId, viewerContactToken)
            connection.loadConversation(userId, conversationId, viewerContactToken)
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
 * MC-VO: the sender's "Opened" on their own view-once photos in [messages]. The SQL flag ([VIEW_ONCE_ALL_OPENED])
 * counts everyone who could read the photo; one the sender hides from ("Hide from people you know") is never shown
 * it, so they never open it and the photo would read "Sent" for good. Only the sender's own photos the SQL still
 * reads as outstanding ([needsOwnViewOnceRecheck]) are re-checked with [spentViewOnceAssetId]'s hide-aware rule,
 * so a page with none costs nothing extra. Without [tokens] the SQL flag stands. JdbcMessagingRepository applies
 * it to every record it returns (thread, inbox last message, single-message reads, replays), so all paths agree.
 */
internal fun java.sql.Connection.withViewOnceSpendOfOwnPhotos(
    viewerUserId: UUID,
    messages: List<MessageRecord>,
    tokens: ContactBlockTokens?,
): List<MessageRecord> {
    if (tokens == null) return messages
    return messages.map { message ->
        if (message.needsOwnViewOnceRecheck(viewerUserId) && spentViewOnceAssetId(message.messageId, tokens) != null) {
            message.copy(viewOnceAllOpened = true)
        } else {
            message
        }
    }
}

/** MC-VO: [viewerUserId]'s own live view-once photo that the SQL flag still reads as not opened by everyone. */
internal fun MessageRecord.needsOwnViewOnceRecheck(viewerUserId: UUID): Boolean =
    viewOnce && !viewOnceAllOpened && senderUserId == viewerUserId && deletedAt == null
