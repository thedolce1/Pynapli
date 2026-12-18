package com.pynapli.server.messaging

import com.pynapli.shared.network.dto.ConversationBringPartnerDto
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantPartnerDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.ConversationPartnerOffersDto
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.PartnerChatInviteDto
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

internal class MessagingDtoMapper(
    private val featureAccess: MessagingFeatureAccess,
    private val messageMediaGateway: MessageMediaGateway? = null,
    // "Hide from people you know": people hiding from the viewer are left out of what the viewer is
    // shown of a conversation (participants, partner invites). Fan-out keeps using the full record.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // Participant avatars (public profile photos, 46 dp at most): the Grid thumbnail when ready. Null
    // (tests) keeps the original from the gateway, as before.
    private val mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
) {
    suspend fun toDto(
        detail: ConversationDetailRecord,
        viewerUserId: UUID,
    ): ConversationDetailDto {
        val readReceiptCache = mutableMapOf<UUID, Boolean>()
        val rules = contactBlockVisibility?.rulesFor(viewerUserId) ?: NO_RULES
        val hidden = rules.hidden
        val shown = detail.conversation.withoutHiddenPeople(hidden)
        val avatars = avatarsFor(listOf(shown))
        return ConversationDetailDto(
            conversation = toVisibleDto(record = detail.conversation, shown = shown, viewerUserId = viewerUserId, readReceiptCache = readReceiptCache, rules = rules, avatars = avatars),
            messages =
                detail.messages.map { message ->
                    toDto(
                        record = message.withoutHiddenSender(rules),
                        viewerUserId = viewerUserId,
                        // Read receipts count only the people this viewer can see.
                        conversation = shown,
                        readReceiptCache = readReceiptCache,
                    )
                },
            nextCursor = detail.nextCursor?.toToken(),
        )
    }

    suspend fun toDto(
        record: ConversationRecord,
        viewerUserId: UUID,
        readReceiptCache: MutableMap<UUID, Boolean> = mutableMapOf(),
    ): ConversationDto = toDtos(listOf(record), viewerUserId, readReceiptCache).single()

    /** MC-8 (M18): an inbox page; the viewer's hide rules are read once for the whole page, not once per row. */
    suspend fun toDtos(
        records: List<ConversationRecord>,
        viewerUserId: UUID,
        readReceiptCache: MutableMap<UUID, Boolean> = mutableMapOf(),
    ): List<ConversationDto> {
        if (records.isEmpty()) return emptyList()
        val rules = contactBlockVisibility?.rulesFor(viewerUserId) ?: NO_RULES
        val shown = records.map { it.withoutHiddenPeople(rules.hidden) }
        val avatars = avatarsFor(shown)
        return records.mapIndexed { index, record ->
            toVisibleDto(record = record, shown = shown[index], viewerUserId = viewerUserId, readReceiptCache = readReceiptCache, rules = rules, avatars = avatars)
        }
    }

    /** One readiness lookup for every shown participant's avatar on the page; null without a resolver. */
    private suspend fun avatarsFor(shown: List<ConversationRecord>): com.pynapli.server.media.MediaImageSet? = mediaImages?.forAssets(shown.flatMap { record -> record.participants.map { it.profilePhotoMediaAssetId } })

    /**
     * A system notice (a legacy timer change) by someone hiding from the viewer is shown to them with no
     * sender: the change is a property of the conversation everyone in it sees, so it is explained,
     * attributed to nobody; the same for one they wrote before a release (a tombstone). Every other
     * message from such a person never reaches this point (SQL).
     */
    private fun MessageRecord.withoutHiddenSender(rules: com.pynapli.server.contactblocks.ContactBlockViewerRules): MessageRecord = if (rules.hidesAct(senderUserId, createdAt)) copy(senderUserId = SYSTEM_SENDER) else this

    private suspend fun toVisibleDto(
        record: ConversationRecord,
        shown: ConversationRecord,
        viewerUserId: UUID,
        readReceiptCache: MutableMap<UUID, Boolean>,
        rules: com.pynapli.server.contactblocks.ContactBlockViewerRules,
        avatars: com.pynapli.server.media.MediaImageSet?,
    ): ConversationDto =
        ConversationDto(
            conversationId = record.conversationId.toString(),
            kind = record.kind,
            origin = record.origin,
            participants = shown.participants.map { it.toDto(avatars) },
            lastMessage =
                record.lastMessage?.let { message ->
                    toDto(
                        record = message.withoutHiddenSender(rules),
                        viewerUserId = viewerUserId,
                        conversation = shown,
                        readReceiptCache = readReceiptCache,
                    )
                },
            unreadCount = record.unreadCount,
            updatedAt = record.updatedAt.toString(),
            partnerInvite = shown.partnerInvite?.toDto(),
            partnerInvites = shown.partnerInvites.map { it.toDto() },
            newMatch = record.newMatch,
            matchedUserId = record.matchedUserId?.toString(),
            unmatchEndsPsyncMatch = record.unmatchEndsPsyncMatch,
            ownPartnerInviteCoolingDown = record.ownPartnerInviteCoolingDown,
            partnerOffers =
                record.partnerOffers?.let { offers ->
                    ConversationPartnerOffersDto(
                        bringPartner =
                            offers.bringPartner?.let {
                                ConversationBringPartnerDto(
                                    partnerUserId = it.partnerUserId.toString(),
                                    partnerDisplayName = it.partnerDisplayName,
                                )
                            },
                        participantPartners =
                            offers.participantPartners.map {
                                ConversationParticipantPartnerDto(
                                    participantUserId = it.participantUserId.toString(),
                                    partnerDisplayName = it.partnerDisplayName,
                                )
                            },
                    )
                },
        )

    suspend fun toDto(
        record: MessageRecord,
        viewerUserId: UUID,
        conversation: ConversationRecord?,
        readReceiptCache: MutableMap<UUID, Boolean> = mutableMapOf(),
    ): MessageDto {
        // MC-1 (M2): a message deleted for everyone carries no photo to anyone, the sender included: no asset id,
        // no URL, so a client that revealed it before the delete can't fetch it again.
        val mediaAssetId = record.mediaAssetId?.takeIf { record.deletedAt == null }
        // MC-VO: a view-once photo never carries a URL, to anyone, the sender included (checked before the
        // reveal rule: an open writes the same ledger row a reveal does). Its bytes come only from the open route.
        val viewOnce = record.viewOnce && mediaAssetId != null
        val isSender = record.senderUserId == viewerUserId
        // The sender always sees their own photo; recipients only after a consent-tap reveal.
        val revealed = !viewOnce && (record.mediaRevealedByViewer || isSender)
        // Slice 3: once the private renditions exist, the original is the sender's only; a recipient gets the 1080 px
        // copy (and, like the sender, the 480 px copy for the bubble). Until then the original, as before.
        val shownAssetId = mediaAssetId?.takeIf { revealed }
        val renditions = shownAssetId != null && record.mediaRenditionsReady
        return MessageDto(
            messageId = record.messageId.toString(),
            conversationId = record.conversationId.toString(),
            senderUserId = record.senderUserId.toString(),
            body = record.body,
            createdAt = record.createdAt.toString(),
            status = record.status,
            deliveryStatus =
                record.deliveryStatus.visibleDeliveryStatus(
                    viewerUserId = viewerUserId,
                    senderUserId = record.senderUserId,
                    conversation = conversation,
                    readReceiptCache = readReceiptCache,
                ),
            deletedAt = record.deletedAt?.toString(),
            messageType = record.messageType,
            mediaAssetId = mediaAssetId?.toString(),
            mediaContentType = record.mediaContentType?.takeIf { mediaAssetId != null },
            mediaWidth = record.mediaWidth?.takeIf { mediaAssetId != null },
            mediaHeight = record.mediaHeight?.takeIf { mediaAssetId != null },
            mediaRevealed = revealed,
            mediaUrl =
                shownAssetId?.let {
                    if (renditions && !isSender) messageMediaGateway?.privateViewUrl(it) else messageMediaGateway?.contentUrl(it)
                },
            mediaThumbnailUrl = shownAssetId?.takeIf { renditions }?.let { messageMediaGateway?.privateThumbnailUrl(it) },
            viewOnce = viewOnce,
            // Viewer-relative: the sender sees "every recipient opened"; a recipient sees their own open.
            viewOnceOpened = viewOnce && (if (isSender) record.viewOnceAllOpened else record.mediaRevealedByViewer),
            // MC-6: the sender's own key only, so their client can match a send whose answer was lost; never anyone else's.
            clientIdempotencyKey = record.clientIdempotencyKey?.takeIf { isSender },
        )
    }

    suspend fun toDto(
        record: MessageRecord,
        viewerUserId: UUID,
    ): MessageDto = toDto(record = record, viewerUserId = viewerUserId, conversation = null)

    private fun ConversationParticipantRecord.toDto(avatars: com.pynapli.server.media.MediaImageSet?): ConversationParticipantDto =
        ConversationParticipantDto(
            userId = userId.toString(),
            displayName = displayName,
            online = online,
            status = status,
            invitedByUserId = invitedByUserId?.toString(),
            // The participant's already-public profile photo (the conversation query's profile-album
            // projection), so no per-recipient reveal gate. Never a chat photo.
            photoUrl =
                if (avatars != null) {
                    avatars.tile(profilePhotoMediaAssetId)?.url
                } else {
                    profilePhotoMediaAssetId?.let { messageMediaGateway?.contentUrl(it) }
                },
        )

    private suspend fun String.visibleDeliveryStatus(
        viewerUserId: UUID,
        senderUserId: UUID,
        conversation: ConversationRecord?,
        readReceiptCache: MutableMap<UUID, Boolean>,
    ): String {
        if (this != DELIVERY_READ || senderUserId != viewerUserId) return this
        val activeRecipients =
            conversation
                ?.participants
                .orEmpty()
                .filter { participant ->
                    participant.userId != senderUserId &&
                        participant.status == ConversationParticipantStatus.ACTIVE
                }
        if (activeRecipients.isEmpty()) return DELIVERY_SENT
        if (!featureAccess.readReceiptsAllowed(viewerUserId, readReceiptCache)) return DELIVERY_SENT
        val allRecipientsAllowReceipts =
            activeRecipients.all { participant ->
                featureAccess.readReceiptsAllowed(participant.userId, readReceiptCache)
            }
        return if (allRecipientsAllowReceipts) DELIVERY_READ else DELIVERY_SENT
    }

    private fun PartnerChatInviteRecord.toDto(): PartnerChatInviteDto =
        PartnerChatInviteDto(
            inviteId = inviteId.toString(),
            inviterUserId = inviterUserId.toString(),
            invitedPartnerUserId = invitedPartnerUserId.toString(),
            thirdPartyStatus = thirdPartyStatus,
            partnerStatus = partnerStatus,
            createdAt = createdAt.toString(),
        )

    private fun MessagePageCursor.toToken(): String {
        val raw = "$createdAt|$messageId"
        return Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
    }

    private companion object {
        private const val DELIVERY_READ = "read"
        private const val DELIVERY_SENT = "sent"

        /** The nil id: "nobody", for a system notice whose author hides from the viewer. */
        private val SYSTEM_SENDER = UUID(0L, 0L)

        private val NO_RULES =
            com.pynapli.server.contactblocks
                .ContactBlockViewerRules(emptySet(), emptyMap())
    }
}
