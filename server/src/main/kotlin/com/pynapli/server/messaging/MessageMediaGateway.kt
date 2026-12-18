package com.pynapli.server.messaging

import com.pynapli.shared.network.dto.CreateMessageMediaUploadRequestDto
import com.pynapli.shared.network.dto.MessageMediaUploadSlotDto
import java.util.UUID

/**
 * Narrow seam the messaging domain uses for chat photo media, so [MessagingService] stays
 * decoupled from the full media stack. The media module supplies the implementation
 * ([com.pynapli.server.media.MediaServiceMessageMediaGateway]); messaging never touches storage
 * signing, asset rows, or the moderation scanner directly.
 */
interface MessageMediaGateway {
    /** Opens an image-only upload slot for a one-off chat photo (not an album asset). */
    suspend fun createUploadSlot(
        ownerUserId: UUID,
        request: CreateMessageMediaUploadRequestDto,
    ): MessageMediaUploadSlotDto

    /**
     * Validates [mediaAssetId] is the sender's freshly uploaded chat photo, runs moderation, and
     * marks it ready/approved (or rejected). Returns its presentation facts, or null when the asset
     * is missing, not owned, the wrong kind, or rejected — in which case the send must be refused.
     */
    suspend fun prepareOutboundMedia(
        senderUserId: UUID,
        mediaAssetId: UUID,
    ): PreparedMessageMedia?

    /** Short-lived/local content URL for a message photo the caller is allowed to see. Never for a view-once photo. */
    fun contentUrl(mediaAssetId: UUID): String?

    /**
     * Slice 3: the 1080 px copy of a chat photo whose private renditions are ready, for a recipient the caller
     * already allowed to see it (never the sender's original). Never for a view-once photo. Null without a route.
     */
    fun privateViewUrl(mediaAssetId: UUID): String? = null

    /** Slice 3: the 480 px copy for the chat bubble; same rules as [privateViewUrl]. */
    fun privateThumbnailUrl(mediaAssetId: UUID): String? = null

    /**
     * MC-VO: the stored bytes of a sent chat photo, read server-side for the view-once open route (no URL is
     * ever signed for it). The caller has already authorised the read. Null when the bytes are gone or there is
     * no object store (and in test fakes by default). Never logs the bytes or a URL.
     */
    suspend fun readBytes(mediaAssetId: UUID): MessageMediaBytes? = null
}

/** MC-VO: a view-once photo's bytes and stored content type (image/jpeg or image/png). */
class MessageMediaBytes(
    val bytes: ByteArray,
    val contentType: String,
)

data class PreparedMessageMedia(
    val contentType: String,
    val pixelWidth: Int?,
    val pixelHeight: Int?,
)
