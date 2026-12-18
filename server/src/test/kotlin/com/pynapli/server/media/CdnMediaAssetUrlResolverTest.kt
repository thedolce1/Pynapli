package com.pynapli.server.media

import com.google.auth.oauth2.ServiceAccountCredentials
import com.pynapli.server.dependencies.gcsMediaAssetUrlResolver
import com.pynapli.server.psync.MediaUrlRendition
import com.pynapli.server.psync.MediaUrlTarget
import com.pynapli.server.psync.mediaUrlTargetOrNull
import com.pynapli.server.testsupport.testServerConfig
import java.net.URI
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Cloud CDN caches the response to any validly signed request whatever the object's Cache-Control, so
 * only the two public renditions may ever be CDN-signed; originals and every private object stay on
 * direct GCS V4 signed URLs even with delivery "cdn".
 */
class CdnMediaAssetUrlResolverTest {
    private val fixedClock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC)
    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val gcsFactory =
        GcsV4SignedUrlFactory(
            credentials =
                ServiceAccountCredentials
                    .newBuilder()
                    .setClientEmail("media-signer@pynapli-prod.iam.gserviceaccount.com")
                    .setPrivateKey(keyPair.private)
                    .setPrivateKeyId("test-key-id")
                    .setProjectId("pynapli-prod")
                    .build(),
            region = "auto",
            clock = fixedClock,
        )
    private val cdnKey = Base64.getUrlEncoder().encodeToString(ByteArray(16) { (it + 1).toByte() })
    private val direct = GcsV4MediaAssetUrlResolver(storageBucket = "pynapli-prod-media", signedUrlFactory = gcsFactory)
    private val resolver =
        CdnMediaAssetUrlResolver(
            cdnBaseUrl = "https://media.pynapli.com",
            signedUrlFactory = CdnSignedUrlFactory(keyName = "pynapli-media-key", base64UrlKey = cdnKey, clock = fixedClock),
            direct = direct,
        )
    private val id = UUID.fromString("11111111-2222-3333-4444-555555555555")
    private val signedQuery = Regex("""\?Expires=\d+&KeyName=pynapli-media-key&Signature=[A-Za-z0-9_=-]+$""")

    @Test
    fun thumbnailAndCardAreCdnSignedAtExactlyTheirObjectKeys() {
        val thumb = resolver.thumbnailContentUrl(id)
        val card = resolver.cardContentUrl(id)

        assertTrue(thumb.startsWith("https://media.pynapli.com/media/$id/v1-thumb-480.jpg?"), thumb)
        assertTrue(signedQuery.containsMatchIn(thumb), thumb)
        assertEquals("/" + mediaThumbnailObjectKey(id), URI(thumb).path)
        assertTrue(card.startsWith("https://media.pynapli.com/media/$id/v1-card-1080.jpg?"), card)
        assertTrue(signedQuery.containsMatchIn(card), card)
        assertEquals("/" + mediaCardObjectKey(id), URI(card).path)
        // The Psync deck refresh reads them back by rendition.
        assertEquals(MediaUrlRendition.THUMBNAIL, thumb.mediaUrlTargetOrNull()?.rendition)
        assertEquals(MediaUrlRendition.CARD, card.mediaUrlTargetOrNull()?.rendition)
    }

    @Test
    fun theOriginalIsADirectGcsUrlAndNeverTheCdn() {
        val original = resolver.publicContentUrl(id)!!

        assertEquals("storage.googleapis.com", URI(original).host)
        assertTrue(original.startsWith("https://storage.googleapis.com/pynapli-prod-media/media/$id?"), original)
        assertTrue("media.pynapli.com" !in original, original)
        assertEquals(MediaUrlTarget(id, MediaUrlRendition.ORIGINAL), original.mediaUrlTargetOrNull())
    }

    @Test
    fun privateAlbumAndChatRenditionsStayDirectGcsUrlsUnderCdnDelivery() {
        // Slice 3: not overridden by the CDN resolver, so exactly what the direct resolver signs.
        val thumb = resolver.privateThumbnailContentUrl(id)!!
        val view = resolver.privateViewContentUrl(id)!!

        assertEquals(direct.privateThumbnailContentUrl(id), thumb)
        assertEquals(direct.privateViewContentUrl(id), view)
        assertTrue(thumb.startsWith("https://storage.googleapis.com/pynapli-prod-media/media/$id/v1-private-thumb-480.jpg?"), thumb)
        assertTrue(view.startsWith("https://storage.googleapis.com/pynapli-prod-media/media/$id/v1-private-1080.jpg?"), view)
        listOf(thumb, view).forEach { assertTrue("media.pynapli.com" !in it, it) }
        assertFailsWith<IllegalArgumentException> { resolver.cdnSign(mediaPrivateViewObjectKey(id)) }
    }

    @Test
    fun noPrivateKeyCanBeCdnSigned() {
        listOf("media/$id", "uploads/$id", "media/$id/v1-private-thumb-480.jpg", "media/$id/v1-thumb-480.jpg/../x").forEach { key ->
            assertFailsWith<IllegalArgumentException>(key) { resolver.cdnSign(key) }
        }
    }

    @Test
    fun cdnDeliveryServesRenditionsFromTheCdnAndOriginalsFromGcs() {
        val config =
            testServerConfig().copy(
                mediaStorageProvider = "gcs",
                mediaStorageBucket = "pynapli-prod-media",
                mediaDeliveryProvider = "cdn",
                mediaCdnBaseUrl = "https://media.pynapli.com",
                mediaCdnSigningKeyName = "pynapli-media-key",
                mediaCdnSigningKeyBase64Url = cdnKey,
            )
        val wired = gcsMediaAssetUrlResolver(config, gcsFactory)

        assertEquals("media.pynapli.com", URI(wired.thumbnailContentUrl(id)!!).host)
        assertEquals("media.pynapli.com", URI(wired.cardContentUrl(id)!!).host)
        assertEquals("storage.googleapis.com", URI(wired.publicContentUrl(id)!!).host)
    }

    @Test
    fun signedGcsDeliveryServesEverythingFromGcs() {
        val config =
            testServerConfig().copy(
                mediaStorageProvider = "gcs",
                mediaStorageBucket = "pynapli-prod-media",
                mediaDeliveryProvider = "signed_gcs",
                // Even with CDN settings present, signed_gcs never touches the CDN.
                mediaCdnBaseUrl = "https://media.pynapli.com",
                mediaCdnSigningKeyName = "pynapli-media-key",
                mediaCdnSigningKeyBase64Url = cdnKey,
            )
        val wired = gcsMediaAssetUrlResolver(config, gcsFactory)

        assertIs<GcsV4MediaAssetUrlResolver>(wired)
        listOf(wired.publicContentUrl(id), wired.thumbnailContentUrl(id), wired.cardContentUrl(id)).forEach { url ->
            assertEquals("storage.googleapis.com", URI(url).host)
        }
    }
}
