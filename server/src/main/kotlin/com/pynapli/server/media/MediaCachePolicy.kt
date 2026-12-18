package com.pynapli.server.media

/**
 * The `Cache-Control` metadata every object the server writes to the media bucket is stored with.
 * GCS and Cloud CDN serve it back on reads, so it decides what a browser, the CDN or any other cache
 * may keep. The signature on the URL stays the access gate either way; this only decides caching.
 *
 * Only the two derived public renditions of an approved public profile photo, the Grid thumbnail
 * ([mediaThumbnailObjectKey]) and the card rendition ([mediaCardObjectKey]), are [PUBLIC_RENDITION]:
 * their bytes never change (a recipe change bumps "v1"), so caches may keep them. Everything else is
 * [PRIVATE]: originals of every album kind (profile originals included), private album and chat
 * photos, selfies, videos, any future rendition, and any key this rule does not recognise. Default
 * deny: a key is public only if it is EXACTLY one of those two keys for a lowercase UUID.
 *
 * `scripts/gcs-media-cache-backfill.ps1` applies the same rule to objects already in the bucket; keep
 * the two in step.
 */
object MediaCachePolicy {
    const val PUBLIC_RENDITION: String = "public, max-age=2592000, immutable"
    const val PRIVATE: String = "private, no-store"

    private val publicRenditionKey =
        Regex(
            "media/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/" +
                "(${Regex.escape(MediaThumbnails.VARIANT)}|${Regex.escape(MediaCardRenditions.VARIANT)})\\.jpg",
        )

    /** [PUBLIC_RENDITION] for a thumbnail or card key, [PRIVATE] for anything else. */
    fun forObjectKey(objectKey: String): String = if (publicRenditionKey.matches(objectKey)) PUBLIC_RENDITION else PRIVATE
}
