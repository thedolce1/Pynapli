package com.pynapli.app.conversation

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ConversationDetailDto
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
 */
internal fun ConversationDetailDto.withMergedMessagesFrom(
    existing: ConversationDetailDto,
    keepReadMarkExtras: Boolean = false,
): ConversationDetailDto =
    copy(
        conversation =
            if (keepReadMarkExtras) {
                conversation.copy(
                    partnerOffers = conversation.partnerOffers ?: existing.conversation.partnerOffers,
                    ownPartnerInviteCoolingDown =
                        conversation.ownPartnerInviteCoolingDown ?: existing.conversation.ownPartnerInviteCoolingDown,
                )
            } else {
                conversation
            },
        messages = mergeMessages(existing.messages + messages),
        nextCursor = existing.nextCursor ?: nextCursor,
    )

private fun mergeMessages(messages: List<MessageDto>): List<MessageDto> =
    messages
        .associateBy { message -> message.messageId }
        .values
        .sortedWith(compareBy<MessageDto> { message -> message.createdAt }.thenBy { message -> message.messageId })
