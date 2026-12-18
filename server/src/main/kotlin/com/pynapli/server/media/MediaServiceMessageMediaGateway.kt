package com.pynapli.server.media

import com.pynapli.server.messaging.MessageMediaBytes
import com.pynapli.server.messaging.MessageMediaGateway
import com.pynapli.server.messaging.PreparedMessageMedia
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.shared.network.dto.CreateMessageMediaUploadRequestDto
import com.pynapli.shared.network.dto.MEDIA_IMAGE_MAX_BYTES
import com.pynapli.shared.network.dto.MessageMediaUploadSlotDto
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Media-module implementation of the messaging [MessageMediaGateway]. Chat photos are one-off
 * image assets tagged `intended_album_kind='message'` — never added to an album, so sending a
 * photo never grants album access (MESSAGING_SPEC). Reuses the album media's signer, asset rows,
 * moderation scanner, and URL resolver.
 */
class MediaServiceMessageMediaGateway(
    private val repository: MediaRepository,
    private val uploadSigner: MediaUploadSigner,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver?,
    private val moderationScanner: MediaModerationScanner = ManualReviewMediaModerationScanner(),
    private val rateLimitService: RateLimitService? = null,
    // Chat photos reach the scanner only when private-media scanning is enabled.
    private val scanScope: MediaScanScope = MediaScanScope(),
    // SEC-3 finding 29: the recipient only ever gets the server's metadata-free re-encode.
    private val contentVerifier: MediaContentVerifier = MediaContentVerifier.NO_STORE,
    // MC-VO: reads a view-once photo's bytes server-side; null (no store) means no view-once open can be served.
    private val objectStore: MediaObjectStore? = null,
) : MessageMediaGateway {
    override suspend fun createUploadSlot(
        ownerUserId: UUID,
        request: CreateMessageMediaUploadRequestDto,
    ): MessageMediaUploadSlotDto {
        if (rateLimitService?.check(ownerUserId, RateLimitedAction.MEDIA_UPLOAD)?.allowed == false) {
            throw MediaException("RATE_LIMITED")
        }
        val contentType = request.contentType.trim().lowercase()
        if (contentType !in IMAGE_CONTENT_TYPES) throw MediaException("INVALID_MEDIA_CONTENT_TYPE")
        if (request.byteSize <= 0) throw MediaException("INVALID_MEDIA_BYTE_SIZE")
        if (request.byteSize > MEDIA_IMAGE_MAX_BYTES) throw MediaException("MEDIA_FILE_TOO_LARGE")
        request.pixelWidth?.let { if (it <= 0) throw MediaException("INVALID_MEDIA_DIMENSIONS") }
        request.pixelHeight?.let { if (it <= 0) throw MediaException("INVALID_MEDIA_DIMENSIONS") }

        val mediaAssetId = UUID.randomUUID()
        val destination =
            uploadSigner.createUploadDestination(
                MediaUploadSpec(
                    ownerUserId = ownerUserId,
                    mediaAssetId = mediaAssetId,
                    albumKind = MESSAGE_MEDIA_KIND,
                    contentType = contentType,
                    maxBytes = MEDIA_IMAGE_MAX_BYTES,
                    staged = true,
                ),
            )
        repository.createAsset(
            ownerUserId = ownerUserId,
            create =
                MediaAssetCreate(
                    mediaType = "image",
                    storageProvider = destination.storageProvider,
                    storageBucket = destination.storageBucket,
                    storageObjectKey = destination.storageObjectKey,
                    contentType = contentType,
                    byteSize = request.byteSize,
                    pixelWidth = request.pixelWidth,
                    pixelHeight = request.pixelHeight,
                    intendedAlbumKind = MESSAGE_MEDIA_KIND,
                    uploadObjectKey = destination.uploadObjectKey,
                ),
            assetIdFactory = { mediaAssetId },
        )

        return MessageMediaUploadSlotDto(
            mediaAssetId = mediaAssetId.toString(),
            uploadUrl = destination.uploadUrl,
            uploadMethod = destination.uploadMethod,
            uploadHeaders = destination.uploadHeaders,
            expiresAt = destination.expiresAt.toString(),
        )
    }

    override suspend fun prepareOutboundMedia(
        senderUserId: UUID,
        mediaAssetId: UUID,
    ): PreparedMessageMedia? {
        val asset = repository.findMessageMediaAsset(senderUserId, mediaAssetId) ?: return null
        // Already finalized (retried send): approved is reusable; a prior rejection stays refused.
        if (asset.moderationStatus == "rejected") return null
        if (asset.processingStatus == "ready" && asset.moderationStatus == "approved") {
            return asset.toPrepared()
        }

        // SEC-3: check the bytes and write the clean copy before the photo can be approved or sent. A
        // refused file throws (the send fails with the reason); a transient storage error too.
        contentVerifier.verify(senderUserId, mediaAssetId)
        repository.markAssetUploaded(senderUserId, mediaAssetId)
        // Chat photos are private 1:1 content; only a SEVERE (safety/legal) hit refuses the send. By
        // default they are not scanned at all (no third-party scanner sees them) and send as before.
        val decision =
            if (scanScope.scans(MediaModerationTarget.CHAT_MEDIA)) moderationScanner.scan(asset) else MediaModerationDecision.Approved
        if (decision is MediaModerationDecision.Rejected && decision.severity == MediaModerationSeverity.SEVERE) {
            repository.markAssetModerationRejected(senderUserId, mediaAssetId)
            logger.info("Refused chat media {} for severe moderation decision", mediaAssetId)
            return null
        }
        val ready =
            repository.markAssetReadyApproved(senderUserId, mediaAssetId)
                ?: return null
        return ready.toPrepared()
    }

    override fun contentUrl(mediaAssetId: UUID): String? = mediaAssetUrlResolver?.publicContentUrl(mediaAssetId)

    override fun privateViewUrl(mediaAssetId: UUID): String? = mediaAssetUrlResolver?.privateViewContentUrl(mediaAssetId)

    override fun privateThumbnailUrl(mediaAssetId: UUID): String? = mediaAssetUrlResolver?.privateThumbnailContentUrl(mediaAssetId)

    override suspend fun readBytes(mediaAssetId: UUID): MessageMediaBytes? {
        val store = objectStore ?: return null
        val asset = repository.findStoredMessageMediaAsset(mediaAssetId) ?: return null
        if (!store.supports(asset.storageProvider)) return null
        // Slice 3: the recipient gets the 1080 px copy once it exists, never the sender's original.
        val objectKey = if (asset.privateRenditionsReady) mediaPrivateViewObjectKey(mediaAssetId) else asset.storageObjectKey
        val bytes =
            try {
                store.read(asset.storageBucket, objectKey, mediaAssetId, MEDIA_IMAGE_MAX_BYTES)
            } catch (_: MediaObjectMissingException) {
                return null
            } catch (_: MediaObjectTooLargeException) {
                return null
            }
        val contentType = if (asset.privateRenditionsReady) MediaPrivateRenditions.CONTENT_TYPE else asset.contentType
        return MessageMediaBytes(bytes = bytes, contentType = contentType)
    }

    private fun MediaAssetRecord.toPrepared(): PreparedMessageMedia =
        PreparedMessageMedia(
            contentType = contentType,
            pixelWidth = pixelWidth,
            pixelHeight = pixelHeight,
        )

    private companion object {
        private val logger = LoggerFactory.getLogger(MediaServiceMessageMediaGateway::class.java)
        private const val MESSAGE_MEDIA_KIND = "message"

        // No WebP (SEC-3): the server re-encode reads JPEG and PNG only.
        private val IMAGE_CONTENT_TYPES = setOf("image/jpeg", "image/png")
    }
}
