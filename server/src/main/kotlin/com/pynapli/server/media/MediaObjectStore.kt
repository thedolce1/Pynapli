package com.pynapli.server.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.FileAlreadyExistsException
import java.time.Duration
import java.util.UUID

/**
 * SEC-3: server-side object access for the content check ([MediaContentVerifier]): read a staged
 * upload with a hard size bound, write the clean copy, and delete the staged original. Never logs a
 * URL, object key or byte: asset id and HTTP status only.
 */
interface MediaObjectStore {
    fun supports(storageProvider: String): Boolean

    /**
     * The object's bytes, refusing more than [maxBytes] BEFORE loading them (finding 30): the size is
     * checked from the object's length first and the read stops at [maxBytes] + 1 regardless.
     * Throws [MediaObjectTooLargeException], [MediaObjectMissingException], or [IOException] (transient).
     */
    suspend fun read(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray

    /** The first [count] bytes (fewer if the object is shorter), for a container signature check. */
    suspend fun readHead(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        count: Int,
    ): ByteArray

    /**
     * Writes the clean copy, create-only: throws [MediaObjectAlreadyExistsException] when an object is
     * already at [objectKey] (GCS 412 on `x-goog-if-generation-match: 0`; a local file already there).
     * So a concurrent or stale check can never replace a clean copy that was already written.
     */
    suspend fun write(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
        contentType: String,
    )

    /**
     * Slice 3: writes a server-made private rendition ([mediaPrivateThumbnailObjectKey],
     * [mediaPrivateViewObjectKey]) as a JPEG. No create-only precondition: a retried render overwrites
     * its own earlier attempt of the same recipe. Throws [IOException] on failure.
     */
    suspend fun writeDerived(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
    )
}

class MediaObjectTooLargeException : IOException("media object too large")

class MediaObjectMissingException : IOException("media object missing")

class MediaObjectAlreadyExistsException : IOException("media object already exists")

/**
 * Reads at most [maxBytes] from [stream]; throws [MediaObjectTooLargeException] if there is more.
 * The single bounded-read path for the content check and the thumbnail worker.
 */
internal fun readBounded(
    stream: InputStream,
    maxBytes: Long,
): ByteArray {
    require(maxBytes in 0..Int.MAX_VALUE.toLong() - 1)
    val limit = maxBytes.toInt() + 1
    val bytes = stream.readNBytes(limit)
    if (bytes.size > maxBytes) throw MediaObjectTooLargeException()
    return bytes
}

/**
 * GET [url] and return the body, refusing anything over [maxBytes] without buffering it: a
 * `Content-Length` over the limit aborts before the body is read, and the body is streamed with a hard
 * cap either way (a chunked response has no length).
 */
internal fun HttpClient.getBounded(
    url: String,
    timeout: Duration,
    maxBytes: Long,
    rangeEnd: Long? = null,
): ByteArray {
    val builder =
        HttpRequest
            .newBuilder()
            .uri(URI.create(url))
            .timeout(timeout)
            .GET()
    rangeEnd?.let { builder.header("Range", "bytes=0-$it") }
    val response = send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
    response.body().use { body ->
        val status = response.statusCode()
        if (status == 404) throw MediaObjectMissingException()
        if (status !in 200..299) throw IOException("media read returned HTTP $status")
        if (rangeEnd != null) return body.readNBytes((rangeEnd + 1).toInt())
        val declared = response.headers().firstValueAsLong("Content-Length")
        if (declared.isPresent && declared.asLong > maxBytes) throw MediaObjectTooLargeException()
        return readBounded(body, maxBytes)
    }
}

/** GCS through short-lived V4 signed URLs from the shared [GcsV4SignedUrlFactory]. */
class GcsMediaObjectStore(
    private val signedUrlFactory: GcsV4SignedUrlFactory,
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val requestTimeout: Duration = Duration.ofSeconds(20),
) : MediaObjectStore {
    override fun supports(storageProvider: String): Boolean = storageProvider.equals("gcs", ignoreCase = true)

    override suspend fun read(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            val signed = signedUrlFactory.sign(method = "GET", bucket = storageBucket, objectKey = objectKey, ttl = Duration.ofMinutes(1))
            httpClient.getBounded(signed.url, requestTimeout, maxBytes)
        }

    override suspend fun readHead(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        count: Int,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            val signed = signedUrlFactory.sign(method = "GET", bucket = storageBucket, objectKey = objectKey, ttl = Duration.ofMinutes(1))
            // A Range request; a server that ignores it still only gets [count] bytes read.
            httpClient.getBounded(signed.url, requestTimeout, maxBytes = count.toLong(), rangeEnd = count - 1L)
        }

    override suspend fun write(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
        contentType: String,
    ) {
        // Content-Type is signed, so the clean copy is always stored as what it is. Create-only
        // (signed precondition): a concurrent or stale check gets 412 instead of replacing a clean
        // copy that may already be approved. Cache-Control is signed and stored as object metadata
        // (MediaCachePolicy: always private for the served original at media/{id}).
        val status = signedPut(storageBucket, objectKey, bytes, contentType, createOnly = true)
        if (status == 412) throw MediaObjectAlreadyExistsException()
        if (status !in 200..299) throw IOException("clean copy write returned HTTP $status")
    }

    override suspend fun writeDerived(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
    ) {
        // Same signed Content-Type and Cache-Control (private, no-store for these keys); no precondition.
        val status = signedPut(storageBucket, objectKey, bytes, MediaPrivateRenditions.CONTENT_TYPE, createOnly = false)
        if (status !in 200..299) throw IOException("private rendition write returned HTTP $status")
    }

    private suspend fun signedPut(
        storageBucket: String,
        objectKey: String,
        bytes: ByteArray,
        contentType: String,
        createOnly: Boolean,
    ): Int =
        withContext(Dispatchers.IO) {
            val cacheControl = MediaCachePolicy.forObjectKey(objectKey)
            val signedHeaders =
                buildMap {
                    put("content-type", contentType)
                    if (createOnly) put(GCS_IF_GENERATION_MATCH_HEADER, "0")
                    put("cache-control", cacheControl)
                }
            val signed =
                signedUrlFactory.sign(
                    method = "PUT",
                    bucket = storageBucket,
                    objectKey = objectKey,
                    ttl = Duration.ofMinutes(1),
                    extraSignedHeaders = signedHeaders,
                )
            val request =
                HttpRequest
                    .newBuilder()
                    .uri(URI.create(signed.url))
                    .timeout(requestTimeout)
                    .header("Content-Type", contentType)
                    .apply { if (createOnly) header(GCS_IF_GENERATION_MATCH_HEADER, "0") }
                    .header("Cache-Control", cacheControl)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build()
            httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }
}

/**
 * Local/test storage. Keys follow the GCS scheme and map to the asset's files:
 * [mediaUploadObjectKey] is the staged upload, [mediaObjectKey] the served file.
 */
class LocalMediaObjectStore(
    private val storage: LocalMediaUploadStorage,
) : MediaObjectStore {
    override fun supports(storageProvider: String): Boolean = storageProvider.equals("local", ignoreCase = true)

    override suspend fun read(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            // Size first (no byte read for an oversized file), then a read that stops at maxBytes + 1
            // whatever the file holds by then.
            val rendition = localPrivateRendition(objectKey, mediaAssetId)
            if (objectKey == mediaUploadObjectKey(mediaAssetId)) {
                val size = storage.stagedSize(mediaAssetId) ?: throw MediaObjectMissingException()
                if (size > maxBytes) throw MediaObjectTooLargeException()
                storage.loadStagedBounded(mediaAssetId, maxBytes)
            } else if (rendition != null) {
                storage.loadPrivateRenditionBounded(mediaAssetId, rendition, maxBytes)
            } else {
                val size = storage.servedSize(mediaAssetId) ?: throw MediaObjectMissingException()
                if (size > maxBytes) throw MediaObjectTooLargeException()
                storage.loadServedBounded(mediaAssetId, maxBytes)
            }
        }

    override suspend fun readHead(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        count: Int,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            storage.readServedHead(mediaAssetId, count) ?: throw MediaObjectMissingException()
        }

    override suspend fun write(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
        contentType: String,
    ) {
        withContext(Dispatchers.IO) {
            try {
                storage.saveClean(mediaAssetId, contentType, bytes)
            } catch (error: FileAlreadyExistsException) {
                throw MediaObjectAlreadyExistsException()
            }
        }
    }

    override suspend fun writeDerived(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
    ) {
        val rendition = localPrivateRendition(objectKey, mediaAssetId) ?: throw IOException("not a private rendition key")
        withContext(Dispatchers.IO) { storage.savePrivateRendition(mediaAssetId, rendition, bytes) }
    }
}

/** The local file a private rendition key maps to, or null for any other key. */
internal fun localPrivateRendition(
    objectKey: String,
    mediaAssetId: UUID,
): LocalPrivateRendition? =
    when (objectKey) {
        mediaPrivateThumbnailObjectKey(mediaAssetId) -> LocalPrivateRendition.THUMB
        mediaPrivateViewObjectKey(mediaAssetId) -> LocalPrivateRendition.VIEW
        else -> null
    }
