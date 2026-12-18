package com.pynapli.server.media

import com.pynapli.shared.network.dto.MEDIA_IMAGE_MAX_BYTES
import com.pynapli.shared.network.dto.MEDIA_VIDEO_MAX_BYTES
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

interface MediaUploadSigner {
    fun createUploadDestination(
        ownerUserId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        contentType: String,
    ): MediaUploadDestination

    /**
     * SEC-3: the destination for [spec]. Production signers bind the content type and the size range
     * into the signature and, for a [MediaUploadSpec.staged] upload, send the bytes to a private staging
     * key that is never served ([mediaUploadObjectKey]); the server re-encodes them to the served key
     * ([MediaContentVerifier]). The default (test fakes and providers without a store) ignores both.
     */
    fun createUploadDestination(spec: MediaUploadSpec): MediaUploadDestination = createUploadDestination(spec.ownerUserId, spec.mediaAssetId, spec.albumKind, spec.contentType)
}

/** What a slot is for: the bytes the signature allows, and whether they land on a staging key. */
data class MediaUploadSpec(
    val ownerUserId: UUID,
    val mediaAssetId: UUID,
    val albumKind: String,
    val contentType: String,
    // Upper bound of the signed size range (bytes). The media type's cap, so a client whose declared
    // size is a little off still uploads, and nothing larger than the cap can be stored.
    val maxBytes: Long = defaultMaxBytesFor(contentType),
    // True for album and chat images (re-encoded server-side). False for verification selfies (admin
    // review only, deleted on retention) and videos (held for review, not transcoded).
    val staged: Boolean = false,
)

internal fun defaultMaxBytesFor(contentType: String): Long = if (contentType.lowercase().startsWith("video/")) MEDIA_VIDEO_MAX_BYTES else MEDIA_IMAGE_MAX_BYTES

data class MediaUploadDestination(
    val storageProvider: String,
    val storageBucket: String,
    // The key the asset is served from (and Vision / the thumbnail worker read).
    val storageObjectKey: String,
    val uploadUrl: String,
    val uploadMethod: String,
    val uploadHeaders: Map<String, String>,
    val expiresAt: Instant,
    // SEC-3: the staging key the client PUTs to, when it differs from [storageObjectKey]. Null: the
    // client writes the served key directly (selfies, videos, providers without a store).
    val uploadObjectKey: String? = null,
)

class StaticMediaUploadSigner(
    private val storageProvider: String,
    private val storageBucket: String,
    private val uploadBaseUrl: String,
    private val ttl: Duration = Duration.ofMinutes(10),
    private val clock: Clock = Clock.systemUTC(),
) : MediaUploadSigner {
    override fun createUploadDestination(
        ownerUserId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        contentType: String,
    ): MediaUploadDestination {
        val objectKey = "users/$ownerUserId/$albumKind/$mediaAssetId.${contentType.fileExtension()}"
        val encodedObjectKey = objectKey.replace("/", "%2F")
        return MediaUploadDestination(
            storageProvider = storageProvider,
            storageBucket = storageBucket,
            storageObjectKey = objectKey,
            uploadUrl = "${uploadBaseUrl.trimEnd('/')}/$storageBucket/$encodedObjectKey",
            uploadMethod = "PUT",
            uploadHeaders = mapOf("Content-Type" to contentType),
            expiresAt = clock.instant().plus(ttl),
        )
    }
}

/**
 * Canonical GCS object key for an asset. Derivable from the asset id alone (no owner/album/ext in
 * the path) so the download resolver can sign a GET without a DB lookup. Access is gated by the V4
 * signature, not the path, and the per-asset row in `media_assets.storage_object_key` records this
 * same key. Content-Type is carried by object metadata set at upload time, so no extension is
 * needed for serving.
 */
internal fun mediaObjectKey(mediaAssetId: UUID): String = "media/$mediaAssetId"

/**
 * SEC-3: where a staged upload's raw bytes land. No resolver ever signs a URL for this prefix, so the
 * original (EXIF, GPS, trailing payloads, whatever Content-Type the uploader managed) is never served
 * or edge-cached; the server reads it once, writes the re-encoded copy to [mediaObjectKey] and
 * deletes it.
 */
internal fun mediaUploadObjectKey(mediaAssetId: UUID): String = "uploads/$mediaAssetId"

/** GCS create-only precondition: `0` means "only if no live object exists at this key". */
const val GCS_IF_GENERATION_MATCH_HEADER = "x-goog-if-generation-match"

/** GCS PUT size bound, `MIN,MAX` bytes; GCS answers 400 when the body is outside it. */
const val GCS_CONTENT_LENGTH_RANGE_HEADER = "x-goog-content-length-range"

/**
 * Production signer: issues GCS V4 signed `PUT` URLs via [GcsV4SignedUrlFactory]. Signed headers
 * (SEC-3): the create-only precondition, `content-type` (so the object can only be stored as the
 * allow-listed type the slot was opened for) and `x-goog-content-length-range` (so it can't exceed the
 * slot's cap). The client sends every header in `uploadHeaders` verbatim (MediaByteUploader).
 */
class GcsV4MediaUploadSigner(
    private val storageBucket: String,
    private val signedUrlFactory: GcsV4SignedUrlFactory,
    private val ttl: Duration = Duration.ofMinutes(15),
) : MediaUploadSigner {
    override fun createUploadDestination(
        ownerUserId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        contentType: String,
    ): MediaUploadDestination = createUploadDestination(MediaUploadSpec(ownerUserId, mediaAssetId, albumKind, contentType))

    override fun createUploadDestination(spec: MediaUploadSpec): MediaUploadDestination {
        val servedKey = mediaObjectKey(spec.mediaAssetId)
        val putKey = if (spec.staged) mediaUploadObjectKey(spec.mediaAssetId) else servedKey
        // Create-only: the signed URL lives ~15 minutes, so without this precondition clean bytes
        // could be approved on upload-complete and then overwritten at the same URL with other
        // bytes. GCS answers 412 to a second PUT (TRUST_AND_SAFETY_SPEC "Photo pre-screening").
        // An unstaged upload (selfie, video) writes the served key directly, so it carries the stored
        // Cache-Control too (MediaCachePolicy: always private for media/{id}). Staged uploads land on
        // uploads/{id}, which is never served, and stay as they were.
        val signedHeaders =
            buildMap {
                put("Content-Type", spec.contentType)
                put(GCS_IF_GENERATION_MATCH_HEADER, "0")
                put(GCS_CONTENT_LENGTH_RANGE_HEADER, "1,${spec.maxBytes}")
                if (!spec.staged) put("Cache-Control", MediaCachePolicy.forObjectKey(putKey))
            }
        val signed =
            signedUrlFactory.sign(
                method = "PUT",
                bucket = storageBucket,
                objectKey = putKey,
                ttl = ttl,
                extraSignedHeaders = signedHeaders,
            )
        return MediaUploadDestination(
            storageProvider = "gcs",
            storageBucket = storageBucket,
            storageObjectKey = servedKey,
            uploadUrl = signed.url,
            uploadMethod = "PUT",
            // The client sends every header listed here verbatim (MediaByteUploader); each is signed.
            uploadHeaders = signedHeaders,
            expiresAt = Instant.ofEpochSecond(signed.expiresAtEpochSeconds),
            uploadObjectKey = putKey.takeIf { spec.staged },
        )
    }
}

/**
 * Local dev upload signer. Like [LocalMediaAssetUrlResolver], it prefers the per-request host
 * (set by `configureRequestMediaBaseUrl`) over the static [fallbackBaseUrl], so the PUT target is a
 * host the *client* can actually reach: the emulator gets `10.0.2.2`, a physical device on the LAN
 * gets the LAN IP, and a device behind the demo tunnel gets the tunnel origin. Without this, a
 * tester on a real phone received the emulator loopback URL and every photo upload failed while the
 * download URLs (already request-derived) looked fine.
 *
 * SEC-3 finding 9: with a [urlSigner] (always, in the server wiring) the URL carries an HMAC over the
 * asset, content type, size cap, staging flag and expiry, and the local PUT route refuses anything
 * else. Without one (unit tests only) the URL is unsigned and the route refuses it.
 */
class LocalDevMediaUploadSigner(
    private val storageBucket: String,
    private val fallbackBaseUrl: String,
    private val ttl: Duration = Duration.ofMinutes(10),
    private val clock: Clock = Clock.systemUTC(),
    private val urlSigner: LocalMediaUrlSigner? = null,
) : MediaUploadSigner {
    override fun createUploadDestination(
        ownerUserId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        contentType: String,
    ): MediaUploadDestination {
        val objectKey = "local/users/$ownerUserId/$albumKind/$mediaAssetId.${contentType.fileExtension()}"
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return MediaUploadDestination(
            storageProvider = "local",
            storageBucket = storageBucket,
            storageObjectKey = objectKey,
            uploadUrl = "$base/v1/media/uploads/local/$mediaAssetId",
            uploadMethod = "PUT",
            uploadHeaders = mapOf("Content-Type" to contentType),
            expiresAt = clock.instant().plus(ttl),
        )
    }

    override fun createUploadDestination(spec: MediaUploadSpec): MediaUploadDestination {
        val signer = urlSigner ?: return createUploadDestination(spec.ownerUserId, spec.mediaAssetId, spec.albumKind, spec.contentType)
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        val query = signer.signPut(spec.mediaAssetId, spec.contentType, spec.maxBytes, spec.staged, ttl)
        return MediaUploadDestination(
            storageProvider = "local",
            storageBucket = storageBucket,
            // Same key scheme as GCS, so LocalMediaObjectStore maps keys to files the same way.
            storageObjectKey = mediaObjectKey(spec.mediaAssetId),
            uploadUrl = "$base/v1/media/uploads/local/${spec.mediaAssetId}?$query",
            uploadMethod = "PUT",
            // The local PUT is always create-only (the route ignores this header). It is listed so the
            // client treats a 412 exactly as on GCS: a retry after a lost response finds the bytes already
            // stored, which is success, not a failed upload.
            uploadHeaders = mapOf("Content-Type" to spec.contentType, GCS_IF_GENERATION_MATCH_HEADER to "0"),
            expiresAt = clock.instant().plus(ttl),
            uploadObjectKey = mediaUploadObjectKey(spec.mediaAssetId).takeIf { spec.staged },
        )
    }
}

private fun String.fileExtension(): String =
    when (lowercase()) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "video/mp4" -> "mp4"
        "video/quicktime" -> "mov"
        else -> "bin"
    }
