package com.pynapli.server.messaging

import com.pynapli.server.profilelink.lockActiveLinkBetween
import java.sql.Connection
import java.util.UUID

internal fun Connection.acceptOpenPartnerInvite(
    conversationId: UUID,
    userId: UUID,
    invite: PartnerChatInviteRecord,
    role: PartnerInviteUserRole,
) {
    val partnerAccepted =
        invite.partnerStatus == PARTNER_INVITE_ACCEPTED ||
            role == PartnerInviteUserRole.InvitedPartner
    // RT-1 (consent default, "no silent adds"): in a Psync couple group EVERY active participant other than
    // the inviter approves a newcomer, read live at each accept (someone who became active since must
    // approve too); any one decline declines (declineOpenPartnerInvite). Elsewhere one approval, as before.
    val everyoneMustApprove = conversationOrigin(conversationId) == PSYNC_CONVERSATION_ORIGIN
    if (everyoneMustApprove && role == PartnerInviteUserRole.ThirdPartyApprover) {
        recordPartnerInviteApproval(invite.inviteId, userId)
    }
    val thirdPartyAccepted =
        if (everyoneMustApprove) {
            everyApproverApproved(conversationId, invite)
        } else {
            invite.thirdPartyStatus == PARTNER_INVITE_ACCEPTED ||
                role == PartnerInviteUserRole.ThirdPartyApprover
        }
    val fullyAccepted = partnerAccepted && thirdPartyAccepted
    // Activating the invitee must not put blocked people together: re-check against everyone present
    // (active participants and other open invitees), whoever's accept completes it. The generic
    // refusal; the caller's transaction rolls back.
    if (fullyAccepted && inviteeBlockedInConversation(conversationId, invite.invitedPartnerUserId)) {
        throw MessagingException("MESSAGING_NOT_ALLOWED")
    }
    // SEC-7 (#3): an invite is the couple's, so it only completes while the two are still linked (FOR SHARE: an
    // unlink in flight is waited for, and it resolves the invite). An ex never joins the thread.
    if (fullyAccepted && !lockActiveLinkBetween(invite.inviterUserId, invite.invitedPartnerUserId)) {
        throw MessagingException("PARTNER_INVITE_NOT_FOUND")
    }

    prepareStatement(
        """
        UPDATE partner_chat_invites
        SET partner_status = CASE WHEN ? THEN ? ELSE partner_status END,
            third_party_status = CASE WHEN ? THEN ? ELSE third_party_status END,
            resolved_at = CASE WHEN ? THEN now() ELSE resolved_at END
        WHERE id = ?
          AND resolved_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setBoolean(1, role == PartnerInviteUserRole.InvitedPartner)
        statement.setString(2, PARTNER_INVITE_ACCEPTED)
        // A Psync group's chat approval is "accepted" only once everyone approved (and back to pending if
        // someone who has not approved became active since); elsewhere the approver's yes sets it.
        statement.setBoolean(3, everyoneMustApprove || role == PartnerInviteUserRole.ThirdPartyApprover)
        statement.setString(4, if (thirdPartyAccepted) PARTNER_INVITE_ACCEPTED else PARTNER_INVITE_PENDING)
        statement.setBoolean(5, fullyAccepted)
        statement.setObject(6, invite.inviteId)
        statement.executeUpdate()
    }

    if (fullyAccepted) {
        activateInvitedPartner(conversationId, invite.invitedPartnerUserId)
        // Someone new is in: anyone else who had said yes must say yes again, knowing who is there.
        resetWaitingPartnerAcceptances(conversationId)
    } else if (role == PartnerInviteUserRole.InvitedPartner) {
        recordInvitedPartnerResponse(conversationId, userId)
    }

    markConversationGroup(conversationId, causedByUserId = invite.invitedPartnerUserId)
}

/** SEC-7 (#3): FOR SHARE on the links of every pair with an open invite in [conversationId] (see the accept). */
internal fun Connection.lockPartnerLinksOfOpenInvites(conversationId: UUID) {
    val pairs =
        prepareStatement(
            """
            SELECT DISTINCT inviter_user_id, invited_partner_user_id
            FROM partner_chat_invites
            WHERE thread_id = ?
              AND resolved_at IS NULL
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, conversationId)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java))
                    }
                }
            }
        }
    pairs.sortedBy { (a, b) -> minOf(a, b).toString() }.forEach { (a, b) -> lockActiveLinkBetween(a, b) }
}

internal fun Connection.declineOpenPartnerInvite(
    conversationId: UUID,
    invite: PartnerChatInviteRecord,
    role: PartnerInviteUserRole,
) {
    prepareStatement(
        """
        UPDATE partner_chat_invites
        SET partner_status = CASE WHEN ? THEN ? ELSE partner_status END,
            third_party_status = CASE WHEN ? THEN ? ELSE third_party_status END,
            resolved_at = now()
        WHERE id = ?
          AND resolved_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setBoolean(1, role == PartnerInviteUserRole.InvitedPartner)
        statement.setString(2, PARTNER_INVITE_DECLINED)
        statement.setBoolean(3, role == PartnerInviteUserRole.ThirdPartyApprover)
        statement.setString(4, PARTNER_INVITE_DECLINED)
        statement.setObject(5, invite.inviteId)
        statement.executeUpdate()
    }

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
        statement.setObject(2, invite.invitedPartnerUserId)
        statement.executeUpdate()
    }
    touchConversation(conversationId, causedByUserId = invite.invitedPartnerUserId)
}

private fun Connection.conversationOrigin(conversationId: UUID): String? =
    prepareStatement("SELECT origin FROM conversations WHERE id = ?").use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getString("origin") else null }
    }

/** RT-1: [approverUserId]'s yes to [inviteId] (V165), kept until the invite is gone. Idempotent. */
private fun Connection.recordPartnerInviteApproval(
    inviteId: UUID,
    approverUserId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO partner_chat_invite_approvals (invite_id, approver_user_id)
        VALUES (?, ?)
        ON CONFLICT (invite_id, approver_user_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, inviteId)
        statement.setObject(2, approverUserId)
        statement.executeUpdate()
    }
}

/**
 * RT-1: every active participant of [conversationId] other than [invite]'s inviter (and the invitee, who is
 * not active) has approved it. Read now, so the set is who is in the chat at this accept.
 */
private fun Connection.everyApproverApproved(
    conversationId: UUID,
    invite: PartnerChatInviteRecord,
): Boolean =
    prepareStatement(
        """
        SELECT NOT EXISTS (
            SELECT 1
            FROM conversation_participants cp
            WHERE cp.conversation_id = ?
              AND cp.left_at IS NULL
              AND cp.invitation_status = 'active'
              AND cp.user_id <> ?
              AND cp.user_id <> ?
              AND NOT EXISTS (
                  SELECT 1 FROM partner_chat_invite_approvals pa
                  WHERE pa.invite_id = ?
                    AND pa.approver_user_id = cp.user_id
              )
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, invite.inviterUserId)
        statement.setObject(3, invite.invitedPartnerUserId)
        statement.setObject(4, invite.inviteId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

private fun Connection.activateInvitedPartner(
    conversationId: UUID,
    partnerUserId: UUID,
) {
    prepareStatement(
        """
        UPDATE conversation_participants
        SET invitation_status = 'active',
            joined_at = now(),
            last_read_at = now(),
            invitation_responded_at = now(),
            left_at = NULL,
            message_expiry_seconds = NULL
        WHERE conversation_id = ?
          AND user_id = ?
          AND invitation_status = 'invited'
          AND left_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, partnerUserId)
        statement.executeUpdate()
    }
}

private fun Connection.recordInvitedPartnerResponse(
    conversationId: UUID,
    userId: UUID,
) {
    prepareStatement(
        """
        UPDATE conversation_participants
        SET invitation_responded_at = now()
        WHERE conversation_id = ?
          AND user_id = ?
          AND invitation_status = 'invited'
          AND left_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.setObject(2, userId)
        statement.executeUpdate()
    }
}
