package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.profilelink.lockActiveLinkBetween
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

internal suspend fun DataSource.inviteLinkedMessagingPartner(
    inviterUserId: UUID,
    conversationId: UUID,
    partnerUserId: UUID,
): PartnerInviteResult =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                // SEC-7 review: the partner was read before this transaction; re-check the link here, FOR SHARE,
                // as accept, Psync create and Tonight do. An unlink in flight is waited for, and a link it ended
                // writes no invite (its cleanup ran already and could never see one written after it).
                if (!connection.lockActiveLinkBetween(inviterUserId, partnerUserId)) {
                    connection.rollback()
                    return@withContext PartnerInviteResult.NoLinkedPartner
                }
                if (!connection.isActiveParticipant(inviterUserId, conversationId)) {
                    connection.rollback()
                    return@withContext PartnerInviteResult.ConversationNotFound
                }

                when (connection.participantStatus(conversationId, partnerUserId)) {
                    ParticipantStatus.Active -> {
                        connection.rollback()
                        return@withContext PartnerInviteResult.AlreadyInConversation
                    }
                    ParticipantStatus.Invited -> {
                        connection.rollback()
                        return@withContext PartnerInviteResult.AlreadyInvited
                    }
                    ParticipantStatus.None,
                    ParticipantStatus.Inactive,
                    -> Unit
                }

                if (connection.partnerInviteCooldownActive(conversationId, partnerUserId)) {
                    connection.rollback()
                    return@withContext PartnerInviteResult.CooldownActive
                }

                val inviteInserted =
                    connection.insertPartnerChatInvite(
                        conversationId = conversationId,
                        inviterUserId = inviterUserId,
                        partnerUserId = partnerUserId,
                    )
                if (!inviteInserted) {
                    connection.rollback()
                    return@withContext PartnerInviteResult.AlreadyInvited
                }

                connection.upsertInvitedParticipant(
                    conversationId = conversationId,
                    partnerUserId = partnerUserId,
                    inviterUserId = inviterUserId,
                )
                connection.markConversationGroup(conversationId, causedByUserId = partnerUserId)
                val conversation =
                    connection.loadConversation(inviterUserId, conversationId)
                        ?: run {
                            connection.rollback()
                            return@withContext PartnerInviteResult.ConversationNotFound
                        }
                connection.commit()
                PartnerInviteResult.Invited(conversation)
            }
        }
    }

internal suspend fun DataSource.acceptMessagingPartnerInvite(
    userId: UUID,
    conversationId: UUID,
    inviteId: UUID?,
): ConversationDetailRecord? =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                // SEC-7 (#3): the couple links behind this thread's open invites are read FOR SHARE before the
                // invite rows are locked, the same order an unlink takes them (link, then invites), so an
                // accept and an unlink queue instead of deadlocking.
                connection.lockPartnerLinksOfOpenInvites(conversationId)
                when (val action = connection.resolvePartnerInviteAction(userId, conversationId, inviteId)) {
                    null -> {
                        connection.rollback()
                        return@withContext null
                    }
                    // A lost response's retry: already done, answer with the thread as it is.
                    PartnerInviteAction.OwnInviteAlreadyResolved -> Unit
                    // Throws MESSAGING_NOT_ALLOWED (rolled back) when activating would put blocked people together.
                    is PartnerInviteAction.Respond ->
                        connection.acceptOpenPartnerInvite(conversationId, userId, action.invite, action.role)
                }
                val detail =
                    connection.loadConversation(userId, conversationId)?.let { conversation ->
                        val page =
                            connection.loadMessages(
                                userId,
                                conversationId,
                                JdbcMessagingRepositoryDefaults.MessagePageLimit,
                                before = null,
                            )
                        ConversationDetailRecord(
                            conversation = conversation,
                            messages = page.messages,
                            nextCursor = page.nextCursor,
                        )
                    }
                connection.commit()
                detail
            }
        }
    }

internal suspend fun DataSource.declineMessagingPartnerInvite(
    userId: UUID,
    conversationId: UUID,
    inviteId: UUID?,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                val action = connection.resolvePartnerInviteAction(userId, conversationId, inviteId)
                if (action !is PartnerInviteAction.Respond) {
                    connection.rollback()
                    return@withContext false
                }

                connection.declineOpenPartnerInvite(conversationId, action.invite, action.role)
                connection.commit()
                true
            }
        }
    }

internal suspend fun DataSource.leaveMessagingConversation(
    userId: UUID,
    conversationId: UUID,
    tokens: ContactBlockTokens? = null,
): Boolean =
    withContext(Dispatchers.IO) {
        connection.use { connection ->
            connection.inTransaction {
                connection.leaveConversationInTransaction(userId, conversationId, tokens)
            }
        }
    }

/**
 * [userId] leaves [conversationId]; the caller owns the transaction (leaving from the thread, and the
 * unmatch transaction, which makes one of the pair leave every group they share). True when they left.
 * MC-VO: an active member leaving shrinks who a view-once photo is waiting on, so every photo now spent has its
 * asset soft-deleted here, under the conversation lock ([softDeleteSpentViewOnceAssetsIn]; [tokens] decide who
 * the sender hides from, as at an open).
 * MC-3 (M8): when the leaver is one of the pair a `direct_conversations` row maps to this thread (a 1:1 that grew
 * into a group), the mapping is deleted too, so the pair's next open creates a fresh 1:1 instead of resolving to a
 * thread the leaver can no longer load. The old history stays sealed for the leaver.
 */
internal fun Connection.leaveConversationInTransaction(
    userId: UUID,
    conversationId: UUID,
    tokens: ContactBlockTokens? = null,
): Boolean {
    // Lock the open invites first, in the same order accept/decline do.
    val openInvites = loadOpenPartnerInvites(conversationId, forUpdate = true)
    // SEC-7 fix round 2: the conversation row before the seat, in the order a timer change takes them.
    lockConversationRow(conversationId)
    val wasActive = participantStatus(conversationId, userId) == ParticipantStatus.Active
    val updated = leaveConversationParticipant(userId, conversationId)
    if (updated > 0) {
        touchConversation(conversationId, causedByUserId = userId)
        resolvePartnerInvitesOfLeaver(conversationId, userId, openInvites)
        // The people a waiting invitee agreed to join changed: they must say yes again.
        if (wasActive) resetWaitingPartnerAcceptances(conversationId)
        if (wasActive) softDeleteSpentViewOnceAssetsIn(conversationId, tokens)
        deleteDirectMappingOfLeaver(conversationId, userId)
    }
    return updated > 0
}

/**
 * MC-3 (M8): drops this thread's `direct_conversations` row when [leaverUserId] is one of its pair. A third person
 * (an invited partner) leaving keeps it: the pair still share the thread, and a second 1:1 beside it would split
 * them. An unmatched pair stays refused upstream (MessagingConversationGuard.requireNoDirectBlock).
 */
private fun Connection.deleteDirectMappingOfLeaver(
    conversationId: UUID,
    leaverUserId: UUID,
) {
    prepareStatement(
        """
        DELETE FROM direct_conversations
        WHERE conversation_id = ?
          AND ?::uuid IN (user_a_id, user_b_id)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, leaverUserId)
        statement.executeUpdate()
    }
}

/**
 * AC-6 fix: an open "invite my partner" ends when the invitee or the inviter leaves the thread, so it never stays a
 * Requests row (and a badge) for a chat its people walked out of. Resolved as unlink severance does
 * (ProfileLinkSeveranceSql): partner_status 'declined', resolved_at now(), no third-party decline. When the inviter
 * leaves, the invitee's 'invited' seat is declined too, so the thread leaves their inbox. The invitee leaving has
 * already left their own seat.
 */
private fun Connection.resolvePartnerInvitesOfLeaver(
    conversationId: UUID,
    leaverUserId: UUID,
    openInvites: List<PartnerChatInviteRecord>,
) {
    val mine = openInvites.filter { it.invitedPartnerUserId == leaverUserId || it.inviterUserId == leaverUserId }
    for (invite in mine) {
        prepareStatement(
            """
            UPDATE partner_chat_invites
            SET partner_status = ?,
                resolved_at = now()
            WHERE id = ?
              AND resolved_at IS NULL
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, PARTNER_INVITE_DECLINED)
            statement.setObject(2, invite.inviteId)
            statement.executeUpdate()
        }
        if (invite.inviterUserId == leaverUserId) declineInvitedSeat(conversationId, invite.invitedPartnerUserId)
    }
}

private fun Connection.declineInvitedSeat(
    conversationId: UUID,
    inviteeUserId: UUID,
) {
    prepareStatement(
        """
        UPDATE conversation_participants
        SET invitation_status = 'declined',
            invitation_responded_at = now(),
            left_at = now()
        WHERE conversation_id = ?
          AND user_id = ?
          AND invitation_status = 'invited'
          AND left_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, inviteeUserId)
        statement.executeUpdate()
    }
}
