package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ConfirmMetInPersonRequestDto
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.CreateMessageMediaUploadRequestDto
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MessageMediaUploadSlotDto
import com.pynapli.shared.network.dto.MetInPersonOfferDto
import com.pynapli.shared.network.dto.MetInPersonOffersDto
import com.pynapli.shared.network.dto.SendMediaMessageRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SendTypingIndicatorRequestDto
import com.pynapli.shared.network.dto.WithdrawMetInPersonRequestDto

/** MC-VO: a view-once photo's bytes, held in memory only while it is shown. */
class ViewOncePhotoBytes(
    val bytes: ByteArray,
    val contentType: String,
)

/**
 * Conversation / messaging slice of the API surface, split out of [PynapliApiClient]
 * (which composes the per-feature interfaces). Signatures are unchanged.
 */
interface ConversationApi {
    suspend fun createDirectConversation(request: CreateDirectConversationRequestDto): AppResult<ConversationDetailDto>

    suspend fun listConversations(): AppResult<ConversationListResponseDto>

    /** The inbox page after [cursor] (a previous page's `nextCursor`). */
    suspend fun listConversationsAfter(cursor: String): AppResult<ConversationListResponseDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    suspend fun getConversationDetail(
        conversationId: String,
        before: String? = null,
        limit: Int? = null,
    ): AppResult<ConversationDetailDto>

    suspend fun markConversationRead(conversationId: String): AppResult<ConversationDto>

    suspend fun sendMessage(
        conversationId: String,
        request: SendMessageRequestDto,
    ): AppResult<MessageDto>

    suspend fun sendTypingIndicator(
        conversationId: String,
        request: SendTypingIndicatorRequestDto,
    ): AppResult<Unit>

    suspend fun createMessageMediaUploadSlot(request: CreateMessageMediaUploadRequestDto): AppResult<MessageMediaUploadSlotDto>

    suspend fun sendMediaMessage(
        conversationId: String,
        request: SendMediaMessageRequestDto,
    ): AppResult<MessageDto>

    suspend fun revealMessageMedia(messageId: String): AppResult<MessageDto>

    /**
     * MC-VO: opens a view-once photo. The server answers with the bytes (never a URL) and spends the view;
     * a second call inside its short grace window gets the same bytes, later ones 410. Never logged.
     */
    suspend fun openViewOncePhoto(messageId: String): AppResult<ViewOncePhotoBytes> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    suspend fun deleteMessage(messageId: String): AppResult<MessageDto>

    suspend fun inviteLinkedPartnerToConversation(conversationId: String): AppResult<ConversationDto>

    /** [inviteId] names the invite a third party approves when several are open (null: server resolves). */
    suspend fun acceptConversationPartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationDetailDto>

    suspend fun declineConversationPartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationPartnerInviteResponseDto>

    suspend fun leaveConversation(conversationId: String): AppResult<ConversationPartnerInviteResponseDto>

    /** The caller's own "Met in person" actions here; asked for when the conversation menu opens. */
    suspend fun getMetInPersonOffers(conversationId: String): AppResult<MetInPersonOffersDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** "We've met in person" (TRUST_AND_SAFETY_SPEC): the answer is the caller's own state for that person. */
    suspend fun confirmMetInPerson(
        conversationId: String,
        request: ConfirmMetInPersonRequestDto,
    ): AppResult<MetInPersonOfferDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    suspend fun withdrawMetInPerson(
        conversationId: String,
        request: WithdrawMetInPersonRequestDto,
    ): AppResult<MetInPersonOfferDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )
}
