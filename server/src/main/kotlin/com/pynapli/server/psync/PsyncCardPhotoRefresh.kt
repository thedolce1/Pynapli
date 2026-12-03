package com.pynapli.server.psync

import com.pynapli.server.media.EligibleRenditions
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
 *
 * The snapshot never outranks the photo's current state (S2-5b review): before re-issuing, the deck
 * read looks up which stored photos are still approved, live public profile photos and which of their
 * renditions are still ready, in one query for the whole deck. A photo held, rejected, removed or
 * deleted since the deal comes off the card; a rendition retired since falls back to the original.
 */

/**
 * This card with freshly issued photo URLs. A URL whose asset id can't be recovered is kept as is.
 *
 * [status] (S2-5b review) is one lookup over [storedPhotoAssetIds] of every card in the deck read: a
 * stored photo that is no longer an approved, live public profile photo comes off the card (URLs and
 * keys stay index-aligned, and [SwipeCardDto.photoUrl] becomes the new first URL); a stored rendition
 * that is no longer ready falls back to the original with the original's key. Null (no repository
 * wired) re-issues every stored photo as before.
 */
internal fun SwipeCardDto.withFreshPhotoUrls(
    resolver: MediaAssetUrlResolver?,
    status: EligibleRenditions? = null,
): SwipeCardDto {
    if (resolver == null) return this
    val keysAligned = photoCacheKeys.size == photoUrls.size
    // Null = dropped (no longer eligible); kept entries keep their stored index for the key.
    val fresh = photoUrls.mapIndexedNotNull { index, url -> url.reissuedBy(resolver, status)?.let { index to it } }
    val freshUrls = fresh.map { (_, reissued) -> reissued.url }
    return copy(
        // The cover is the first photo; a card with no list (older snapshots) refreshes its cover alone.
        photoUrl = if (photoUrls.isNotEmpty()) freshUrls.firstOrNull() else photoUrl?.reissuedBy(resolver, status)?.url,
        photoUrls = freshUrls,
        // Misaligned stored keys name nobody's bytes for sure: send none rather than stale ones.
        photoCacheKeys = if (keysAligned) fresh.map { (index, reissued) -> reissued.keyFor(photoCacheKeys[index]) } else emptyList(),
        photoThumbnailCacheKey =
            if (status == null) {
                photoThumbnailCacheKey
            } else {
                // The placeholder names the (possibly new) cover's Grid thumbnail, when it is ready.
                freshUrls
                    .firstOrNull()
                    ?.mediaAssetIdOrNull()
                    ?.takeIf { it in status.ready.thumbnails }
                    ?.let(MediaThumbnails::thumbnailCacheKey)
            },
        linkedPartner =
            linkedPartner?.let { partner ->
                val stored = partner.thumbnailUrl ?: return@let partner
                val reissued =
                    stored.reissuedBy(resolver, status)
                        // The partner's photo is no longer showable: the mini stays, without a photo.
                        ?: return@let partner.copy(thumbnailUrl = null, thumbnailCacheKey = null)
                partner.copy(
                    thumbnailUrl = reissued.url,
                    thumbnailCacheKey = partner.thumbnailCacheKey?.let(reissued::keyFor) ?: reissued.fallbackKey,
                )
            },
    )
}

/** Every media asset id this card's stored URLs point at (cover, carousel, partner mini). */
internal fun SwipeCardDto.storedPhotoAssetIds(): Set<UUID> =
    buildSet {
        photoUrl?.mediaAssetIdOrNull()?.let(::add)
        photoUrls.forEach { url -> url.mediaAssetIdOrNull()?.let(::add) }
        linkedPartner?.thumbnailUrl?.mediaAssetIdOrNull()?.let(::add)
    }

/** A re-issued URL; [originalAssetId] is set when a rendition could not be re-issued and the original was. */
private class Reissued(
    val url: String,
    val originalAssetId: UUID? = null,
) {
    /** The stored key, or the original's key when the URL fell back to the original. */
    fun keyFor(storedKey: String): String = originalAssetId?.let(MediaThumbnails::originalCacheKey) ?: storedKey

    /** The key to send when none was stored: only a fallback to the original has one to name. */
    val fallbackKey: String? get() = originalAssetId?.let(MediaThumbnails::originalCacheKey)
}

/** Null when [status] says the photo is no longer eligible (it comes off the card). */
private fun String.reissuedBy(
    resolver: MediaAssetUrlResolver,
    status: EligibleRenditions?,
): Reissued? {
    val target = mediaUrlTargetOrNull() ?: return Reissued(this)
    val id = target.mediaAssetId
    if (status != null && id !in status.eligible) return null
    val rendition =
        when (target.rendition) {
            MediaUrlRendition.ORIGINAL -> return Reissued(resolver.publicContentUrl(id) ?: this)
            MediaUrlRendition.CARD -> if (status == null || id in status.ready.cards) resolver.cardContentUrl(id) else null
            MediaUrlRendition.THUMBNAIL -> if (status == null || id in status.ready.thumbnails) resolver.thumbnailContentUrl(id) else null
        }
    if (rendition != null) return Reissued(rendition)
    // Not ready any more, or this resolver can't serve the rendition: the original, with the original's key.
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
