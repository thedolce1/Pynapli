package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.sendMessagingTextMessage(
    userId: UUID,
    conversationId: UUID,
    body: String,
    moderationStatus: String,
    bodyFingerprint: String?,
    safetyReason: String?,
    clientIdempotencyKey: String?,
    messageIdFactory: () -> UUID,
): MessageRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.autoCommit = false
            try {
                if (!connection.isActiveParticipant(userId, conversationId)) {
                    connection.rollback()
                    return@withContext null
                }

                if (clientIdempotencyKey != null) {
                    val existing = connection.findMessageByIdempotencyKey(userId, conversationId, clientIdempotencyKey)
                    if (existing != null) {
                        connection.rollback()
                        return@withContext existing
                    }
                }

                // Serialised per conversation with leave, delete and moderation release (lockConversationRow).
                connection.lockConversationRow(conversationId)
                val message =
                    try {
                        connection.insertMessage(
                            messageId = messageIdFactory(),
                            userId = userId,
                            conversationId = conversationId,
                            body = body,
                            moderationStatus = moderationStatus,
                            bodyFingerprint = bodyFingerprint,
                            safetyReason = safetyReason,
                            clientIdempotencyKey = clientIdempotencyKey,
                        )
                    } catch (error: SQLException) {
                        if (
                            clientIdempotencyKey != null &&
                            error.sqlState == JdbcMessagingRepositoryDefaults.UniqueViolationSqlState
                        ) {
                            connection.rollback()
                            return@withContext this@sendMessagingTextMessage.connection.use { lookup ->
                                lookup.findMessageByIdempotencyKey(userId, conversationId, clientIdempotencyKey)
                            }
                        }
                        throw error
                    }

                if (moderationStatus == MessageModerationStatus.HELD && safetyReason != null) {
                    connection.insertMessageReviewQueue(
                        messageId = message.messageId,
                        senderUserId = userId,
                        conversationId = conversationId,
                        reason = safetyReason,
                    )
                }

                // A visible message ends a match's new-matches rail item for both people, in this
                // transaction; a held one waits for release (JdbcMessageModerationRepository).
                if (moderationStatus == MessageModerationStatus.VISIBLE) connection.consumeMatchInInbox(conversationId, senderUserId = userId)
                connection.touchConversationAt(conversationId, message.createdAt, causedByUserId = userId)
                connection.markSenderReadAt(userId, conversationId, message.createdAt)

                connection.commit()
                message
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

internal suspend fun DataSource.deleteOwnMessagingMessage(
    userId: UUID,
    messageId: UUID,
): MessageRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.autoCommit = false
            try {
                // SEC-7 fix round 2: the conversation row before the message row (lockConversationRow's lock order).
                connection.conversationIdOfMessage(messageId)?.let { connection.lockConversationRow(it) }
                val message = connection.deleteOwnVisibleMessage(userId, messageId)

                if (message == null) {
                    connection.rollback()
                    return@withContext null
                }

                // MC-1 (M2): the deleted photo's asset is soft-deleted with the message (unless an album or another
                // message still shows it), so the media cleanup sweep removes its objects once the retention window
                // passes and no open review or report holds them as evidence.
                message.mediaAssetId?.let { connection.softDeleteDeletedMessageMediaAsset(it) }
                connection.touchConversation(message.conversationId, causedByUserId = userId)
                connection.commit()
                message
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

internal suspend fun DataSource.sendMessagingMediaMessage(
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
    viewOnce: Boolean = false,
): MessageRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            if (!connection.isActiveParticipant(userId, conversationId)) return@withContext null
            // An idempotent replay returns the original message before the photo's one-send rule is read,
            // so a retried send of the same photo is never refused as a reuse.
            clientIdempotencyKey?.let { key ->
                connection.findMessageByIdempotencyKey(userId, conversationId, key)?.let { return@withContext it }
            }
            // The same sender sending the same photo into the same conversation again (a retry that lost its
            // response, with or without a key) gets the original message back rather than a refusal.
            connection.findOwnSentMediaMessage(userId, conversationId, mediaAssetId)?.let { return@withContext it }
            try {
                connection.inTransaction {
                    // Serialised per conversation, as the text send is.
                    lockConversationRow(conversationId)
                    val message =
                        insertMediaMessage(
                            messageId = messageIdFactory(),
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
                            viewOnce = viewOnce,
                        )
                    // RT-4 (R5): a chat photo goes out in exactly one message. The ledger's primary key is
                    // the authority; a second send of the same asset rolls the whole message back.
                    if (!bindMediaAssetToMessage(mediaAssetId, message.messageId)) {
                        throw MessagingException(MEDIA_ALREADY_SENT)
                    }
                    if (moderationStatus == MessageModerationStatus.HELD && safetyReason != null) {
                        insertMessageReviewQueue(
                            messageId = message.messageId,
                            senderUserId = userId,
                            conversationId = conversationId,
                            reason = safetyReason,
                        )
                    }
                    // A visible message ends a match's new-matches rail item for both people, with the
                    // message; a held one waits for release, as text does.
                    if (moderationStatus == MessageModerationStatus.VISIBLE) consumeMatchInInbox(conversationId, senderUserId = userId)
                    touchConversationAt(conversationId, message.createdAt, causedByUserId = userId)
                    message
                }
            } catch (error: SQLException) {
                // Two sends racing with the same idempotency key: the loser meets the key's unique index
                // and returns the winner's message, as the text path does.
                if (clientIdempotencyKey != null && error.sqlState == JdbcMessagingRepositoryDefaults.UniqueViolationSqlState) {
                    this@sendMessagingMediaMessage.connection.use { lookup ->
                        lookup.findMessageByIdempotencyKey(userId, conversationId, clientIdempotencyKey)
                    } ?: throw error
                } else {
                    throw error
                }
            } catch (error: MessagingException) {
                // Two sends of the same photo racing: the loser's own retry gets the winner's message;
                // anyone else's stays refused.
                if (error.code == MEDIA_ALREADY_SENT) {
                    connection.findOwnSentMediaMessage(userId, conversationId, mediaAssetId) ?: throw error
                } else {
                    throw error
                }
            }
        }
    }

/**
 * RT-4 (R5): binds [mediaAssetId] to [messageId] in `message_media_sends` (V171). False when the asset
 * already went out in another message.
 */
private fun Connection.bindMediaAssetToMessage(
    mediaAssetId: UUID,
    messageId: UUID,
): Boolean =
    prepareStatement(
        """
        INSERT INTO message_media_sends (media_asset_id, message_id)
        VALUES (?, ?)
        ON CONFLICT (media_asset_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.setObject(2, messageId)
        statement.executeUpdate() > 0
    }

/**
 * RT-4 (R5): [userId]'s own message in [conversationId] that sent [mediaAssetId], if the photo went out
 * there (a retried send is answered with it). Delivery status mirrors the stored moderation status.
 */
private fun Connection.findOwnSentMediaMessage(
    userId: UUID,
    conversationId: UUID,
    mediaAssetId: UUID,
): MessageRecord? =
    prepareStatement(
        """
        SELECT messages.id, messages.conversation_id, messages.sender_user_id, messages.body, messages.created_at,
               messages.moderation_status, messages.deleted_at, messages.message_type, messages.media_asset_id,
               messages.client_idempotency_key,
               $MESSAGE_REPLAY_MEDIA_COLUMNS
        FROM message_media_sends s
        JOIN messages ON messages.id = s.message_id
        WHERE s.media_asset_id = ?
          AND messages.sender_user_id = ?
          AND messages.conversation_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.setObject(2, userId)
        statement.setObject(3, conversationId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                rs.toMessageRecord(deliveryStatus = rs.replayDeliveryStatus()).withReplayMedia(rs)
            }
        }
    }

/**
 * RT-4 (R5): whether [mediaAssetId] already went out in a message other than [userId]'s own message in
 * [conversationId] (a retry of that same send, answered with the original by the send itself).
 */
internal suspend fun DataSource.isMessagingMediaAssetSpent(
    userId: UUID,
    conversationId: UUID,
    mediaAssetId: UUID,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.sender_user_id, m.conversation_id
                    FROM message_media_sends s
                    LEFT JOIN messages m ON m.id = s.message_id
                    WHERE s.media_asset_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, mediaAssetId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            false
                        } else {
                            val ownRetry =
                                rs.getObject("sender_user_id", UUID::class.java) == userId &&
                                    rs.getObject("conversation_id", UUID::class.java) == conversationId
                            !ownRetry
                        }
                    }
                }
        }
    }

/** RT-4 (R5): the chat photo already went out in another message; a chat photo is sent once. */
internal const val MEDIA_ALREADY_SENT = "MEDIA_ALREADY_SENT"

internal suspend fun DataSource.recordMessagingMediaReveal(
    userId: UUID,
    messageId: UUID,
): MessageRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            val message = connection.loadMessageForViewer(userId, messageId) ?: return@withContext null
            if (message.mediaAssetId == null) return@withContext null
            // MC-VO: a view-once photo is answered as it is (the service refuses it); no ledger row.
            if (message.viewOnce) return@withContext message
            connection.insertMessageMediaReveal(userId, messageId)
            connection.loadMessageForViewer(userId, messageId)
        }
    }

internal suspend fun DataSource.findMessagingViewOnceOpenTarget(
    userId: UUID,
    messageId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ViewOnceOpenTarget? = withContext(Dispatchers.IO) { connection.use { it.loadViewOnceOpenTarget(userId, messageId, viewerContactToken) } }

/**
 * MC-VO: the single enforcement point of a view-once open. Claims run one at a time per conversation (the
 * conversation-row lock, taken before any message row as delete does), so in a 3-4 person thread the last
 * recipient's claim always sees the others' committed opens and the spent asset is soft-deleted exactly once.
 * A claim that writes nothing re-reads the ledger: a row means a concurrent call (or an earlier one) won, no
 * row means a guard failed (deleted, left, hidden from the viewer) in between. [tokens] decide who the sender
 * hides from: the viewer's own guard, and who is left out of "every eligible recipient" ([spentViewOnceAssetId]).
 */
internal suspend fun DataSource.claimMessagingViewOnceOpen(
    userId: UUID,
    messageId: UUID,
    tokens: ContactBlockTokens?,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ViewOnceClaim =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val conversationId = conversationIdOfMessage(messageId)
                if (conversationId == null) {
                    ViewOnceClaim.NotAvailable
                } else {
                    lockConversationRow(conversationId)
                    if (insertViewOnceOpen(userId, messageId, viewerContactToken)) {
                        spentViewOnceAssetId(messageId, tokens)?.let { softDeleteSpentViewOnceMediaAsset(it, messageId) }
                        ViewOnceClaim.Won
                    } else {
                        when (viewOnceOpenWithinGrace(userId, messageId)) {
                            null -> ViewOnceClaim.NotAvailable
                            true -> ViewOnceClaim.WithinGrace
                            false -> ViewOnceClaim.Spent
                        }
                    }
                }
            }
        }
    }
