package com.pynapli.server.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/**
 * Storage for the server-made renditions: reads the stored (already screened) original, writes and
 * deletes the derived objects at [mediaThumbnailObjectKey] (Grid thumbnail) and [mediaCardObjectKey]
 * (card rendition, S2-5b). Same bucket/provider as the original, so the same signature scheme guards
 * reads. Implementations never log URLs, object keys or bytes: asset id and HTTP status only.
 */
interface MediaThumbnailStore {
    /** True when this store can serve assets stored under [storageProvider]. */
    fun supports(storageProvider: String): Boolean

    /** The original's bytes, or throws [IOException] (transient: retried later). */
    suspend fun readOriginal(source: ThumbnailSource): ByteArray

    suspend fun writeThumbnail(
        source: ThumbnailSource,
        bytes: ByteArray,
    )

    /** True when the thumbnail object is gone afterwards (including when it never existed). */
    suspend fun deleteThumbnail(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean

    suspend fun writeCard(
        source: ThumbnailSource,
        bytes: ByteArray,
    )

    /** True when the card object is gone afterwards (including when it never existed). */
    suspend fun deleteCard(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean
}

/** What the generator needs to find an original: read from the claimed row, never from a client. */
data class ThumbnailSource(
    val mediaAssetId: UUID,
    val storageProvider: String,
    val storageBucket: String,
    val storageObjectKey: String,
    val byteSize: Long,
    // S2-5b: the Grid thumbnail is already ready (a card backfill): only the card is made, and the
    // thumbnail object clients cached stays untouched.
    val thumbnailReady: Boolean = false,
)

/**
 * GCS through short-lived V4 signed URLs from the same [GcsV4SignedUrlFactory] the upload signer,
 * download resolver and [GcsMediaObjectDeleter] use: no extra SDK, no extra credentials.
 */
class GcsMediaThumbnailStore(
    private val signedUrlFactory: GcsV4SignedUrlFactory,
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val requestTimeout: Duration = Duration.ofSeconds(20),
    private val maxOriginalBytes: Long = MEDIA_THUMBNAIL_MAX_ORIGINAL_BYTES,
) : MediaThumbnailStore {
    override fun supports(storageProvider: String): Boolean = storageProvider.equals("gcs", ignoreCase = true)

    override suspend fun readOriginal(source: ThumbnailSource): ByteArray {
        if (source.byteSize > maxOriginalBytes) throw IOException("original too large")
        return withContext(Dispatchers.IO) {
            val signed =
                signedUrlFactory.sign(
                    method = "GET",
                    bucket = source.storageBucket,
                    objectKey = source.storageObjectKey,
                    ttl = Duration.ofMinutes(1),
                )
            // SEC-3 finding 30: never buffer the whole object first. A Content-Length over the cap
            // aborts before the body is read, and the stream is cut at the cap + 1 either way. Both
            // throw IOException subtypes, so the generator counts an attempt and gives up after a few.
            httpClient.getBounded(signed.url, requestTimeout, maxOriginalBytes)
        }
    }

    override suspend fun writeThumbnail(
        source: ThumbnailSource,
        bytes: ByteArray,
    ) = writeDerived(source.storageBucket, mediaThumbnailObjectKey(source.mediaAssetId), bytes)

    override suspend fun writeCard(
        source: ThumbnailSource,
        bytes: ByteArray,
    ) = writeDerived(source.storageBucket, mediaCardObjectKey(source.mediaAssetId), bytes)

    override suspend fun deleteThumbnail(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean = deleteDerived(storageProvider, storageBucket, mediaThumbnailObjectKey(mediaAssetId))

    override suspend fun deleteCard(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean = deleteDerived(storageProvider, storageBucket, mediaCardObjectKey(mediaAssetId))

    private suspend fun writeDerived(
        storageBucket: String,
        objectKey: String,
        bytes: ByteArray,
    ) {
        withContext(Dispatchers.IO) {
            // Content-Type is signed, so the object is always stored as a JPEG. No create-only
            // precondition: a retried generation overwrites its own earlier attempt. Cache-Control is
            // signed and stored as object metadata, decided from the key alone (MediaCachePolicy).
            val cacheControl = MediaCachePolicy.forObjectKey(objectKey)
            val headers = mapOf("content-type" to MediaThumbnails.CONTENT_TYPE, "cache-control" to cacheControl)
            val signed =
                signedUrlFactory.sign(
                    method = "PUT",
                    bucket = storageBucket,
                    objectKey = objectKey,
                    ttl = Duration.ofMinutes(1),
                    extraSignedHeaders = headers,
                )
            val request =
                HttpRequest
                    .newBuilder()
                    .uri(URI.create(signed.url))
                    .timeout(requestTimeout)
                    .header("Content-Type", MediaThumbnails.CONTENT_TYPE)
                    .header("Cache-Control", cacheControl)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build()
            val status = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status !in 200..299) throw IOException("rendition write returned HTTP $status")
        }
    }

    private suspend fun deleteDerived(
        storageProvider: String,
        storageBucket: String,
        objectKey: String,
    ): Boolean {
        if (!supports(storageProvider)) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                val signed =
                    signedUrlFactory.sign(
                        method = "DELETE",
                        bucket = storageBucket,
                        objectKey = objectKey,
                        ttl = Duration.ofMinutes(1),
                    )
                val request =
                    HttpRequest
                        .newBuilder()
                        .uri(URI.create(signed.url))
                        .timeout(requestTimeout)
                        .DELETE()
                        .build()
                val status = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                // 404: never written, or a retried sweep.
                status in 200..299 || status == 404
            }.getOrDefault(false)
        }
    }
}

// Album photos are images capped well below this (and the signed upload URL enforces the image cap
// since SEC-3); it only bounds a hostile or legacy row.
internal const val MEDIA_THUMBNAIL_MAX_ORIGINAL_BYTES = 30L * 1024 * 1024

/** Local/test storage: the thumbnail and card sit next to the upload as `{assetId}.thumb.jpg` / `{assetId}.card.jpg`. */
class LocalMediaThumbnailStore(
    private val storage: LocalMediaUploadStorage,
    private val maxOriginalBytes: Long = MEDIA_THUMBNAIL_MAX_ORIGINAL_BYTES,
) : MediaThumbnailStore {
    override fun supports(storageProvider: String): Boolean = true

    override suspend fun readOriginal(source: ThumbnailSource): ByteArray =
        withContext(Dispatchers.IO) {
            // Size first (finding 30), then the bytes.
            val size = storage.servedSize(source.mediaAssetId) ?: throw IOException("original missing")
            if (size > maxOriginalBytes) throw MediaObjectTooLargeException()
            try {
                storage.loadServedBounded(source.mediaAssetId, maxOriginalBytes)
            } catch (error: MediaObjectMissingException) {
                throw IOException("original missing")
            }
        }

    override suspend fun writeThumbnail(
        source: ThumbnailSource,
        bytes: ByteArray,
    ) {
        withContext(Dispatchers.IO) { storage.saveThumbnail(source.mediaAssetId, bytes) }
    }

    override suspend fun deleteThumbnail(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            storage.deleteThumbnail(mediaAssetId)
            true
        }

    override suspend fun writeCard(
        source: ThumbnailSource,
        bytes: ByteArray,
    ) {
        withContext(Dispatchers.IO) { storage.saveCard(source.mediaAssetId, bytes) }
    }

    override suspend fun deleteCard(
        storageProvider: String,
        storageBucket: String,
        mediaAssetId: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            storage.deleteCard(mediaAssetId)
            true
        }
}
