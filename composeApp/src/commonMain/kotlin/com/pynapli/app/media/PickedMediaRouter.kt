package com.pynapli.app.media

import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.verification.PhotoVerificationStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where a photo the user picks should go. */
sealed interface MediaPickTarget {
    /** Profile or private album: pauses at the shared square-crop step. */
    data class Album(
        val kind: MediaAlbumKindUi,
    ) : MediaPickTarget

    /** The open conversation: uploaded and sent as a per-recipient consent-tap media message. */
    data object Conversation : MediaPickTarget

    /**
     * A photo verification selfie: sent as-is (no crop, so the pose stays in frame), never to an album.
     * It goes to the couple flow while its sheet is open (RT-5 D1), otherwise to the single one.
     */
    data object VerificationSelfie : MediaPickTarget
}

/**
 * Delivers a picked photo to its [MediaPickTarget]. Each shell owns only the OS picker and reading the
 * bytes; what happens to the photo is the same on every platform, so it's decided here once.
 */
class PickedMediaRouter(
    private val mediaAlbumsStateHolder: MediaAlbumsStateHolder,
    private val conversationStateHolder: ConversationStateHolder,
    private val photoVerificationStateHolder: PhotoVerificationStateHolder? = null,
    private val coupleVerificationStateHolder: PhotoVerificationStateHolder? = null,
) {
    /** [media] is null when the picked file couldn't be read. */
    suspend fun deliver(
        target: MediaPickTarget,
        media: PickedMediaForUpload?,
    ) {
        val selfieHolder =
            coupleVerificationStateHolder?.takeIf { it.state.value.sheetVisible } ?: photoVerificationStateHolder
        when {
            media == null && target is MediaPickTarget.VerificationSelfie ->
                selfieHolder?.showError("Could not read the selected image.")
            media == null -> mediaAlbumsStateHolder.showError("Could not read the selected image.")
            target is MediaPickTarget.Conversation -> conversationStateHolder.sendPhoto(withoutMetadata(media))
            target is MediaPickTarget.Album -> mediaAlbumsStateHolder.stagePickedMedia(target.kind, media)
            target is MediaPickTarget.VerificationSelfie -> selfieHolder?.submitSelfie(media)
        }
    }

    /**
     * SEC-3 (defence in depth; the server re-encodes every chat photo anyway): a chat photo is decoded
     * and re-encoded as a plain JPEG on the device, so its EXIF (GPS position, camera, time) never
     * leaves the phone. Album photos already go through the crop step, which does the same. Falls
     * back to the original bytes when the platform can't decode them; the server then refuses or
     * cleans them.
     */
    private suspend fun withoutMetadata(media: PickedMediaForUpload): PickedMediaForUpload =
        withContext(Dispatchers.Default) {
            val bitmap = decodePickedImageBitmap(media.bytes, DECODE_MAX_SIDE) ?: return@withContext media
            val bytes = encodeCroppedJpegBytes(bitmap, CROPPED_PHOTO_JPEG_QUALITY) ?: return@withContext media
            PickedMediaForUpload(
                contentType = "image/jpeg",
                byteSize = bytes.size.toLong(),
                pixelWidth = bitmap.width,
                pixelHeight = bitmap.height,
                bytes = bytes,
            )
        }
}
