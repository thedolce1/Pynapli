package com.pynapli.server.media

import com.pynapli.server.auth.AuthService
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SEC-3 finding 9: the local media routes only answer signed, unexpired, matching requests. */
class LocalMediaRouteSigningTest {
    private val assetId = UUID.fromString("20000000-0000-0000-0000-00000000b001")
    private val now = Instant.parse("2026-12-11T12:00:00Z")
    private val signer = LocalMediaUrlSigner(ByteArray(32) { it.toByte() }, Clock.fixed(now, ZoneOffset.UTC))

    @Test
    fun getSignaturesBindTheAssetTheRenditionAndTheExpiry() {
        val query = signer.signGet(assetId, LocalMediaUrlSigner.RENDITION_ORIGINAL).toQuery()
        assertTrue(signer.verifyGet(assetId, "orig", query["exp"], query["sig"]))
        assertFalse(signer.verifyGet(assetId, "card", query["exp"], query["sig"]), "another rendition")
        assertFalse(signer.verifyGet(UUID.randomUUID(), "orig", query["exp"], query["sig"]), "another asset")
        assertFalse(signer.verifyGet(assetId, "orig", (query.getValue("exp").toLong() + 60).toString(), query["sig"]), "a moved expiry")
        assertFalse(signer.verifyGet(assetId, "orig", query["exp"], null), "unsigned")
        val later = LocalMediaUrlSigner(ByteArray(32) { it.toByte() }, Clock.fixed(now.plus(Duration.ofHours(1)), ZoneOffset.UTC))
        assertFalse(later.verifyGet(assetId, "orig", query["exp"], query["sig"]), "expired")
        val otherKey = LocalMediaUrlSigner(ByteArray(32) { 7 }, Clock.fixed(now, ZoneOffset.UTC))
        assertFalse(otherKey.verifyGet(assetId, "orig", query["exp"], query["sig"]), "another server's key")
    }

    @Test
    fun putSignaturesBindTypeSizeAndStaging() {
        val query = signer.signPut(assetId, "image/jpeg", 1_000, staged = true, ttl = Duration.ofMinutes(10)).toQuery()
        val grant = assertNotNull(signer.verifyPut(assetId, query["ct"], query["max"], query["stage"], query["exp"], query["sig"]))
        assertEquals("image/jpeg", grant.contentType)
        assertEquals(1_000L, grant.maxBytes)
        assertTrue(grant.staged)
        assertNull(signer.verifyPut(assetId, "text/html", query["max"], query["stage"], query["exp"], query["sig"]))
        assertNull(signer.verifyPut(assetId, query["ct"], "999999999", query["stage"], query["exp"], query["sig"]))
        assertNull(signer.verifyPut(assetId, query["ct"], query["max"], "0", query["exp"], query["sig"]))
    }

    @Test
    fun theRoutesRefuseUnsignedRequestsAndAcceptOnlyTheSignedPutOnce() {
        val root = Files.createTempDirectory("sec3-local-routes")
        val storage = LocalMediaUploadStorage(root)
        val resolver = LocalMediaAssetUrlResolver("http://localhost", urlSigner = signer)
        val uploadSigner = LocalDevMediaUploadSigner("b", "http://localhost", clock = Clock.fixed(now, ZoneOffset.UTC), urlSigner = signer)
        try {
            testApplication {
                application {
                    configureSerialization()
                    configureStatusPages()
                    configureMediaRoutes(
                        authService = mockk<AuthService>(relaxed = true),
                        mediaService = mockk(relaxed = true),
                        localUploadStorage = storage,
                        localUrlSigner = signer,
                    )
                }
                val path = "/v1/media/uploads/local/$assetId"
                val destination =
                    uploadSigner.createUploadDestination(
                        MediaUploadSpec(UUID.randomUUID(), assetId, "private", "image/jpeg", maxBytes = 1_000, staged = false),
                    )
                val signedPut = destination.uploadUrl.removePrefix("http://localhost")
                // Create-only marker, as on GCS: the client counts a 412 on a retried PUT as stored.
                assertEquals("0", destination.uploadHeaders[GCS_IF_GENERATION_MATCH_HEADER])

                // Unsigned: refused, nothing written.
                val unsigned =
                    client.put(path) {
                        contentType(ContentType.Image.JPEG)
                        setBody(byteArrayOf(1, 2, 3))
                    }
                assertEquals(HttpStatusCode.Forbidden, unsigned.status)
                assertNull(storage.servedSize(assetId))

                // Signed, but sent as text/html: refused (stored script on the API origin).
                val html =
                    client.put(signedPut) {
                        contentType(ContentType.Text.Html)
                        setBody("<script>x</script>".toByteArray())
                    }
                assertEquals(HttpStatusCode.Forbidden, html.status)

                // Over the signed cap: refused.
                val big =
                    client.put(signedPut) {
                        contentType(ContentType.Image.JPEG)
                        setBody(ByteArray(2_000))
                    }
                assertEquals(HttpStatusCode.BadRequest, big.status)

                // The signed PUT: stored once; a second PUT can't replace it.
                val ok =
                    client.put(signedPut) {
                        contentType(ContentType.Image.JPEG)
                        setBody(byteArrayOf(9, 9, 9))
                    }
                assertEquals(HttpStatusCode.OK, ok.status)
                val again =
                    client.put(signedPut) {
                        contentType(ContentType.Image.JPEG)
                        setBody(byteArrayOf(6, 6, 6))
                    }
                assertEquals(HttpStatusCode.PreconditionFailed, again.status)

                // GET: unsigned and wrong-rendition URLs refused, the resolver's URL served with nosniff.
                assertEquals(HttpStatusCode.Forbidden, client.get(path).status)
                val cardQuery = resolver.cardContentUrl(assetId).substringAfter('?')
                assertEquals(HttpStatusCode.Forbidden, client.get("$path?$cardQuery").status)
                val served = client.get(resolver.publicContentUrl(assetId).removePrefix("http://localhost"))
                assertEquals(HttpStatusCode.OK, served.status)
                assertEquals("nosniff", served.headers["X-Content-Type-Options"])
                // The original route serves private album and chat originals too: never cacheable.
                assertEquals("private, no-store", served.headers["Cache-Control"])
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun thePrivateRenditionRoutesServeOnlyTheirOwnSignedRendition() {
        val root = Files.createTempDirectory("slice3-local-routes")
        val storage = LocalMediaUploadStorage(root)
        val resolver = LocalMediaAssetUrlResolver("http://localhost", urlSigner = signer)
        storage.saveClean(assetId, "image/jpeg", byteArrayOf(1, 1, 1))
        storage.savePrivateRendition(assetId, LocalPrivateRendition.THUMB, byteArrayOf(4, 8, 0))
        storage.savePrivateRendition(assetId, LocalPrivateRendition.VIEW, byteArrayOf(1, 0, 8, 0))
        try {
            testApplication {
                application {
                    configureSerialization()
                    configureStatusPages()
                    configureMediaRoutes(
                        authService = mockk<AuthService>(relaxed = true),
                        mediaService = mockk(relaxed = true),
                        localUploadStorage = storage,
                        localUrlSigner = signer,
                    )
                }
                val thumbUrl = resolver.privateThumbnailContentUrl(assetId).removePrefix("http://localhost")
                val viewUrl = resolver.privateViewContentUrl(assetId).removePrefix("http://localhost")
                assertTrue(thumbUrl.startsWith("/v1/media/uploads/local/$assetId/private-thumb?"), thumbUrl)
                assertTrue(viewUrl.startsWith("/v1/media/uploads/local/$assetId/private-view?"), viewUrl)

                val thumb = client.get(thumbUrl)
                assertEquals(HttpStatusCode.OK, thumb.status)
                assertTrue(byteArrayOf(4, 8, 0).contentEquals(thumb.readRawBytes()))
                assertEquals("nosniff", thumb.headers["X-Content-Type-Options"])
                assertEquals("private, no-store", thumb.headers["Cache-Control"])
                val view = client.get(viewUrl)
                assertTrue(byteArrayOf(1, 0, 8, 0).contentEquals(view.readRawBytes()))
                assertEquals("private, no-store", view.headers["Cache-Control"])

                // A rendition's signature opens nothing else: not the other copy, not the original.
                val thumbQuery = thumbUrl.substringAfter('?')
                val viewQuery = viewUrl.substringAfter('?')
                assertEquals(HttpStatusCode.Forbidden, client.get("/v1/media/uploads/local/$assetId/private-view?$thumbQuery").status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/v1/media/uploads/local/$assetId?$viewQuery").status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/v1/media/uploads/local/$assetId/private-thumb").status)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun String.toQuery(): Map<String, String> = split('&').associate { part -> part.substringBefore('=') to java.net.URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8) }
}
