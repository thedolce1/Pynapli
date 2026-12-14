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
import com.pynapli.shared.network.dto.MetInPersonConfirmationRequestDto
import com.pynapli.shared.network.dto.MetInPersonOfferDto
import com.pynapli.shared.network.dto.MetInPersonOffersDto
import com.pynapli.shared.network.dto.MetInPersonOffersRequestDto
import com.pynapli.shared.network.dto.SendMediaMessageRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SendTypingIndicatorRequestDto
import com.pynapli.shared.network.dto.WithdrawMetInPersonRequestDto
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType

/** Ktor implementation of [ConversationApi], composed into `KtorPynapliApiClient` via delegation. */
internal class KtorConversationApi(
    private val support: KtorApiSupport,
) : ConversationApi {
    override suspend fun createDirectConversation(
        request: CreateDirectConversationRequestDto,
    ): AppResult<ConversationDetailDto> = support.authSend(HttpMethod.Post, "/v1/messages/threads", request)

    override suspend fun listConversations(): AppResult<ConversationListResponseDto> = support.authGet("/v1/messages/threads")

    override suspend fun listConversationsAfter(cursor: String): AppResult<ConversationListResponseDto> = support.authGet("/v1/messages/threads") { parameter("cursor", cursor) }

    override suspend fun getConversationDetail(
        conversationId: String,
        before: String?,
        limit: Int?,
    ): AppResult<ConversationDetailDto> =
        support.authGet("/v1/messages/threads/$conversationId") {
            before?.let { parameter("before", it) }
            limit?.let { parameter("limit", it) }
        }

    override suspend fun markConversationRead(conversationId: String): AppResult<ConversationDto> = support.authPost("/v1/messages/threads/$conversationId/read")

    // "Met in person": nothing identifying in the path (request logs record paths); all of it in the body.
    override suspend fun getMetInPersonOffers(conversationId: String): AppResult<MetInPersonOffersDto> = support.authSend(HttpMethod.Post, "/v1/met-in-person/offers", MetInPersonOffersRequestDto(threadId = conversationId))

    override suspend fun confirmMetInPerson(
        conversationId: String,
        request: ConfirmMetInPersonRequestDto,
    ): AppResult<MetInPersonOfferDto> =
        support.authSend(
            HttpMethod.Post,
            "/v1/met-in-person/confirmations",
            MetInPersonConfirmationRequestDto(
                threadId = conversationId,
                subjectUserId = request.subjectUserId,
                includePartner = request.includePartner,
                action = MetInPersonConfirmationRequestDto.ACTION_CONFIRM,
            ),
        )

    override suspend fun withdrawMetInPerson(
        conversationId: String,
        request: WithdrawMetInPersonRequestDto,
    ): AppResult<MetInPersonOfferDto> =
        support.authSend(
            HttpMethod.Post,
            "/v1/met-in-person/confirmations",
            MetInPersonConfirmationRequestDto(
                threadId = conversationId,
                subjectUserId = request.subjectUserId,
                action = MetInPersonConfirmationRequestDto.ACTION_WITHDRAW,
            ),
        )

    override suspend fun sendMessage(
        conversationId: String,
        request: SendMessageRequestDto,
    ): AppResult<MessageDto> = support.authSend(HttpMethod.Post, "/v1/messages/threads/$conversationId/messages", request)

    override suspend fun sendTypingIndicator(
        conversationId: String,
        request: SendTypingIndicatorRequestDto,
    ): AppResult<Unit> =
        support.authenticated { token ->
            val response =
                support.httpClient.post(support.endpoint("/v1/messages/threads/$conversationId/typing")) {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(request)
                }
            if (response.status.value in 200..299) {
                AppResult.Success(Unit)
            } else {
                response.toAppResult<Unit>(support.json)
            }
        }

    override suspend fun createMessageMediaUploadSlot(
        request: CreateMessageMediaUploadRequestDto,
    ): AppResult<MessageMediaUploadSlotDto> = support.authSend(HttpMethod.Post, "/v1/messages/media/uploads", request)

    override suspend fun sendMediaMessage(
        conversationId: String,
        request: SendMediaMessageRequestDto,
    ): AppResult<MessageDto> = support.authSend(HttpMethod.Post, "/v1/messages/threads/$conversationId/media", request)

    override suspend fun revealMessageMedia(messageId: String): AppResult<MessageDto> = support.authPost("/v1/messages/$messageId/reveal")

    // MC-VO: the bytes come back in the body of a no-store POST; no URL ever exists, nothing is cached or logged.
    override suspend fun openViewOncePhoto(messageId: String): AppResult<ViewOncePhotoBytes> =
        support.authenticated { token ->
            val response =
                support.httpClient.post(support.endpoint("/v1/messages/$messageId/view-once/open")) {
                    bearerAuth(token)
                }
            if (response.status.value in 200..299) {
                val type = response.contentType()?.withoutParameters()?.toString() ?: "image/jpeg"
                AppResult.Success(ViewOncePhotoBytes(bytes = response.body<ByteArray>(), contentType = type))
            } else {
                response.toAppResult<ViewOncePhotoBytes>(support.json)
            }
        }

    override suspend fun deleteMessage(messageId: String): AppResult<MessageDto> = support.authPost("/v1/messages/$messageId/delete")

    override suspend fun inviteLinkedPartnerToConversation(conversationId: String): AppResult<ConversationDto> = support.authPost("/v1/messages/threads/$conversationId/partner-invite")

    override suspend fun acceptConversationPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> =
        support.authPost("/v1/messages/threads/$conversationId/partner-invite/accept") {
            inviteId?.let { parameter("inviteId", it) }
        }

    override suspend fun declineConversationPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> =
        support.authPost("/v1/messages/threads/$conversationId/partner-invite/decline") {
            inviteId?.let { parameter("inviteId", it) }
        }

    override suspend fun leaveConversation(conversationId: String): AppResult<ConversationPartnerInviteResponseDto> = support.authPost("/v1/messages/threads/$conversationId/leave")
}
