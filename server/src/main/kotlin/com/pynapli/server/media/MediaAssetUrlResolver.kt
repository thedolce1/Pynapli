package com.pynapli.server.media

import java.time.Duration
import java.util.UUID

interface MediaAssetUrlResolver {
    fun publicContentUrl(mediaAssetId: UUID): String?

    /**
     * The grid thumbnail (MediaThumbnails) of an asset: a public rendition, so the CDN resolver may
     * serve it through Cloud CDN while [publicContentUrl] stays a direct signed URL.
     * Only [MediaImageSet] calls it, and only for assets whose thumbnail is ready and still eligible.
     * Null where a resolver has no thumbnail route.
     */
    fun thumbnailContentUrl(mediaAssetId: UUID): String? = null

    /**
     * The card-size rendition (MediaCardRenditions, S2-5b): a public rendition, like [thumbnailContentUrl].
     * Only [MediaImageSet.card] (and the Psync URL refresh, for a card URL it already issued) calls it,
     * and only for assets whose card was ready and eligible. Null where a resolver has no card route.
     */
    fun cardContentUrl(mediaAssetId: UUID): String? = null

    /**
     * Slice 3: the 480 px private rendition ([mediaPrivateThumbnailObjectKey]) of a private album or chat
     * photo, for its grid tile and chat bubble. A PRIVATE object: always a direct short-lived signed URL,
     * never the CDN ([CdnMediaAssetUrlResolver] must not override it). Callers issue it only where they
     * already decided the viewer may see the photo, and only when its renditions are ready.
     */
    fun privateThumbnailContentUrl(mediaAssetId: UUID): String? = null

    /** Slice 3: the 1080 px private rendition ([mediaPrivateViewObjectKey]); same rules as [privateThumbnailContentUrl]. */
    fun privateViewContentUrl(mediaAssetId: UUID): String? = null
}

class LocalMediaAssetUrlResolver(
    private val fallbackBaseUrl: String,
    // G2-2 ticket 7, local measurement only: append a per-second query so local URLs change on every
    // response like production's signed URLs do (PYNAPLI_MEDIA_LOCAL_URL_CHURN). The route ignores it.
    private val churnUrls: Boolean = false,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    // SEC-3 finding 9: signs every URL (asset, rendition, expiry). Always set by the server wiring; the
    // local routes refuse unsigned requests. Null only in unit tests that compare URL shapes.
    private val urlSigner: LocalMediaUrlSigner? = null,
) : MediaAssetUrlResolver {
    private fun finish(
        url: String,
        mediaAssetId: UUID,
        rendition: String,
    ): String {
        val query =
            listOfNotNull(
                urlSigner?.signGet(mediaAssetId, rendition),
                if (churnUrls) "v=${clock.instant().epochSecond}" else null,
            )
        return if (query.isEmpty()) url else "$url?${query.joinToString("&")}"
    }

    // Prefer the per-request host (set by configureRequestMediaBaseUrl) so the emulator, a physical
    // device, and localhost each get a media URL they can actually reach; fall back to the static
    // configured base outside a request (background jobs / tests).
    override fun publicContentUrl(mediaAssetId: UUID): String {
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return finish("$base/v1/media/uploads/local/$mediaAssetId", mediaAssetId, LocalMediaUrlSigner.RENDITION_ORIGINAL)
    }

    override fun thumbnailContentUrl(mediaAssetId: UUID): String {
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return finish("$base/v1/media/uploads/local/$mediaAssetId/thumb", mediaAssetId, LocalMediaUrlSigner.RENDITION_THUMBNAIL)
    }

    override fun cardContentUrl(mediaAssetId: UUID): String {
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return finish("$base/v1/media/uploads/local/$mediaAssetId/card", mediaAssetId, LocalMediaUrlSigner.RENDITION_CARD)
    }

    override fun privateThumbnailContentUrl(mediaAssetId: UUID): String {
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return finish("$base/v1/media/uploads/local/$mediaAssetId/private-thumb", mediaAssetId, LocalMediaUrlSigner.RENDITION_PRIVATE_THUMB)
    }

    override fun privateViewContentUrl(mediaAssetId: UUID): String {
        val base = (requestMediaBaseUrl.get() ?: fallbackBaseUrl).trimEnd('/')
        return finish("$base/v1/media/uploads/local/$mediaAssetId/private-view", mediaAssetId, LocalMediaUrlSigner.RENDITION_PRIVATE_VIEW)
    }
}

/**
 * Production download resolver: returns a short-lived GCS V4 signed `GET` URL for an asset, derived
 * from the asset id (see [mediaObjectKey]). Callers already gate *who* gets a URL — e.g.
 * `MediaService.listAlbumItemsForViewer` enforces private-album grants before building DTOs — and
 * the short TTL bounds a leaked URL. The signature, not the object path, is the access gate.
 */
class GcsV4MediaAssetUrlResolver(
    private val storageBucket: String,
    private val signedUrlFactory: GcsV4SignedUrlFactory,
    private val ttl: Duration = Duration.ofMinutes(15),
) : MediaAssetUrlResolver {
    override fun publicContentUrl(mediaAssetId: UUID): String =
        signedUrlFactory
            .sign(
                method = "GET",
                bucket = storageBucket,
                objectKey = mediaObjectKey(mediaAssetId),
                ttl = ttl,
            ).url

    override fun thumbnailContentUrl(mediaAssetId: UUID): String =
        signedUrlFactory
            .sign(
                method = "GET",
                bucket = storageBucket,
                objectKey = mediaThumbnailObjectKey(mediaAssetId),
                ttl = ttl,
            ).url

    override fun cardContentUrl(mediaAssetId: UUID): String = signedGet(mediaCardObjectKey(mediaAssetId))

    override fun privateThumbnailContentUrl(mediaAssetId: UUID): String = signedGet(mediaPrivateThumbnailObjectKey(mediaAssetId))

    override fun privateViewContentUrl(mediaAssetId: UUID): String = signedGet(mediaPrivateViewObjectKey(mediaAssetId))

    private fun signedGet(objectKey: String): String = signedUrlFactory.sign(method = "GET", bucket = storageBucket, objectKey = objectKey, ttl = ttl).url
}

/**
 * Production download resolver for `PYNAPLI_MEDIA_DELIVERY_PROVIDER=cdn`: the Grid thumbnail and the
 * card rendition, and nothing else, are served at `{cdnBaseUrl}/{objectKey}` with a short-lived Cloud
 * CDN signed URL (see [CdnSignedUrlFactory]). Everything else, originals of every kind included,
 * delegates to [direct] (a GCS V4 signed URL), and so does any method the interface gains later: the
 * private album / chat photo renditions (slice 3) included, which must never be overridden here.
 *
 * Why so narrow: Cloud CDN caches the response to any validly signed request whatever the object's
 * `Cache-Control` says (even `private, no-store`), so a CDN-signed private object (an original, a
 * private album or chat photo, a selfie, a video) could stay at the edge after its owner deletes it.
 * [cdnSign] refuses any key [MediaCachePolicy] does not call a public rendition.
 */
class CdnMediaAssetUrlResolver(
    cdnBaseUrl: String,
    private val signedUrlFactory: CdnSignedUrlFactory,
    private val direct: MediaAssetUrlResolver,
    private val ttl: Duration = Duration.ofMinutes(15),
) : MediaAssetUrlResolver by direct {
    private val normalizedBaseUrl = cdnBaseUrl.trimEnd('/')

    override fun thumbnailContentUrl(mediaAssetId: UUID): String = cdnSign(mediaThumbnailObjectKey(mediaAssetId))

    override fun cardContentUrl(mediaAssetId: UUID): String = cdnSign(mediaCardObjectKey(mediaAssetId))

    /** The only path to the CDN signer: a public rendition key, or a refusal. */
    internal fun cdnSign(objectKey: String): String {
        require(MediaCachePolicy.forObjectKey(objectKey) == MediaCachePolicy.PUBLIC_RENDITION) { "Only public renditions may be CDN-signed" }
        return signedUrlFactory.sign(baseUrl = "$normalizedBaseUrl/$objectKey", ttl = ttl).url
    }
}
