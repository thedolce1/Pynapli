package com.pynapli.server.psync

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.SwipeCardDto
import io.kotest.core.spec.style.StringSpec
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PsyncCardPhotoRefreshTest :
    StringSpec({
        val cover = UUID.randomUUID()
        val second = UUID.randomUUID()
        val partnerThumb = UUID.randomUUID()
        val resolver =
            object : MediaAssetUrlResolver {
                override fun publicContentUrl(mediaAssetId: UUID): String = "https://cdn.test/media/$mediaAssetId?sig=fresh"
            }

        "the asset id is recovered from every resolver URL shape" {
            assertEquals(cover, "http://10.0.2.2:8080/v1/media/uploads/local/$cover".mediaAssetIdOrNull())
            assertEquals(cover, "https://storage.googleapis.com/bucket/media/$cover?X-Goog-Signature=abc&X-Goog-Expires=900".mediaAssetIdOrNull())
            assertEquals(cover, "https://cdn.pynapli.test/media/$cover?Expires=1&KeyName=k&Signature=s".mediaAssetIdOrNull())
            assertNull("https://example.test/avatar.png".mediaAssetIdOrNull())
            assertEquals(cover, "https://cdn.pynapli.test/media/$cover/v1-card-1080.jpg?Expires=1".mediaAssetIdOrNull())
            assertEquals(cover, "http://10.0.2.2:8080/v1/media/uploads/local/$cover/thumb".mediaAssetIdOrNull())
            assertEquals(MediaUrlRendition.CARD, "http://10.0.2.2:8080/v1/media/uploads/local/$cover/card".mediaUrlTargetOrNull()?.rendition)
            assertNull("https://example.test/not-a-uuid/card".mediaAssetIdOrNull())
        }

        "a snapshot card gets freshly issued photo URLs for the cover, the carousel and the partner" {
            val stale =
                SwipeCardDto(
                    userId = UUID.randomUUID().toString(),
                    displayName = "Sam",
                    rankToken = "rank",
                    photoUrl = "https://storage.googleapis.com/bucket/media/$cover?X-Goog-Signature=old",
                    photoUrls =
                        listOf(
                            "https://storage.googleapis.com/bucket/media/$cover?X-Goog-Signature=old",
                            "https://storage.googleapis.com/bucket/media/$second?X-Goog-Signature=old",
                        ),
                    linkedPartner =
                        LinkedPartnerMiniDto(
                            userId = UUID.randomUUID().toString(),
                            thumbnailUrl = "https://storage.googleapis.com/bucket/media/$partnerThumb?X-Goog-Signature=old",
                        ),
                )

            val fresh = stale.withFreshPhotoUrls(resolver)

            assertEquals("https://cdn.test/media/$cover?sig=fresh", fresh.photoUrl)
            assertEquals(
                listOf("https://cdn.test/media/$cover?sig=fresh", "https://cdn.test/media/$second?sig=fresh"),
                fresh.photoUrls,
            )
            assertEquals("https://cdn.test/media/$partnerThumb?sig=fresh", fresh.linkedPartner?.thumbnailUrl)
        }

        "a rendition URL keeps its rendition and its key when re-issued (S2-5b)" {
            val renditions =
                object : MediaAssetUrlResolver {
                    override fun publicContentUrl(mediaAssetId: UUID): String = "https://cdn.test/media/$mediaAssetId?sig=fresh"

                    override fun cardContentUrl(mediaAssetId: UUID): String = "https://cdn.test/media/$mediaAssetId/v1-card-1080.jpg?sig=fresh"

                    override fun thumbnailContentUrl(mediaAssetId: UUID): String = "https://cdn.test/media/$mediaAssetId/v1-thumb-480.jpg?sig=fresh"
                }
            val stale =
                SwipeCardDto(
                    userId = UUID.randomUUID().toString(),
                    displayName = "Sam",
                    rankToken = "rank",
                    photoUrl = "https://storage.googleapis.com/bucket/media/$cover/v1-card-1080.jpg?X-Goog-Signature=old",
                    photoUrls =
                        listOf(
                            "https://storage.googleapis.com/bucket/media/$cover/v1-card-1080.jpg?X-Goog-Signature=old",
                            "https://storage.googleapis.com/bucket/media/$second?X-Goog-Signature=old",
                        ),
                    photoCacheKeys = listOf("$cover:v1-card-1080", "$second:orig"),
                    linkedPartner =
                        LinkedPartnerMiniDto(
                            userId = UUID.randomUUID().toString(),
                            thumbnailUrl = "http://10.0.2.2:8080/v1/media/uploads/local/$partnerThumb/thumb",
                            thumbnailCacheKey = "$partnerThumb:v1-thumb-480",
                        ),
                )

            val fresh = stale.withFreshPhotoUrls(renditions)

            assertEquals("https://cdn.test/media/$cover/v1-card-1080.jpg?sig=fresh", fresh.photoUrl)
            assertEquals(
                listOf("https://cdn.test/media/$cover/v1-card-1080.jpg?sig=fresh", "https://cdn.test/media/$second?sig=fresh"),
                fresh.photoUrls,
            )
            assertEquals(listOf("$cover:v1-card-1080", "$second:orig"), fresh.photoCacheKeys)
            assertEquals("https://cdn.test/media/$partnerThumb/v1-thumb-480.jpg?sig=fresh", fresh.linkedPartner?.thumbnailUrl)
            assertEquals("$partnerThumb:v1-thumb-480", fresh.linkedPartner?.thumbnailCacheKey)
        }

        "a rendition the resolver can't issue falls back to the original with the original's key" {
            val stale =
                SwipeCardDto(
                    userId = UUID.randomUUID().toString(),
                    displayName = "Sam",
                    rankToken = "rank",
                    photoUrl = "http://10.0.2.2:8080/v1/media/uploads/local/$cover/card",
                    photoUrls = listOf("http://10.0.2.2:8080/v1/media/uploads/local/$cover/card"),
                    photoCacheKeys = listOf("$cover:v1-card-1080"),
                )

            // This resolver has no card route.
            val fresh = stale.withFreshPhotoUrls(resolver)

            assertEquals(listOf("https://cdn.test/media/$cover?sig=fresh"), fresh.photoUrls)
            assertEquals(listOf("$cover:orig"), fresh.photoCacheKeys)
        }

        "an unrecognised URL and a missing resolver leave the card untouched" {
            val card = SwipeCardDto(userId = "u", displayName = "Sam", rankToken = "rank", photoUrl = "https://example.test/avatar.png")
            assertEquals(card, card.withFreshPhotoUrls(resolver))
            assertEquals(card, card.withFreshPhotoUrls(null))
        }
    })
