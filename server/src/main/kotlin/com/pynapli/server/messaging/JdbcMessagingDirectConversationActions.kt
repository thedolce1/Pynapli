package com.pynapli.server.messaging

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.getOrCreateDirectMessagingConversation(
    viewerUserId: UUID,
    targetUserId: UUID,
    origin: String,
    conversationIdFactory: () -> UUID,
): ConversationRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.autoCommit = false
            try {
                val existingId = connection.findDirectConversationId(viewerUserId, targetUserId)
                // MC-4 (M19): a Grid open of a chat already under way (a user message in it, or the pair matched)
                // reopens it from the profile as the inbox does, even after the target turned Grid messages to "No
                // one": that gate is about starting a conversation. Only the Grid gate; a swipe open still needs a match.
                val alreadyStarted =
                    origin == "grid" &&
                        existingId != null &&
                        connection.directThreadAlreadyStarted(existingId, viewerUserId, targetUserId)
                if (!alreadyStarted && !connection.targetAllowsConversation(viewerUserId, targetUserId, origin)) {
                    connection.rollback()
                    return@withContext null
                }

                val conversationId =
                    if (existingId != null) {
                        // A match reusing an older (Grid) conversation: bring it to the top of the
                        // inbox so it reaches the new-matches rail. No-op once done.
                        if (origin == MATCH_CONVERSATION_ORIGIN) connection.bringMatchedConversationForward(existingId)
                        existingId
                    } else {
                        val newId = conversationIdFactory()
                        try {
                            connection.insertDirectConversation(
                                conversationId = newId,
                                viewerUserId = viewerUserId,
                                targetUserId = targetUserId,
                                origin = origin,
                            )
                            newId
                        } catch (error: SQLException) {
                            // Concurrent duplicate create lost the pair unique-index race. A new
                            // connection is needed because this one is in a failed transaction.
                            if (error.sqlState == JdbcMessagingRepositoryDefaults.UniqueViolationSqlState) {
                                connection.rollback()
                                return@withContext this@getOrCreateDirectMessagingConversation.connection.use { lookup ->
                                    lookup.findDirectConversationId(viewerUserId, targetUserId)?.let { racedId ->
                                        lookup.loadConversation(viewerUserId, racedId)
                                    }
                                }
                            }
                            throw error
                        }
                    }

                connection.commit()
                connection.loadConversation(viewerUserId, conversationId)
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }
