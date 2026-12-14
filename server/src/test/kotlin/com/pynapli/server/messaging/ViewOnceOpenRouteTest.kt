package com.pynapli.server.messaging

import com.pynapli.server.auth.AuthRepository
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.configureSecurityHeaders
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * MC-VO: the HTTP boundary of the view-once open route: bytes (never a URL) with the stored content type,
 * `no-store` and an inline disposition with no filename; 410 once opened, 404 when not available; and the
 * retired timer route is gone.
 */
class ViewOnceOpenRouteTest {
    private val actorUserId = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
    private val messageId = UUID.fromString("00000000-0000-0000-0000-0000000000cc")
    private val actorToken = "actor-access-token"
    private val messagingService = mockk<MessagingService>(relaxed = true)

    @Test
    fun openAnswersWithTheBytesUncachedAndInline() =
        runRouteTest { client ->
            val bytes = byteArrayOf(0x50, 0x59, 0x4E, 0x41)
            coEvery { messagingService.openViewOncePhoto(any(), any()) } returns MessageMediaBytes(bytes, "image/png")

            val response = client.actorPost("/v1/messages/$messageId/view-once/open")

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(bytes.contentEquals(response.readRawBytes()))
            assertEquals("image/png", response.headers[HttpHeaders.ContentType])
            assertTrue(
                response.headers
                    .getAll(HttpHeaders.CacheControl)
                    .orEmpty()
                    .contains("no-store"),
            )
            assertEquals("inline", response.headers[HttpHeaders.ContentDisposition])
            coVerify { messagingService.openViewOncePhoto(actorUserId, messageId.toString()) }
        }

    @Test
    fun anOpenedPhotoIsGoneAndAnUnavailableOneIsNotFound() =
        runRouteTest { client ->
            coEvery { messagingService.openViewOncePhoto(any(), any()) } throws MessagingException("VIEW_ONCE_ALREADY_OPENED")
            assertEquals(HttpStatusCode.Gone, client.actorPost("/v1/messages/$messageId/view-once/open").status)

            coEvery { messagingService.openViewOncePhoto(any(), any()) } throws MessagingException("VIEW_ONCE_NOT_AVAILABLE")
            assertEquals(HttpStatusCode.NotFound, client.actorPost("/v1/messages/$messageId/view-once/open").status)
        }

    @Test
    fun theTimerRouteIsGone() =
        runRouteTest { client ->
            val response =
                client.put("/v1/messages/threads/$messageId/expiry") {
                    header(HttpHeaders.Authorization, "Bearer $actorToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"expirySeconds":3600}""")
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    private fun runRouteTest(block: suspend (HttpClient) -> Unit) =
        testApplication {
            application {
                configureSecurityHeaders("test")
                configureSerialization()
                configureStatusPages()
                configureMessagingRoutes(actorAuthService(), messagingService)
            }
            block(client)
        }

    private fun actorAuthService(): AuthService {
        val now = Instant.now()
        val actorSession =
            SessionRecord(
                id = UUID.randomUUID(),
                userId = actorUserId,
                accessTokenHash = Sha256.hash(actorToken),
                refreshTokenHash = "unused-refresh-hash",
                accessExpiresAt = now.plus(Duration.ofMinutes(10)),
                refreshExpiresAt = now.plus(Duration.ofDays(1)),
                revokedAt = null,
                userStatus = "active",
            )
        val repository =
            mockk<AuthRepository>(relaxed = true).also {
                coEvery { it.findSessionByAccessTokenHash(any()) } returns null
                coEvery { it.findSessionByAccessTokenHash(Sha256.hash(actorToken)) } returns actorSession
            }
        return AuthService(repository)
    }

    private suspend fun HttpClient.actorPost(path: String): HttpResponse = post(path) { header(HttpHeaders.Authorization, "Bearer $actorToken") }
}
