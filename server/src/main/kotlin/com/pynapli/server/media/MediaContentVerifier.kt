package com.pynapli.server.media

import com.pynapli.shared.network.dto.MEDIA_IMAGE_MAX_BYTES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

/**
 * SEC-3 (findings 26/28/29): every album and chat image is checked and re-encoded on the server
 * before it can be approved or served. Called on upload-complete (before moderation, so Vision scans
 * the clean copy) and on chat send. Idempotent: a verified row returns at once.
 *
 * Throws [MediaException] when the upload is refused (not a JPEG/PNG, WebP, too many pixels, too
 * large, a video without a container signature) or can't be processed right now.
 */
interface MediaContentVerifier {
    suspend fun verify(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ): MediaContentOutcome

    companion object {
        /**
         * For unit tests whose signers stage nothing. It checks nothing, but it can't open a hole: a
         * staged image row (content_check_required) still can't be approved without content_verified_at,
         * which only [StoredMediaContentVerifier] sets (markMediaAssetReadyApproved). Production wiring
         * always passes [StoredMediaContentVerifier] (MediaDependencies).
         */
        val NO_STORE: MediaContentVerifier =
            object : MediaContentVerifier {
                override suspend fun verify(
                    ownerUserId: UUID,
                    mediaAssetId: UUID,
                ): MediaContentOutcome = MediaContentOutcome.LEGACY_UNCHECKED
            }
    }
}

enum class MediaContentOutcome {
    /** The served object is the server's metadata-free JPEG. */
    CLEAN_IMAGE,

    /** A row that never needed a check (no staged upload: legacy rows, test signers). */
    LEGACY_UNCHECKED,

    /** A video whose container signature checked out; it stays held for a person (not transcoded). */
    VIDEO_HELD,
}

/** Leading-byte signatures. The declared Content-Type is never trusted. */
object MediaContentSniffer {
    /** "jpeg", "png" or "webp" from the signature, else null. */
    fun imageFormat(bytes: ByteArray): String? {
        ThumbnailRenderer.sourceFormat(bytes)?.let { return it }
        if (bytes.ascii(0, 4) == "RIFF" && bytes.ascii(8, 4) == "WEBP") return "webp"
        return null
    }

    /** An ISO-BMFF / QuickTime container: `ftyp` (MP4, MOV) or a classic QuickTime top-level atom at offset 4. */
    fun isVideoContainer(bytes: ByteArray): Boolean = bytes.ascii(4, 4) in VIDEO_ATOMS

    private val VIDEO_ATOMS = setOf("ftyp", "moov", "mdat", "wide", "free", "skip", "pnot")

    private fun ByteArray.ascii(
        from: Int,
        length: Int,
    ): String? {
        if (size < from + length) return null
        return String(this, from, length, Charsets.ISO_8859_1)
    }
}

/**
 * The real check. For a staged image: read the staged upload (size-bounded before loading), sniff,
 * decode under the 24 MP guard, re-encode a clean JPEG (no EXIF/GPS/ICC/XMP, nothing appended), write
 * it to the served key, record its type/size/dimensions, then delete the staged original (retried by
 * the cleanup sweep when that fails). WebP is refused: the JDK's ImageIO, the only decoder on the
 * server (no new image library), reads JPEG and PNG only; the clients re-encode to JPEG before upload.
 *
 * A refused upload is marked failed/removed (never served; the purge deletes its objects) and its
 * staged original is deleted. Decodes run at most [concurrency] at a time on [Dispatchers.Default].
 * Logs carry the asset id and an outcome word only.
 */
class StoredMediaContentVerifier(
    private val repository: MediaContentCheckRepository,
    private val store: MediaObjectStore,
    private val deleter: MediaObjectDeleter?,
    private val renderer: ThumbnailRenderer = ThumbnailRenderer(),
    concurrency: Int = 2,
    private val maxImageBytes: Long = MEDIA_IMAGE_MAX_BYTES,
) : MediaContentVerifier {
    private val logger = LoggerFactory.getLogger(StoredMediaContentVerifier::class.java)
    private val permits = Semaphore(concurrency)

    override suspend fun verify(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ): MediaContentOutcome {
        val row = repository.findContentCheck(ownerUserId, mediaAssetId) ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
        if (row.deletedAt != null) throw MediaException("MEDIA_ASSET_NOT_FOUND")
        if (row.processingStatus == "failed" && row.verifiedAt == null) throw MediaException("INVALID_MEDIA_CONTENT")
        if (row.mediaType == "video") return verifyVideo(row)
        if (!row.checkRequired) return MediaContentOutcome.LEGACY_UNCHECKED
        if (row.verifiedAt != null) {
            deleteStaged(row)
            return MediaContentOutcome.CLEAN_IMAGE
        }
        val stagedKey = row.uploadObjectKey ?: throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")
        if (!store.supports(row.storageProvider)) throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")

        val original =
            try {
                store.read(row.storageBucket, stagedKey, mediaAssetId, maxImageBytes)
            } catch (error: CancellationException) {
                throw error
            } catch (error: MediaObjectTooLargeException) {
                reject(row, "MEDIA_FILE_TOO_LARGE")
            } catch (error: MediaObjectMissingException) {
                // Not uploaded (yet): not a rejection, the client can upload and complete again.
                throw MediaException("MEDIA_UPLOAD_NOT_FOUND")
            } catch (error: IOException) {
                logger.warn("Media content read failed for asset {} ({})", mediaAssetId, error.javaClass.simpleName)
                throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")
            }
        when (MediaContentSniffer.imageFormat(original)) {
            "jpeg", "png" -> Unit
            "webp" -> reject(row, "UNSUPPORTED_MEDIA_FORMAT")
            else -> reject(row, "INVALID_MEDIA_CONTENT")
        }
        val clean =
            try {
                permits.withPermit { withContext(Dispatchers.Default) { renderer.renderClean(original) } }
            } catch (error: ThumbnailRenderException) {
                reject(row, if (error.reason == "TOO_MANY_PIXELS") "MEDIA_IMAGE_TOO_LARGE" else "INVALID_MEDIA_CONTENT")
            }
        try {
            store.write(row.storageBucket, row.storageObjectKey, mediaAssetId, clean.bytes, CLEAN_CONTENT_TYPE)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            logger.warn("Media clean copy write failed for asset {} ({})", mediaAssetId, error.javaClass.simpleName)
            throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")
        }
        // False only when a concurrent check recorded it first (same bytes) or the row went away.
        repository.recordContentVerified(ownerUserId, mediaAssetId, CLEAN_CONTENT_TYPE, clean.bytes.size.toLong(), clean.width, clean.height)
        deleteStaged(row)
        logger.info("Media content verified for asset {}", mediaAssetId)
        return MediaContentOutcome.CLEAN_IMAGE
    }

    private suspend fun verifyVideo(row: MediaContentCheckRow): MediaContentOutcome {
        if (row.verifiedAt != null) return MediaContentOutcome.VIDEO_HELD
        if (!store.supports(row.storageProvider)) throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")
        val head =
            try {
                store.readHead(row.storageBucket, row.uploadObjectKey ?: row.storageObjectKey, row.mediaAssetId, VIDEO_HEAD_BYTES)
            } catch (error: CancellationException) {
                throw error
            } catch (error: MediaObjectMissingException) {
                throw MediaException("MEDIA_UPLOAD_NOT_FOUND")
            } catch (error: IOException) {
                throw MediaException("MEDIA_PROCESSING_UNAVAILABLE")
            }
        if (!MediaContentSniffer.isVideoContainer(head)) reject(row, "INVALID_MEDIA_CONTENT")
        // Videos are not transcoded, so their metadata stays (documented residual); they are held.
        repository.recordContentVerified(row.ownerUserId, row.mediaAssetId, row.contentType, row.byteSize, row.pixelWidth, row.pixelHeight)
        return MediaContentOutcome.VIDEO_HELD
    }

    private suspend fun reject(
        row: MediaContentCheckRow,
        code: String,
    ): Nothing {
        repository.markContentRejected(row.ownerUserId, row.mediaAssetId)
        deleteStaged(row)
        logger.info("Media content refused for asset {} ({})", row.mediaAssetId, code)
        throw MediaException(code)
    }

    /** Best effort: a failure leaves upload_object_key set and the cleanup sweep retries it. */
    private suspend fun deleteStaged(row: MediaContentCheckRow) {
        val stagedKey = row.uploadObjectKey ?: return
        if (stagedKey == row.storageObjectKey) return
        val deleter = deleter ?: return
        val deleted =
            try {
                deleter.delete(row.storageProvider, row.storageBucket, stagedKey, row.mediaAssetId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                false
            }
        if (deleted) repository.clearUploadObjectKey(row.mediaAssetId)
    }

    companion object {
        const val CLEAN_CONTENT_TYPE = "image/jpeg"
        private const val VIDEO_HEAD_BYTES = 16
    }
}
