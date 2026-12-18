package com.pynapli.server.messaging

import java.time.Instant
import java.util.UUID

interface MessagingRepository {
    /** Newest activity first; [after] continues below the last thread of the previous page. */
    suspend fun listConversations(
        userId: UUID,
        limit: Int,
        after: ConversationPageCursor? = null,
    ): List<ConversationRecord>

    suspend fun getOrCreateDirectConversation(
        viewerUserId: UUID,
        targetUserId: UUID,
        origin: String,
        conversationIdFactory: () -> UUID = UUID::randomUUID,
    ): ConversationRecord?

    suspend fun getConversationDetail(
        userId: UUID,
        conversationId: UUID,
        limit: Int,
        before: MessagePageCursor? = null,
    ): ConversationDetailRecord?

    /**
     * MC-8: the conversation's members only, under the same rules as [getConversationDetail] (null when that would
     * be null): no last message, unread count, invites or match facts. For paths that read nothing but the members
     * (typing, a send's fan-out, the reveal and view-once guards).
     */
    suspend fun getConversationParticipants(
        userId: UUID,
        conversationId: UUID,
    ): ConversationRecord? = getConversationDetail(userId, conversationId, limit = 1)?.conversation

    /**
     * Psync couple group (P-8): get-or-create the group of the together match [userA] and [userB] belong to
     * (JdbcMessagingPsyncGroupSql). The default (test fakes) knows of no together match.
     */
    suspend fun openPsyncGroupConversation(
        userA: UUID,
        userB: UUID,
        // A viewer's lookup, not a delivery: create only while a trio MATCH effect is still undelivered.
        onlyIfDeliveryPending: Boolean = false,
    ): PsyncGroupOpening = PsyncGroupOpening.NotTogether

    /**
     * P-8: the newest together match of [userA] and [userB] has no group yet while one of its MATCH effects is
     * still undelivered (a read-only pre-check; the opener checks again under its locks). False in test fakes.
     */
    suspend fun isPsyncGroupCreationPending(
        userA: UUID,
        userB: UUID,
    ): Boolean = false

    /**
     * The live Psync couple group of the together match between [viewerUserId] and [otherUserId], when the
     * viewer is an active participant of it; null otherwise (and in test fakes).
     */
    suspend fun findPsyncGroupConversationId(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): UUID? = null

    suspend fun markConversationRead(
        userId: UUID,
        conversationId: UUID,
    ): ConversationRecord?

    suspend fun sendMessage(
        userId: UUID,
        conversationId: UUID,
        body: String,
        moderationStatus: String = "visible",
        bodyFingerprint: String? = null,
        safetyReason: String? = null,
        clientIdempotencyKey: String? = null,
        messageIdFactory: () -> UUID = UUID::randomUUID,
    ): MessageRecord?

    suspend fun deleteOwnMessage(
        userId: UUID,
        messageId: UUID,
    ): MessageRecord?

    /**
     * Creates a media message ([mediaAssetId] attached, [body] optional caption). A held first message
     * ([moderationStatus] held, RT-4 R5) is queued for review like held text. Throws MEDIA_ALREADY_SENT
     * when the asset already went out in another message.
     */
    suspend fun sendMediaMessage(
        userId: UUID,
        conversationId: UUID,
        mediaAssetId: UUID,
        contentType: String?,
        pixelWidth: Int?,
        pixelHeight: Int?,
        body: String,
        moderationStatus: String = MessageModerationStatus.VISIBLE,
        bodyFingerprint: String? = null,
        safetyReason: String? = null,
        clientIdempotencyKey: String? = null,
        messageIdFactory: () -> UUID = UUID::randomUUID,
        // MC-VO: a view-once photo (no caption; the service refuses one).
        viewOnce: Boolean = false,
    ): MessageRecord?

    /**
     * RT-4 (R5): whether [mediaAssetId] already went out in a message, other than [userId]'s own message in
     * [conversationId] (a retried send, which the send answers with the original whatever its
     * [clientIdempotencyKey]). False in test fakes by default.
     */
    suspend fun isMediaAssetAlreadySent(
        userId: UUID,
        conversationId: UUID,
        mediaAssetId: UUID,
        clientIdempotencyKey: String?,
    ): Boolean = false

    /**
     * Records [userId]'s reveal of a media message (idempotent) and returns the message loaded for
     * that viewer (mediaRevealedByViewer = true), or null when the message has no media or the
     * viewer is not an active participant.
     */
    suspend fun recordMediaReveal(
        userId: UUID,
        messageId: UUID,
    ): MessageRecord?

    /**
     * The conversation of [messageId] when [userId] is a current participant of it, so a message action
     * (reveal, delete) can check the conversation is open for them before writing. Null when unknown;
     * the default (test fakes) knows nothing, and the action then skips the check.
     */
    suspend fun findMessageConversationId(
        userId: UUID,
        messageId: UUID,
    ): UUID? = null

    /**
     * MC-VO: [userId]'s view-once photo [messageId] as they may open it, or null when it is not theirs to open:
     * not view-once, deleted, theirs (the sender), they are not an active participant who joined before it (RT-1),
     * or a disappeared legacy message. Null in test fakes by default.
     */
    suspend fun findViewOnceOpenTarget(
        userId: UUID,
        messageId: UUID,
    ): ViewOnceOpenTarget? = null

    /**
     * MC-VO: claims [userId]'s single open of [messageId] in `message_media_reveals`, under the same guards as
     * [findViewOnceOpenTarget]. A won claim that leaves every eligible recipient opened soft-deletes the asset in
     * the same transaction (MC-1's purge then removes the bytes unless an evidence hold applies).
     */
    suspend fun claimViewOnceOpen(
        userId: UUID,
        messageId: UUID,
    ): ViewOnceClaim = ViewOnceClaim.NotAvailable

    /**
     * RT-1 (red team R10): whether [userId] may still post the first user message of [conversationId]. A
     * direct Grid thread with no user message yet re-reads the recipient's "who can message me" now (the
     * open-time check, [targetAllowsConversation]), unless the pair has matched since. MC-4: an unsent message
     * counts as no message for the thread's opener only; the person it reached may still reply. True for
     * anything else, and in test fakes.
     */
    suspend fun firstMessageStillAllowed(
        userId: UUID,
        conversationId: UUID,
    ): Boolean = true

    suspend fun hasSentMessageInConversation(
        userId: UUID,
        conversationId: UUID,
    ): Boolean

    suspend fun countRecentMessagesByFingerprint(
        userId: UUID,
        bodyFingerprint: String,
        since: Instant,
    ): Int

    suspend fun getActiveLinkedPartnerUserId(userId: UUID): UUID?

    suspend fun inviteLinkedPartner(
        inviterUserId: UUID,
        conversationId: UUID,
        partnerUserId: UUID,
    ): PartnerInviteResult

    /** [inviteId] names the invite a third party approves; null resolves it from who is acting. */
    suspend fun acceptPartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID? = null,
    ): ConversationDetailRecord?

    suspend fun declinePartnerInvite(
        userId: UUID,
        conversationId: UUID,
        inviteId: UUID? = null,
    ): Boolean

    suspend fun leaveConversation(
        userId: UUID,
        conversationId: UUID,
    ): Boolean

    /**
     * The viewer's "Bring your partner" offer on [conversation] (JdbcMessagingPartnerOfferSql), or
     * null when there is nothing to offer. Read-only: acting on it is the ordinary partner invite.
     */
    suspend fun loadPartnerOffers(
        viewerUserId: UUID,
        conversation: ConversationRecord,
    ): ConversationPartnerOffersRecord? = null

    /** Whether the viewer's own partner is in this thread's 24-hour invite cooldown (after a decline). */
    suspend fun isOwnPartnerInviteCoolingDown(
        viewerUserId: UUID,
        conversationId: UUID,
    ): Boolean = false
}

/**
 * MC-VO: a view-once photo [messageId] the viewer may open. [openedAt] is their ledger row's time (null = not
 * opened yet); [withinGrace] is true while that row is under 30 s old (database clock). [assetUnavailable]: the
 * asset is soft-deleted or purged, which refuses a first open; a grace re-serve only needs unpurged bytes
 * ([assetPurged]).
 */
data class ViewOnceOpenTarget(
    val messageId: UUID,
    val conversationId: UUID,
    val senderUserId: UUID,
    val mediaAssetId: UUID,
    val openedAt: Instant?,
    val withinGrace: Boolean,
    val assetUnavailable: Boolean,
    val assetPurged: Boolean,
)

/** MC-VO: the outcome of a view-once open claim. */
enum class ViewOnceClaim {
    /** This call recorded the open. */
    Won,

    /** Already opened by this viewer under 30 s ago (a lost response): the same bytes may be served again. */
    WithinGrace,

    /** Already opened by this viewer earlier: the photo is spent for them. */
    Spent,

    /** Not theirs to open (any guard failed). */
    NotAvailable,
}

data class ConversationRecord(
    val conversationId: UUID,
    val kind: String,
    val origin: String,
    val participants: List<ConversationParticipantRecord>,
    val lastMessage: MessageRecord?,
    val unreadCount: Int = 0,
    val updatedAt: Instant,
    // The single open invite older clients read (see primaryFor in JdbcMessagingConversationLookupSql).
    val partnerInvite: PartnerChatInviteRecord? = null,
    // Every open invite the viewer is party to, newest first (several can be open at once).
    val partnerInvites: List<PartnerChatInviteRecord> = emptyList(),
    // The viewer's new-matches rail: a matched pair's conversation the viewer has not acted on yet
    // (JdbcMessagingMatchRailSql). Per viewer.
    val newMatch: Boolean = false,
    // The viewer's "Bring your partner" offer; set on the read mark (POST .../read) only.
    val partnerOffers: ConversationPartnerOffersRecord? = null,
    // The viewer's own partner is in this thread's invite cooldown; read mark only (null elsewhere).
    val ownPartnerInviteCoolingDown: Boolean? = null,
    // The viewer's match counterpart in this direct conversation, if the pair has a match (S2-1).
    val matchedUserId: UUID? = null,
    // P-8: the viewer is the target of a Psync couple group with both partners still in it, so Unmatch here
    // ends both matches (JdbcMessagingPsyncGroupSql.loadPsyncGroupUnmatchTargets).
    val unmatchEndsPsyncMatch: Boolean = false,
    // MC-4 (M1): the read mark moved the viewer's last_read_at. False on a repeat mark, which publishes nothing.
    val readMarkMoved: Boolean = true,
)

data class ConversationPartnerOffersRecord(
    // The viewer's own linked partner, whom the viewer may invite through the existing invite.
    val bringPartner: BringPartnerOfferRecord?,
    // Other participants' linked partners the viewer is allowed to see (named only, not invitable).
    val participantPartners: List<ParticipantPartnerOfferRecord>,
)

data class BringPartnerOfferRecord(
    val partnerUserId: UUID,
    val partnerDisplayName: String,
)

data class ParticipantPartnerOfferRecord(
    val participantUserId: UUID,
    val partnerDisplayName: String,
)

data class ConversationParticipantRecord(
    val userId: UUID,
    val displayName: String,
    val online: Boolean = false,
    val status: String = "active",
    val invitedByUserId: UUID? = null,
    // Public primary profile-photo asset (resolved to a URL in the DTO mapper); null when none.
    val profilePhotoMediaAssetId: UUID? = null,
)

data class ConversationDetailRecord(
    val conversation: ConversationRecord,
    val messages: List<MessageRecord>,
    val nextCursor: MessagePageCursor? = null,
)

data class MessagePageRecord(
    val messages: List<MessageRecord>,
    val nextCursor: MessagePageCursor?,
)

/** Position in the inbox: the last thread shown (its activity time, then id to break ties). */
data class ConversationPageCursor(
    val updatedAt: Instant,
    val conversationId: UUID,
)

data class MessagePageCursor(
    val createdAt: Instant,
    val messageId: UUID,
)

data class MessageRecord(
    val messageId: UUID,
    val conversationId: UUID,
    val senderUserId: UUID,
    val body: String,
    val createdAt: Instant,
    val status: String,
    val deliveryStatus: String,
    val deletedAt: Instant? = null,
    val messageType: String = "user",
    // Per-recipient media reveal: a chat photo attached to this message.
    val mediaAssetId: UUID? = null,
    val mediaContentType: String? = null,
    val mediaWidth: Int? = null,
    val mediaHeight: Int? = null,
    // Whether the viewer the record was loaded for has revealed the media (sender counts as revealed).
    val mediaRevealedByViewer: Boolean = false,
    // MC-VO: a view-once photo (never a URL, to anyone), and whether every eligible recipient has opened it
    // (at least one did, and none is outstanding). The mapper shows the latter to the sender only.
    val viewOnce: Boolean = false,
    val viewOnceAllOpened: Boolean = false,
    // Slice 3: the photo's private renditions (480 px, 1080 px) exist. A recipient then gets the copies, never the
    // sender's original. Only the read queries load it; a record built elsewhere (send, replay) reads as false.
    val mediaRenditionsReady: Boolean = false,
    // RT-4 review: a send answered with an earlier message (an idempotency-key replay, or the sender's own
    // keyless retry of a chat photo). The original send already published whatever it was allowed to, so
    // the service publishes nothing for a replay: no delta, no push, no act toward the recipient.
    val replayed: Boolean = false,
    // MC-6: the key the sender's client sent it under, if any. The mapper echoes it to the sender only.
    val clientIdempotencyKey: String? = null,
)

data class PartnerChatInviteRecord(
    val inviteId: UUID,
    val threadId: UUID,
    val inviterUserId: UUID,
    val invitedPartnerUserId: UUID,
    val thirdPartyStatus: String,
    val partnerStatus: String,
    val createdAt: Instant,
)

sealed class PartnerInviteResult {
    data class Invited(
        val conversation: ConversationRecord,
    ) : PartnerInviteResult()

    data object ConversationNotFound : PartnerInviteResult()

    data object AlreadyInConversation : PartnerInviteResult()

    data object AlreadyInvited : PartnerInviteResult()

    data object CooldownActive : PartnerInviteResult()

    /** SEC-7 review: the link to the partner ended before the invite could be written. */
    data object NoLinkedPartner : PartnerInviteResult()
}
