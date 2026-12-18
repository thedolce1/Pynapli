package com.pynapli.server.media

import com.google.auth.oauth2.ServiceAccountCredentials
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GcsV4SignedUrlFactoryTest {
    private val fixedClock = Clock.fixed(Instant.parse("2026-05-31T12:00:00Z"), ZoneOffset.UTC)
    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val credentials: ServiceAccountCredentials =
        ServiceAccountCredentials
            .newBuilder()
            .setClientEmail("media-signer@pynapli-prod.iam.gserviceaccount.com")
            .setPrivateKey(keyPair.private)
            .setPrivateKeyId("test-key-id")
            .setProjectId("pynapli-prod")
            .build()

    private fun factory() =
        GcsV4SignedUrlFactory(
            credentials = credentials,
            region = "auto",
            clock = fixedClock,
        )

    @Test
    fun signedUrlHasV4StructureAndDeterministicQueryParams() {
        val signed =
            factory().sign(
                method = "PUT",
                bucket = "pynapli-prod-media",
                objectKey = "users/abc/private/asset-1.jpg",
                ttl = Duration.ofMinutes(10),
            )

        assertTrue(
            signed.url.startsWith("https://storage.googleapis.com/pynapli-prod-media/users/abc/private/asset-1.jpg?"),
            "unexpected base URL: ${signed.url}",
        )
        assertTrue(signed.url.contains("X-Goog-Algorithm=GOOG4-RSA-SHA256"), signed.url)
        assertTrue(signed.url.contains("X-Goog-Date=20260531T120000Z"), signed.url)
        assertTrue(signed.url.contains("X-Goog-Expires=600"), signed.url)
        assertTrue(signed.url.contains("X-Goog-SignedHeaders=host"), signed.url)
        // Credential scope is URL-encoded ("/" -> %2F) and dated.
        assertTrue(
            signed.url.contains(
                "X-Goog-Credential=media-signer%40pynapli-prod.iam.gserviceaccount.com%2F20260531%2Fauto%2Fstorage%2Fgoog4_request",
            ),
            signed.url,
        )
        assertTrue(Regex("&X-Goog-Signature=[0-9a-f]+$").containsMatchIn(signed.url), signed.url)
        assertEquals(fixedClock.instant().epochSecond + 600, signed.expiresAtEpochSeconds)
    }

    @Test
    fun signatureVerifiesAgainstPublicKeyOverReconstructedStringToSign() {
        val signed =
            factory().sign(
                method = "PUT",
                bucket = "pynapli-prod-media",
                objectKey = "users/abc/private/asset-1.jpg",
                ttl = Duration.ofMinutes(10),
            )

        // Split the produced URL back into its parts.
        val (base, fullQuery) = signed.url.removePrefix("https://storage.googleapis.com").split("?", limit = 2)
        val signatureMarker = "&X-Goog-Signature="
        val canonicalQuery = fullQuery.substringBefore(signatureMarker)
        val signatureHex = fullQuery.substringAfter(signatureMarker)

        val timestamp = "20260531T120000Z"
        val credentialScope = "20260531/auto/storage/goog4_request"

        // Reconstruct the canonical request + string-to-sign from the URL output (independent oracle).
        val canonicalRequest =
            listOf(
                "PUT",
                base,
                canonicalQuery,
                "host:storage.googleapis.com\n",
                "host",
                "UNSIGNED-PAYLOAD",
            ).joinToString("\n")
        val canonicalRequestHashHex =
            MessageDigest
                .getInstance("SHA-256")
                .digest(canonicalRequest.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val stringToSign =
            listOf(
                "GOOG4-RSA-SHA256",
                timestamp,
                credentialScope,
                canonicalRequestHashHex,
            ).joinToString("\n")

        val verifier =
            Signature.getInstance("SHA256withRSA").apply {
                initVerify(keyPair.public)
                update(stringToSign.toByteArray(StandardCharsets.UTF_8))
            }
        assertTrue(
            verifier.verify(signatureHex.hexToByteArray()),
            "V4 signature did not verify over the reconstructed string-to-sign",
        )
    }

    @Test
    fun uploadUrlSignsTheCreateOnlyPreconditionAndHandsItToTheClient() {
        // Review finding: a 15-minute PUT URL could overwrite screened bytes. The upload URL now
        // signs x-goog-if-generation-match: 0 (GCS requires x-goog-* headers to be signed when sent).
        val destination =
            GcsV4MediaUploadSigner(storageBucket = "pynapli-prod-media", signedUrlFactory = factory())
                .createUploadDestination(
                    ownerUserId = java.util.UUID.randomUUID(),
                    mediaAssetId = java.util.UUID.fromString("30000000-0000-0000-0000-000000000001"),
                    albumKind = "profile",
                    contentType = "image/jpeg",
                )

        // Unstaged: the PUT writes the served key, so it also stores Cache-Control (MediaCachePolicy).
        assertTrue(
            destination.uploadUrl.contains(
                "X-Goog-SignedHeaders=cache-control%3Bcontent-type%3Bhost%3Bx-goog-content-length-range%3Bx-goog-if-generation-match",
            ),
            destination.uploadUrl,
        )
        assertEquals("0", destination.uploadHeaders["x-goog-if-generation-match"])
        assertEquals("image/jpeg", destination.uploadHeaders["Content-Type"])
        assertEquals(MediaCachePolicy.PRIVATE, destination.uploadHeaders["Cache-Control"])
        val signed = "cache-control;content-type;host;x-goog-content-length-range;x-goog-if-generation-match"
        val rest =
            "content-type:image/jpeg\nhost:storage.googleapis.com\n" +
                "x-goog-content-length-range:1,${com.pynapli.shared.network.dto.MEDIA_IMAGE_MAX_BYTES}\nx-goog-if-generation-match:0\n"
        assertTrue(
            verifies(destination.uploadUrl, canonicalHeaders = "cache-control:private, no-store\n$rest", signedHeaders = signed),
            "the signature must cover the precondition, content type, size range and Cache-Control",
        )
        // A client that swaps in a public Cache-Control no longer matches the signature.
        assertTrue(!verifies(destination.uploadUrl, canonicalHeaders = "cache-control:${MediaCachePolicy.PUBLIC_RENDITION}\n$rest", signedHeaders = signed))
        // A client that drops the headers no longer matches the signature.
        assertTrue(!verifies(destination.uploadUrl, canonicalHeaders = "host:storage.googleapis.com\n", signedHeaders = "host"))
    }

    @Test
    fun sec3UploadUrlBindsContentTypeAndSizeRangeAndStagesImagesOffTheServedKey() {
        val assetId = java.util.UUID.fromString("30000000-0000-0000-0000-000000000002")
        val destination =
            GcsV4MediaUploadSigner(storageBucket = "pynapli-prod-media", signedUrlFactory = factory())
                .createUploadDestination(
                    MediaUploadSpec(
                        ownerUserId = java.util.UUID.randomUUID(),
                        mediaAssetId = assetId,
                        albumKind = "private",
                        contentType = "image/png",
                        maxBytes = 1_000,
                        staged = true,
                    ),
                )

        assertEquals("image/png", destination.uploadHeaders["Content-Type"])
        assertEquals("1,1000", destination.uploadHeaders["x-goog-content-length-range"])
        // The staging key is never served: no Cache-Control is signed or sent for it.
        assertEquals(null, destination.uploadHeaders["Cache-Control"])
        // The PUT goes to the private staging key; the row keeps the served key.
        assertTrue(destination.uploadUrl.contains("/pynapli-prod-media/uploads/$assetId?"), destination.uploadUrl)
        assertEquals("uploads/$assetId", destination.uploadObjectKey)
        assertEquals("media/$assetId", destination.storageObjectKey)
        val signed = "content-type;host;x-goog-content-length-range;x-goog-if-generation-match"
        assertTrue(
            verifies(
                destination.uploadUrl,
                canonicalHeaders = "content-type:image/png\nhost:storage.googleapis.com\nx-goog-content-length-range:1,1000\nx-goog-if-generation-match:0\n",
                signedHeaders = signed,
            ),
        )
        // Another Content-Type (text/html) or a wider size range no longer matches the signature.
        assertTrue(
            !verifies(
                destination.uploadUrl,
                canonicalHeaders = "content-type:text/html\nhost:storage.googleapis.com\nx-goog-content-length-range:1,1000\nx-goog-if-generation-match:0\n",
                signedHeaders = signed,
            ),
        )
        assertTrue(
            !verifies(
                destination.uploadUrl,
                canonicalHeaders = "content-type:image/png\nhost:storage.googleapis.com\nx-goog-content-length-range:1,999999999\nx-goog-if-generation-match:0\n",
                signedHeaders = signed,
            ),
        )
    }

    @Test
    fun downloadUrlsStillSignHostOnly() {
        val signed = factory().sign(method = "GET", bucket = "b", objectKey = "media/x", ttl = Duration.ofMinutes(5))
        assertTrue(signed.url.contains("X-Goog-SignedHeaders=host&"), signed.url)
    }

    private fun verifies(
        url: String,
        canonicalHeaders: String,
        signedHeaders: String,
    ): Boolean {
        val (base, fullQuery) = url.removePrefix("https://storage.googleapis.com").split("?", limit = 2)
        val canonicalQuery = fullQuery.substringBefore("&X-Goog-Signature=")
        val signatureHex = fullQuery.substringAfter("&X-Goog-Signature=")
        val canonicalRequest = listOf("PUT", base, canonicalQuery, canonicalHeaders, signedHeaders, "UNSIGNED-PAYLOAD").joinToString("\n")
        val hash =
            MessageDigest
                .getInstance("SHA-256")
                .digest(canonicalRequest.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val stringToSign = listOf("GOOG4-RSA-SHA256", "20260531T120000Z", "20260531/auto/storage/goog4_request", hash).joinToString("\n")
        return Signature.getInstance("SHA256withRSA").run {
            initVerify(keyPair.public)
            update(stringToSign.toByteArray(StandardCharsets.UTF_8))
            verify(signatureHex.hexToByteArray())
        }
    }

    @Test
    fun expiryIsClampedToGcsMaximum() {
        val signed =
            factory().sign(
                method = "GET",
                bucket = "b",
                objectKey = "o",
                ttl = Duration.ofDays(30),
            )
        assertTrue(signed.url.contains("X-Goog-Expires=604800"), signed.url)
    }

    private fun String.hexToByteArray(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
