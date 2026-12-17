package com.pynapli.app.conversation

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.MessageDto

internal fun ConversationDetailDto.withAppendedMessage(message: MessageDto): ConversationDetailDto =
    copy(
        conversation =
            conversation.copy(
                lastMessage = message,
                unreadCount = 0,
                updatedAt = message.createdAt,
            ),
        // Idempotent: a refetch can deliver the sent message before the send call returns. A
        // duplicate id would show the bubble twice and crash the keyed thread list.
        messages =
            if (messages.any { existing -> existing.messageId == message.messageId }) {
                messages.map { existing -> if (existing.messageId == message.messageId) message else existing }
            } else {
                messages + message
            },
    )

internal fun ConversationDetailDto.withUpdatedMessage(message: MessageDto): ConversationDetailDto =
    copy(
        conversation =
            conversation.copy(
                lastMessage =
                    if (conversation.lastMessage?.messageId == message.messageId) {
                        message
                    } else {
                        conversation.lastMessage
                    },
            ),
        messages =
            messages.map { existing ->
                if (existing.messageId == message.messageId) message else existing
            },
    )

internal suspend fun ConversationDetailDto.withReadConversation(
    repository: ConversationRepository,
    onRead: (conversationId: String) -> Unit = {},
): ConversationDetailDto =
    when (val readResult = repository.markConversationRead(conversation.conversationId)) {
        is AppResult.Success -> {
            onRead(conversation.conversationId)
            copy(conversation = readResult.value)
        }
        is AppResult.Failure -> this
    }

internal fun ConversationDetailDto.withPrependedPage(page: ConversationDetailDto): ConversationDetailDto =
    copy(
        // An older page is a plain detail read; the offer and cooldown come with the read mark, so keep them.
        conversation =
            page.conversation.copy(
                partnerOffers = page.conversation.partnerOffers ?: conversation.partnerOffers,
                ownPartnerInviteCoolingDown =
                    page.conversation.ownPartnerInviteCoolingDown ?: conversation.ownPartnerInviteCoolingDown,
            ),
        messages = mergeMessages(page.messages + messages),
        nextCursor = page.nextCursor,
    )

/**
 * A refetch merged over the open thread. [keepReadMarkExtras]: this refetch had no read mark (MC-4, M1), so the offer
 * and cooldown only the read mark carries stay from [existing] instead of vanishing.
 *
 * MC-5 (M26): when the fresh newest page shares no message with the thread on screen and has older pages behind it,
 * more than a page arrived meanwhile (a long absence). Merging would keep the old cursor and the messages in between
 * would never load, so the fresh page and its cursor replace the thread; scrolling up loads the rest.
 */
internal fun ConversationDetailDto.withMergedMessagesFrom(
    existing: ConversationDetailDto,
    keepReadMarkExtras: Boolean = false,
): ConversationDetailDto {
    val gap = leavesAGapAfter(existing)
    return copy(
        conversation = mergedConversation(existing, keepReadMarkExtras),
        messages = mergeMessages(if (gap) messages else existing.messages + messages),
        nextCursor = if (gap) nextCursor else existing.nextCursor ?: nextCursor,
    )
}

/** This fresh newest page has older messages behind it and none in common with [existing] (MC-5, M26). */
private fun ConversationDetailDto.leavesAGapAfter(existing: ConversationDetailDto): Boolean {
    if (nextCursor == null || messages.isEmpty() || existing.messages.isEmpty()) return false
    val existingIds = existing.messages.mapTo(HashSet()) { message -> message.messageId }
    return messages.none { message -> message.messageId in existingIds }
}

private fun ConversationDetailDto.mergedConversation(
    existing: ConversationDetailDto,
    keepReadMarkExtras: Boolean,
): ConversationDto =
    if (keepReadMarkExtras) {
        conversation.copy(
            partnerOffers = conversation.partnerOffers ?: existing.conversation.partnerOffers,
            ownPartnerInviteCoolingDown =
                conversation.ownPartnerInviteCoolingDown ?: existing.conversation.ownPartnerInviteCoolingDown,
        )
    } else {
        conversation
    }

private fun mergeMessages(messages: List<MessageDto>): List<MessageDto> =
    messages
        .associateBy { message -> message.messageId }
        .values
        .sortedWith(compareBy<MessageDto> { message -> message.createdAt }.thenBy { message -> message.messageId })
