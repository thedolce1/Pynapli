package com.pynapli.server.psync

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaCardRenditions
import com.pynapli.server.media.MediaThumbnails
import com.pynapli.shared.network.dto.SwipeCardDto
import java.util.UUID

/*
 * A Psync deck is a snapshot taken once when the session starts, but in production its photo URLs
 * are short-lived signed links (15 minutes). A session can run for hours and be resumed the next
 * day, so the URLs stored in the snapshot go dead long before the deck does. Every deck read
 * therefore re-issues them.
 *
 * Every resolver (local, GCS V4, Cloud CDN) names the asset in the path: the original ends in the
 * asset id; a server-made rendition ends in `{assetId}/v1-card-1080.jpg` / `{assetId}/v1-thumb-480.jpg`
 * (GCS, CDN) or `{assetId}/card` / `{assetId}/thumb` (local). The id AND the rendition are recovered
 * from the stored URL rather than widening the snapshot format, and the same rendition is re-issued,
 * so a cache key next to the URL keeps naming the bytes it is served with (S2-5b).
 */

/** This card with freshly issued photo URLs. A URL whose asset id can't be recovered is kept as is. */
internal fun SwipeCardDto.withFreshPhotoUrls(resolver: MediaAssetUrlResolver?): SwipeCardDto {
    if (resolver == null) return this
    val keysAligned = photoCacheKeys.size == photoUrls.size
    val fresh = photoUrls.map { it.reissuedBy(resolver) }
    val partnerFresh = linkedPartner?.thumbnailUrl?.reissuedBy(resolver)
    return copy(
        photoUrl = photoUrl?.reissuedBy(resolver)?.url,
        photoUrls = fresh.map { it.url },
        photoCacheKeys =
            if (keysAligned) {
                photoCacheKeys.mapIndexed { index, key -> fresh[index].keyFor(key) }
            } else {
                photoCacheKeys
            },
        linkedPartner =
            linkedPartner?.let { partner ->
                partner.copy(
                    thumbnailUrl = partnerFresh?.url ?: partner.thumbnailUrl,
                    thumbnailCacheKey = partner.thumbnailCacheKey?.let { key -> partnerFresh?.keyFor(key) ?: key },
                )
            },
    )
}

/** A re-issued URL; [originalAssetId] is set when a rendition could not be re-issued and the original was. */
private class Reissued(
    val url: String,
    val originalAssetId: UUID? = null,
) {
    /** The stored key, or the original's key when the URL fell back to the original. */
    fun keyFor(storedKey: String): String = originalAssetId?.let(MediaThumbnails::originalCacheKey) ?: storedKey
}

private fun String.reissuedBy(resolver: MediaAssetUrlResolver): Reissued {
    val target = mediaUrlTargetOrNull() ?: return Reissued(this)
    val id = target.mediaAssetId
    val rendition =
        when (target.rendition) {
            MediaUrlRendition.ORIGINAL -> return Reissued(resolver.publicContentUrl(id) ?: this)
            MediaUrlRendition.CARD -> resolver.cardContentUrl(id)
            MediaUrlRendition.THUMBNAIL -> resolver.thumbnailContentUrl(id)
        }
    if (rendition != null) return Reissued(rendition)
    // This resolver can't serve the rendition: the original, with the original's key.
    val original = resolver.publicContentUrl(id) ?: return Reissued(this)
    return Reissued(original, originalAssetId = id)
}

internal enum class MediaUrlRendition { ORIGINAL, CARD, THUMBNAIL }

internal data class MediaUrlTarget(
    val mediaAssetId: UUID,
    val rendition: MediaUrlRendition,
)

/** The media asset id and rendition a resolver-issued URL points at, ignoring any query. */
internal fun String.mediaUrlTargetOrNull(): MediaUrlTarget? {
    val segments = substringBefore('?').substringBefore('#').trimEnd('/').split('/')
    val last = segments.lastOrNull() ?: return null
    last.toUuidOrNull()?.let { return MediaUrlTarget(it, MediaUrlRendition.ORIGINAL) }
    val rendition =
        when (last) {
            "card", "${MediaCardRenditions.VARIANT}.jpg" -> MediaUrlRendition.CARD
            "thumb", "${MediaThumbnails.VARIANT}.jpg" -> MediaUrlRendition.THUMBNAIL
            else -> return null
        }
    val id = segments.getOrNull(segments.size - 2)?.toUuidOrNull() ?: return null
    return MediaUrlTarget(id, rendition)
}

/** The media asset id a resolver-issued URL points at (original or rendition), ignoring any query. */
internal fun String.mediaAssetIdOrNull(): UUID? = mediaUrlTargetOrNull()?.mediaAssetId

private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()
