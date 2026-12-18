package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

const val MESSAGE_BODY_MAX_LENGTH = 2_000

/** Max length of a client-supplied message idempotency key (matches the DB CHECK constraint). */
const val MESSAGE_IDEMPOTENCY_KEY_MAX_LENGTH = 128

object ConversationParticipantStatus {
    const val ACTIVE = "active"
    const val INVITED = "invited"
    const val DECLINED = "declined"
    const val LEFT = "left"
}

object PartnerChatInviteStatus {
    const val PENDING = "pending"
    const val ACCEPTED = "accepted"
    const val DECLINED = "declined"
}

object MessageDeltaType {
    const val MESSAGE_CREATED = "message_created"
    const val MESSAGE_DELETED = "message_deleted"
    const val MESSAGE_READ = "message_read"
    const val CONVERSATION_UPDATED = "conversation_updated"
    const val TYPING_STARTED = "typing_started"
    const val TYPING_STOPPED = "typing_stopped"
}

object MessageType {
    const val USER = "user"
    const val SYSTEM = "system"
}

@Serializable
data class CreateDirectConversationRequestDto(
    val targetUserId: String,
    val origin: String = "grid",
)

@Serializable
data class ConversationDto(
    val conversationId: String,
    val kind: String,
    val origin: String,
    val participants: List<ConversationParticipantDto>,
    val lastMessage: MessageDto? = null,
    val unreadCount: Int,
    val updatedAt: String,
    // The single open partner invite older clients read: the one the viewer acts on first.
    val partnerInvite: PartnerChatInviteDto? = null,
    // Every open partner invite the viewer is party to, newest first: all of them for an active
    // participant, only their own for an invited person. Empty from a server that predates it.
    val partnerInvites: List<PartnerChatInviteDto> = emptyList(),
    // Server-decided: this conversation belongs in the viewer's Messages new-matches rail (a match the
    // viewer has not acted on yet; MESSAGING_SPEC "New-matches rail"). Per viewer. Null only from a
    // server that predates the field, where clients fall back to swipe origin + no last message.
    val newMatch: Boolean? = null,
    // Server-decided "Bring your partner" offer for the viewer (MESSAGING_SPEC "Partner Invite Flow"),
    // sent on the read mark (POST .../read, which every open ends with) only. Null when there is nothing to
    // offer, and from a server that predates it; clients then render the conversation as before.
    val partnerOffers: ConversationPartnerOffersDto? = null,
    // Server-decided, read mark only: the viewer's own partner may not be invited into this thread
    // again yet (24 hours after a decline by either side), so the manual Invite button stays hidden.
    // Null elsewhere and from older servers: the button shows as before.
    val ownPartnerInviteCoolingDown: Boolean? = null,
    // Server-decided (S2-1): the person the viewer is matched with in this direct conversation, which
    // is who "Unmatch" ends the match with. Null when there is no match (a Grid-only chat, after an
    // unmatch) and from older servers, where clients offer no Unmatch.
    val matchedUserId: String? = null,
    // Server-decided (P-8): the viewer is the target of a Psync couple group with both partners still in
    // it, so "Unmatch" (with this conversation's id) ends the match with BOTH partners and closes the chat
    // for everyone. Clients then show the couple copy and no combined "Unmatch and report" (reporting one
    // person stays on the message and profile report paths). False from older servers and everywhere else.
    val unmatchEndsPsyncMatch: Boolean = false,
)

/**
 * A shortcut over the ordinary partner invite, never a separate consent path: [bringPartner] is the
 * viewer's own linked partner, invited with the existing `POST .../partner-invite` (same accepts);
 * [participantPartners] names another participant's linked partner the viewer is already allowed to
 * see, so the viewer can ask that participant. The viewer can never invite someone else's partner.
 */
@Serializable
data class ConversationPartnerOffersDto(
    val bringPartner: ConversationBringPartnerDto? = null,
    val participantPartners: List<ConversationParticipantPartnerDto> = emptyList(),
)

@Serializable
data class ConversationBringPartnerDto(
    val partnerUserId: String,
    val partnerDisplayName: String,
)

@Serializable
data class ConversationParticipantPartnerDto(
    val participantUserId: String,
    val partnerDisplayName: String,
)

@Serializable
data class ConversationParticipantDto(
    val userId: String,
    val displayName: String,
    val online: Boolean = false,
    val status: String = ConversationParticipantStatus.ACTIVE,
    val invitedByUserId: String? = null,
    // The participant's public primary profile photo (same projection as their grid/profile card);
    // null when they have no approved profile photo. Never a private-album asset.
    val photoUrl: String? = null,
)

@Serializable
data class ConversationDetailDto(
    val conversation: ConversationDto,
    val messages: List<MessageDto>,
    val nextCursor: String? = null,
)

@Serializable
data class ConversationListResponseDto(
    val items: List<ConversationDto>,
    val nextCursor: String? = null,
)

@Serializable
data class MessageDto(
    val messageId: String,
    val conversationId: String,
    val senderUserId: String,
    val body: String,
    val createdAt: String,
    val status: String,
    val deliveryStatus: String,
    val deletedAt: String? = null,
    // "user" (default) or "system" (a centred notice; legacy timer notices still render). Defaulted so older
    // clients keep treating every message as a normal user message.
    val messageType: String = MessageType.USER,
    // Per-recipient media reveal (MESSAGING_SPEC). When a photo is attached, [mediaAssetId] is set;
    // [mediaUrl] is populated only for the sender or a recipient who has revealed it (otherwise the
    // client shows a locked "tap to reveal" placeholder). [mediaRevealed] reflects the viewer.
    val mediaAssetId: String? = null,
    val mediaContentType: String? = null,
    val mediaWidth: Int? = null,
    val mediaHeight: Int? = null,
    val mediaUrl: String? = null,
    // A 480 px copy of the photo for the chat bubble, set only with [mediaUrl] and only once the server made
    // it. For a recipient, [mediaUrl] is then a 1080 px copy, never the sender's original.
    val mediaThumbnailUrl: String? = null,
    val mediaRevealed: Boolean = false,
    // MC-VO: a view-once photo. It never carries a [mediaUrl], to anyone (the sender included): a recipient
    // gets the bytes once from POST /v1/messages/{id}/view-once/open. [mediaRevealed] stays false.
    val viewOnce: Boolean = false,
    // Viewer-relative: for a recipient, "I have opened it"; for the sender, "every recipient has opened it".
    val viewOnceOpened: Boolean = false,
    // MC-6: the key the viewer sent this message under ([SendMessageRequestDto.clientIdempotencyKey]). Set only on
    // the viewer's own messages, never on anyone else's, so the client can retire a "Not sent" bubble whose send
    // went through but whose answer was lost.
    val clientIdempotencyKey: String? = null,
)

@Serializable
data class PartnerChatInviteDto(
    val inviteId: String,
    val inviterUserId: String,
    val invitedPartnerUserId: String,
    val thirdPartyStatus: String,
    val partnerStatus: String,
    val createdAt: String,
)

@Serializable
data class SendMessageRequestDto(
    val body: String,
    // Optional client-generated idempotency key (<=128 chars). When set, a retried send with the
    // same key in the same conversation returns the original message instead of creating a
    // duplicate. Lets the client safely retry a send whose response was lost.
    val clientIdempotencyKey: String? = null,
)

@Serializable
data class SendTypingIndicatorRequestDto(
    val isTyping: Boolean,
)

@Serializable
data class CreateMessageMediaUploadRequestDto(
    val contentType: String,
    val byteSize: Long,
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
)

@Serializable
data class MessageMediaUploadSlotDto(
    val mediaAssetId: String,
    val uploadUrl: String,
    val uploadMethod: String,
    val uploadHeaders: Map<String, String>,
    val expiresAt: String,
)

@Serializable
data class SendMediaMessageRequestDto(
    val mediaAssetId: String,
    val body: String = "",
    val clientIdempotencyKey: String? = null,
    // MC-VO: the recipient can open it once, for 10 seconds. A view-once photo carries no caption.
    val viewOnce: Boolean = false,
)

@Serializable
data class ConversationPartnerInviteResponseDto(
    val status: String,
    val conversation: ConversationDto? = null,
)

@Serializable
data class MessageDeltaDto(
    val type: String,
    val conversationId: String,
    val occurredAt: String,
    val messageId: String? = null,
    val actorUserId: String? = null,
    val actorDisplayName: String? = null,
    val expiresAt: String? = null,
)
