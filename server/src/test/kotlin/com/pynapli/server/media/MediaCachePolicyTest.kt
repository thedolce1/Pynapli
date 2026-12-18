package com.pynapli.server.media

import com.google.auth.oauth2.ServiceAccountCredentials
import kotlinx.coroutines.runBlocking
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Only the derived public renditions may be cached by anyone; every other object the server writes to
 * the media bucket is stored `private, no-store`, and the value is part of the signed PUT.
 */
class MediaCachePolicyTest {
    private val id = UUID.fromString("0b9c6a5e-3f1d-4c2a-9e8b-7d6c5b4a3f21")

    @Test
    fun onlyTheThumbnailAndCardRenditionsArePublic() {
        assertEquals(MediaCachePolicy.PUBLIC_RENDITION, MediaCachePolicy.forObjectKey(mediaThumbnailObjectKey(id)))
        assertEquals(MediaCachePolicy.PUBLIC_RENDITION, MediaCachePolicy.forObjectKey(mediaCardObjectKey(id)))
        assertEquals(MediaCachePolicy.PUBLIC_RENDITION, MediaCachePolicy.forObjectKey("media/$id/v1-thumb-480.jpg"))
        assertEquals(MediaCachePolicy.PUBLIC_RENDITION, MediaCachePolicy.forObjectKey("media/$id/v1-card-1080.jpg"))
    }

    @Test
    fun everythingElseIsPrivate() {
        val upper = id.toString().uppercase()
        val keys =
            listOf(
                mediaObjectKey(id),
                mediaUploadObjectKey(id),
                // Slice 3: the private album / chat photo renditions stay private.
                mediaPrivateThumbnailObjectKey(id),
                mediaPrivateViewObjectKey(id),
                "media/$id/v1-private-thumb-480.jpg",
                "media/$id/v1-private-1080.jpg",
                "media/$id/v2-thumb-480.jpg",
                "media/$id/v1-thumb-480.jpeg",
                "media/$id/v1-thumb-480",
                "media/not-a-uuid/v1-thumb-480.jpg",
                "media/1234/v1-card-1080.jpg",
                "media/$upper/v1-thumb-480.jpg",
                "media/$id/v1-thumb-480.jpg.exe",
                "media/$id/v1-thumb-480.jpg\n",
                "media/$id/v1-card-1080.jpg/x",
                "xmedia/$id/v1-thumb-480.jpg",
                "/media/$id/v1-thumb-480.jpg",
                "uploads/$id/v1-thumb-480.jpg",
                "media/$id/../v1-thumb-480.jpg",
                "media/$id/x/v1-thumb-480.jpg",
                "media//v1-thumb-480.jpg",
                "media/$id/v1-thumb-480Xjpg",
                "",
            )
        keys.forEach { key -> assertEquals(MediaCachePolicy.PRIVATE, MediaCachePolicy.forObjectKey(key), "key: $key") }
    }

    // --- Write paths: the PUT the server actually sends. ---

    private val clock = Clock.fixed(Instant.parse("2026-05-31T12:00:00Z"), ZoneOffset.UTC)
    private val factory =
        GcsV4SignedUrlFactory(
            credentials =
                ServiceAccountCredentials
                    .newBuilder()
                    .setClientEmail("media-signer@pynapli-test.iam.gserviceaccount.com")
                    .setPrivateKey(
                        KeyPairGenerator
                            .getInstance("RSA")
                            .apply { initialize(2048) }
                            .generateKeyPair()
                            .private,
                    ).setPrivateKeyId("test-key-id")
                    .setProjectId("pynapli-test")
                    .build(),
            clock = clock,
        )

    @Test
    fun cleanCopiesOfEveryAlbumKindAndChatAreStoredPrivate(): Unit =
        runBlocking {
            // The content check writes the served key media/{id} for profile, private album and chat
            // images alike (MediaContentVerifier): every one must be stored private.
            repeat(3) {
                val assetId = UUID.randomUUID()
                val client = CapturingHttpClient()
                GcsMediaObjectStore(factory, client).write("bucket", mediaObjectKey(assetId), assetId, byteArrayOf(1), "image/jpeg")
                val sent = client.requests.single()
                assertStoredAndSigned(
                    sent,
                    MediaCachePolicy.PRIVATE,
                    expectedSignedUrl =
                        factory
                            .sign(
                                method = "PUT",
                                bucket = "bucket",
                                objectKey = mediaObjectKey(assetId),
                                ttl = Duration.ofMinutes(1),
                                extraSignedHeaders =
                                    mapOf(
                                        "content-type" to "image/jpeg",
                                        GCS_IF_GENERATION_MATCH_HEADER to "0",
                                        "cache-control" to MediaCachePolicy.PRIVATE,
                                    ),
                            ).url,
                )
            }
        }

    @Test
    fun theThumbnailAndCardAreStoredPublic(): Unit =
        runBlocking {
            val client = CapturingHttpClient()
            val store = GcsMediaThumbnailStore(factory, client)
            val source = ThumbnailSource(id, "gcs", "bucket", mediaObjectKey(id), byteSize = 1)
            store.writeThumbnail(source, byteArrayOf(1))
            store.writeCard(source, byteArrayOf(2))

            val (thumb, card) = client.requests
            assertStoredAndSigned(thumb, MediaCachePolicy.PUBLIC_RENDITION, renditionUrl(mediaThumbnailObjectKey(id)))
            assertStoredAndSigned(card, MediaCachePolicy.PUBLIC_RENDITION, renditionUrl(mediaCardObjectKey(id)))
        }

    @Test
    fun privateRenditionsAreStoredPrivateWithoutAPrecondition(): Unit =
        runBlocking {
            assertEquals("media/$id/v1-private-thumb-480.jpg", mediaPrivateThumbnailObjectKey(id))
            assertEquals("media/$id/v1-private-1080.jpg", mediaPrivateViewObjectKey(id))
            val client = CapturingHttpClient()
            val store = GcsMediaObjectStore(factory, client)
            store.writeDerived("bucket", mediaPrivateThumbnailObjectKey(id), id, byteArrayOf(1))
            store.writeDerived("bucket", mediaPrivateViewObjectKey(id), id, byteArrayOf(2))

            val (thumb, view) = client.requests
            assertStoredAndSigned(thumb, MediaCachePolicy.PRIVATE, renditionUrl(mediaPrivateThumbnailObjectKey(id), MediaCachePolicy.PRIVATE))
            assertStoredAndSigned(view, MediaCachePolicy.PRIVATE, renditionUrl(mediaPrivateViewObjectKey(id), MediaCachePolicy.PRIVATE))
            assertEquals(listOf("image/jpeg"), view.headers().allValues("Content-Type"))
            assertTrue(view.headers().allValues(GCS_IF_GENERATION_MATCH_HEADER).isEmpty(), "a retried render overwrites its own copy")
        }

    private fun renditionUrl(objectKey: String): String =
        factory
            .sign(
                method = "PUT",
                bucket = "bucket",
                objectKey = objectKey,
                ttl = Duration.ofMinutes(1),
                extraSignedHeaders = mapOf("content-type" to "image/jpeg", "cache-control" to MediaCachePolicy.PUBLIC_RENDITION),
            ).url

    private fun renditionUrl(
        objectKey: String,
        cacheControl: String,
    ): String =
        factory
            .sign(
                method = "PUT",
                bucket = "bucket",
                objectKey = objectKey,
                ttl = Duration.ofMinutes(1),
                extraSignedHeaders = mapOf("content-type" to "image/jpeg", "cache-control" to cacheControl),
            ).url

    /**
     * The request stores [expected] (its Cache-Control header) and that exact value is signed: with a
     * fixed clock and key the signature is deterministic, so the URL equals one signed over [expected].
     */
    private fun assertStoredAndSigned(
        request: HttpRequest,
        expected: String,
        expectedSignedUrl: String,
    ) {
        assertEquals("PUT", request.method())
        assertEquals(listOf(expected), request.headers().allValues("Cache-Control"))
        assertEquals(URI.create(expectedSignedUrl), request.uri())
    }

    /** Records every request and answers 200 without any network. */
    private class CapturingHttpClient : HttpClient() {
        val requests = mutableListOf<HttpRequest>()

        override fun <T> send(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): HttpResponse<T> {
            requests += request
            return OkResponse(request)
        }

        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.completedFuture(send(request, responseBodyHandler))

        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = sendAsync(request, responseBodyHandler)

        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()

        override fun connectTimeout(): Optional<Duration> = Optional.empty()

        override fun followRedirects(): Redirect = Redirect.NEVER

        override fun proxy(): Optional<ProxySelector> = Optional.empty()

        override fun sslContext(): SSLContext = SSLContext.getDefault()

        override fun sslParameters(): SSLParameters = SSLParameters()

        override fun authenticator(): Optional<Authenticator> = Optional.empty()

        override fun version(): Version = Version.HTTP_1_1

        override fun executor(): Optional<Executor> = Optional.empty()
    }

    private class OkResponse<T>(
        private val request: HttpRequest,
    ) : HttpResponse<T> {
        override fun statusCode(): Int = 200

        override fun request(): HttpRequest = request

        override fun previousResponse(): Optional<HttpResponse<T>> = Optional.empty()

        override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }

        @Suppress("UNCHECKED_CAST")
        override fun body(): T = null as T

        override fun sslSession(): Optional<SSLSession> = Optional.empty()

        override fun uri(): URI = request.uri()

        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }
}
