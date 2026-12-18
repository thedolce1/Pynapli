package com.pynapli.app.conversation

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.ViewOncePhotoBytes
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MetInPersonOfferDto

/** MC-VO: the answer to opening a view-once photo. */
sealed interface ViewOnceOpenResult {
    /** The bytes, shown once for a few seconds; the view is already spent on the server. */
    class Opened(
        val photo: ViewOncePhotoBytes,
    ) : ViewOnceOpenResult

    /** The viewer opened it before (server 410): the bubble reads "Opened". */
    data object AlreadyOpened : ViewOnceOpenResult

    /** Gone, never theirs, or the chat is closed for them (server 404). */
    data object Unavailable : ViewOnceOpenResult

    data class Failed(
        val message: String,
    ) : ViewOnceOpenResult
}

interface ConversationRepository {
    suspend fun createDirectConversation(
        targetUserId: String,
        origin: String = "grid",
    ): AppResult<ConversationDetailDto>

    suspend fun getConversationDetail(
        conversationId: String,
        before: String? = null,
    ): AppResult<ConversationDetailDto>

    suspend fun markConversationRead(conversationId: String): AppResult<ConversationDto>

    suspend fun sendMessage(
        conversationId: String,
        body: String,
        clientIdempotencyKey: String? = null,
    ): AppResult<MessageDto>

    suspend fun sendTypingIndicator(
        conversationId: String,
        isTyping: Boolean,
    ): AppResult<Unit>

    /** Uploads a chat photo and sends it as a media message in one call; [viewOnce] makes it a view-once photo (MC-VO). */
    suspend fun sendPhoto(
        conversationId: String,
        contentType: String,
        byteSize: Long,
        pixelWidth: Int?,
        pixelHeight: Int?,
        bytes: ByteArray,
        viewOnce: Boolean = false,
        // MC-6 (M31): one key per picked photo; a retried send whose answer was lost returns the first message.
        clientIdempotencyKey: String? = null,
    ): AppResult<MessageDto>

    suspend fun revealMedia(messageId: String): AppResult<MessageDto>

    /** MC-VO: opens a view-once photo (bytes only, never a URL). Default for test fakes: unavailable. */
    suspend fun openViewOncePhoto(messageId: String): ViewOnceOpenResult = ViewOnceOpenResult.Unavailable

    suspend fun deleteMessage(messageId: String): AppResult<MessageDto>

    suspend fun inviteLinkedPartner(conversationId: String): AppResult<ConversationDto>

    suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationDetailDto>

    suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String? = null,
    ): AppResult<ConversationPartnerInviteResponseDto>

    suspend fun leaveConversation(conversationId: String): AppResult<ConversationPartnerInviteResponseDto>

    /**
     * Unmatch [targetUserId] (S2-1): silent, mutual, idempotent. [conversationId] is the open conversation (P-8:
     * in a Psync couple group the target ends both partners' matches). Default for test fakes.
     */
    suspend fun unmatch(
        targetUserId: String,
        conversationId: String? = null,
    ): AppResult<Unit> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** MC-2 (M7): blocks the other person in a 1:1 chat (from its overflow menu). Default for test fakes. */
    suspend fun blockUser(targetUserId: String): AppResult<Unit> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** Reports the person (a profile report; "Unmatch and report", S2-1). Reports never need a match. */
    suspend fun reportProfile(
        reportedUserId: String,
        category: String,
    ): AppResult<Unit> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** Reports one message; the server keeps its text for moderators. */
    suspend fun reportMessage(
        reportedUserId: String,
        messageId: String,
        category: String,
    ): AppResult<Unit> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** The viewer's own "Met in person" actions in this conversation (asked for when the menu opens). */
    suspend fun metInPersonOffers(conversationId: String): AppResult<List<MetInPersonOfferDto>> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    /** "We've met in person": the server answers with the viewer's own state for that person. */
    suspend fun confirmMetInPerson(
        conversationId: String,
        subjectUserId: String,
        includePartner: Boolean,
    ): AppResult<MetInPersonOfferDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )

    suspend fun withdrawMetInPerson(
        conversationId: String,
        subjectUserId: String,
    ): AppResult<MetInPersonOfferDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "NOT_SUPPORTED", message = "Not available."),
        )
}
