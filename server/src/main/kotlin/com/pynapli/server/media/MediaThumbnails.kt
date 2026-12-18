package com.pynapli.server.media

import java.util.UUID

/**
 * Grid thumbnails (G2-2, GRID_IMPLEMENTATION_SPEC "Image Loading"): one server-made variant per
 * approved public profile photo.
 *
 * Size: longest side [MAX_EDGE_PX] = 480 px. A Grid tile is a ~120-145 dp square (3 columns on a
 * 360-430 dp phone), i.e. ~360-435 px at 3x, and it crops the photo to a square, so what matters is
 * the SHORT side after scaling. App uploads are mostly 3:4 portraits: at 480 the short side is 360 px
 * (a 3x tile on a 360 dp phone, ~2.5x on the widest), at 384 it would be 288 px, visibly soft on 3x
 * screens. 480 is the top of the 320-480 range, still ~1/5 of the 1080 px original's pixels.
 *
 * JPEG quality [JPEG_QUALITY] (0.80), EXIF stripped (orientation applied first), see
 * [ThumbnailRenderer]. Stored at [mediaThumbnailObjectKey] in the same bucket/provider as the
 * original, so the same signature scheme guards it.
 */
object MediaThumbnails {
    /** The only variant today. Bump the "v1" when the recipe changes, so caches never mix recipes. */
    const val VARIANT: String = "v1-thumb-480"
    const val MAX_EDGE_PX: Int = 480
    const val JPEG_QUALITY: Float = 0.80f
    const val CONTENT_TYPE: String = "image/jpeg"

    // Stable cache identity (G2-2 ticket 2). It names the BYTES, never grants access: the signed URL
    // next to it still does that, and a key alone fetches nothing.
    fun thumbnailCacheKey(mediaAssetId: UUID): String = "$mediaAssetId:$VARIANT"

    fun originalCacheKey(mediaAssetId: UUID): String = "$mediaAssetId:orig"
}

/** `media/{assetId}/v1-thumb-480.jpg`: next to the original at `media/{assetId}` (flat GCS namespace). */
internal fun mediaThumbnailObjectKey(mediaAssetId: UUID): String = "${mediaObjectKey(mediaAssetId)}/${MediaThumbnails.VARIANT}.jpg"

/**
 * Card-size rendition (S2-5b, GRID_IMPLEMENTATION_SPEC "Image Loading"): the full-size public
 * profile-photo surfaces (the Swipe card, the shared profile pager) load this instead of the
 * original. Made by the same job and from the same read of the original as the Grid thumbnail
 * ([MediaThumbnailService]), under the same eligibility rules, and retired with it.
 *
 * Size: longest side [MAX_EDGE_PX] = 1080 px, never upscaled (a smaller original is re-encoded at its
 * own size). That is the app's own upload crop and a full-bleed card on a ~360-430 dp phone at ~2.5-3x,
 * while an original from any other path can be up to 15 MB. JPEG quality [JPEG_QUALITY] (0.82): the
 * app uploads at q90, which is heavier than a card needs. EXIF stripped after the orientation is
 * applied ([ThumbnailRenderer]). Stored at [mediaCardObjectKey] next to the thumbnail, in the same
 * bucket/provider, so the same signature scheme guards it.
 */
object MediaCardRenditions {
    /** Bump the "v1" when the recipe changes, so caches never mix recipes. */
    const val VARIANT: String = "v1-card-1080"
    const val MAX_EDGE_PX: Int = 1080
    const val JPEG_QUALITY: Float = 0.82f

    /** Names the BYTES, never grants access (exactly like [MediaThumbnails.thumbnailCacheKey]). */
    fun cardCacheKey(mediaAssetId: UUID): String = "$mediaAssetId:$VARIANT"
}

/** `media/{assetId}/v1-card-1080.jpg`: next to the thumbnail. */
internal fun mediaCardObjectKey(mediaAssetId: UUID): String = "${mediaObjectKey(mediaAssetId)}/${MediaCardRenditions.VARIANT}.jpg"

/**
 * Private renditions (media delivery slice 3): a private album photo or a chat photo gets two
 * server-made copies, so a viewer never downloads the full-size original:
 *
 * - [THUMB_VARIANT]: longest side [THUMB_MAX_EDGE_PX] = 480 px, JPEG [THUMB_JPEG_QUALITY], for the
 *   private album grid and the chat bubble.
 * - [VIEW_VARIANT]: longest side [VIEW_MAX_EDGE_PX] = 1080 px (never upscaled), JPEG [VIEW_JPEG_QUALITY],
 *   the full-size copy a viewer gets. The original stays owner-only once this copy exists.
 *
 * Made by [StoredMediaContentVerifier] from the same decode as the clean copy (EXIF stripped after the
 * orientation is applied, [ThumbnailRenderer]); assets verified before that are filled in by
 * [MediaPrivateRenditionWorker]. Stored next to the original with `private, no-store`
 * ([MediaCachePolicy]) and only ever served through direct short-lived signed URLs, never the CDN.
 * Separate names from the public variants, so the public sweep ([MediaThumbnailService]) never sees them.
 */
object MediaPrivateRenditions {
    /** Bump the "v1" when a recipe changes, so caches never mix recipes. */
    const val THUMB_VARIANT: String = "v1-private-thumb-480"
    const val THUMB_MAX_EDGE_PX: Int = 480
    const val THUMB_JPEG_QUALITY: Float = 0.80f
    const val VIEW_VARIANT: String = "v1-private-1080"
    const val VIEW_MAX_EDGE_PX: Int = 1080
    const val VIEW_JPEG_QUALITY: Float = 0.82f
    const val CONTENT_TYPE: String = "image/jpeg"

    /** The `intended_album_kind`s that get private renditions: private album photos and chat photos. */
    val ALBUM_KINDS: Set<String> = setOf("private", "message")
}

/** `media/{assetId}/v1-private-thumb-480.jpg`: next to the original. */
internal fun mediaPrivateThumbnailObjectKey(mediaAssetId: UUID): String = "${mediaObjectKey(mediaAssetId)}/${MediaPrivateRenditions.THUMB_VARIANT}.jpg"

/** `media/{assetId}/v1-private-1080.jpg`: next to the original. */
internal fun mediaPrivateViewObjectKey(mediaAssetId: UUID): String = "${mediaObjectKey(mediaAssetId)}/${MediaPrivateRenditions.VIEW_VARIANT}.jpg"
