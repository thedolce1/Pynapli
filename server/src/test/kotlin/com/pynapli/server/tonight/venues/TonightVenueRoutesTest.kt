package com.pynapli.server.tonight.venues

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.server.testsupport.testServerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The venue routes over HTTP: auth gates, strict bodies and status codes (T4a). */
class TonightVenueRoutesTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val token = "venue-route-token"

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun memberRoutesNeedABearerToken() =
        venueApplication { _ ->
            listOf("nearby", "suggest", "report-closed").forEach { route ->
                val response =
                    client.post("/v1/tonight/venues/$route") {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status, route)
            }
        }

    @Test
    fun theRealSuggestRouteRefusesAnExtraLatitude() =
        venueApplication { _ ->
            dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
            val withPoint = memberPost("suggest", """{"name":"Club Eden","cityPlaceId":"dir:43.65000,-79.38000","kind":"swinger_club","latitude":43.66}""")
            assertEquals(HttpStatusCode.BadRequest, withPoint.status)
            assertTrue(withPoint.bodyAsText().contains("INVALID_TONIGHT_VENUE_SUGGESTION"), withPoint.bodyAsText())

            val clean = memberPost("suggest", """{"name":"Club Eden","cityPlaceId":"dir:43.65000,-79.38000","kind":"swinger_club"}""")
            assertEquals(HttpStatusCode.OK, clean.status, clean.bodyAsText())
        }

    @Test
    fun reportClosedMapsToNotFoundAndTooManyRequests() =
        venueApplication { _ ->
            val unknown = memberPost("report-closed", """{"venueId":"${UUID.randomUUID()}"}""")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertTrue(unknown.bodyAsText().contains("TONIGHT_VENUE_NOT_FOUND"))

            val venue = dataSource.insertVenue("Club R", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
            // The unknown venue above spent one of the ten.
            repeat(9) { assertEquals(HttpStatusCode.OK, memberPost("report-closed", """{"venueId":"$venue"}""").status) }
            val limited = memberPost("report-closed", """{"venueId":"$venue"}""")
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertTrue(limited.bodyAsText().contains("RATE_LIMITED"))
        }

    @Test
    fun nearbyAnswersWithTheAttribution() =
        venueApplication { _ ->
            val response = memberPost("nearby", "{}")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("OpenStreetMap"))
        }

    @Test
    fun adminRoutesNeedTokenActorAndReason() =
        venueApplication { _ ->
            val venue = dataSource.insertVenue("Club A", 43.66, -79.39, TonightVenueRules.STATUS_PENDING_REVIEW)
            val path = "/v1/admin/tonight-venues/$venue/approve"
            val body = """{"confirmedPublicBusiness":true}"""

            val noToken = adminPost(path, body, token = null, actor = "ops-1", reason = "checked")
            assertEquals(HttpStatusCode.Unauthorized, noToken.status)
            val wrongToken = adminPost(path, body, token = "nope", actor = "ops-1", reason = "checked")
            assertEquals(HttpStatusCode.Forbidden, wrongToken.status)
            val noActor = adminPost(path, body, token = ADMIN_TOKEN, actor = null, reason = "checked")
            assertEquals(HttpStatusCode.BadRequest, noActor.status)
            assertTrue(noActor.bodyAsText().contains("INVALID_ADMIN_ACTOR"))
            val noReason = adminPost(path, body, token = ADMIN_TOKEN, actor = "ops-1", reason = null)
            assertEquals(HttpStatusCode.BadRequest, noReason.status)
            assertTrue(noReason.bodyAsText().contains("MODERATION_REASON_REQUIRED"))
            val unconfirmed = adminPost(path, "{}", token = ADMIN_TOKEN, actor = "ops-1", reason = "checked")
            assertEquals(HttpStatusCode.BadRequest, unconfirmed.status)
            assertTrue(unconfirmed.bodyAsText().contains("TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED"))

            val approved = adminPost(path, body, token = ADMIN_TOKEN, actor = "ops-1", reason = "checked")
            assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
            val again = adminPost("/v1/admin/tonight-venues/$venue/reject", "{}", token = ADMIN_TOKEN, actor = "ops-1", reason = "x")
            assertEquals(HttpStatusCode.Conflict, again.status)
            val missing = adminPost("/v1/admin/tonight-venues/${UUID.randomUUID()}/close", "{}", token = ADMIN_TOKEN, actor = "ops-1", reason = "x")
            assertEquals(HttpStatusCode.NotFound, missing.status)

            val listWithoutToken = client.get("/v1/admin/tonight-venues")
            assertEquals(HttpStatusCode.Unauthorized, listWithoutToken.status)
            val list =
                client.get("/v1/admin/tonight-venues?flagged=true") {
                    header("X-Admin-Token", ADMIN_TOKEN)
                    header("X-Admin-Id", "ops-1")
                }
            assertEquals(HttpStatusCode.OK, list.status)
        }

    private fun venueApplication(block: suspend ApplicationTestBuilder.(UUID) -> Unit) =
        testApplication {
            val member = dataSource.insertVenueUser()
            val now = Instant.now()
            val auth =
                AuthService(
                    SingleSessionAuthRepository(
                        SessionRecord(
                            id = UUID.randomUUID(),
                            userId = member,
                            accessTokenHash = Sha256.hash(token),
                            refreshTokenHash = Sha256.hash("refresh-$token"),
                            accessExpiresAt = now.plus(1, ChronoUnit.HOURS),
                            refreshExpiresAt = now.plus(30, ChronoUnit.DAYS),
                            revokedAt = null,
                            userStatus = "active",
                        ),
                    ),
                )
            val fixture = VenueFixture(dataSource)
            application {
                configureSerialization()
                configureStatusPages()
                configureTonightVenueRoutes(auth, fixture.service)
                configureAdminTonightVenueRoutes(testServerConfig().copy(adminApiToken = ADMIN_TOKEN), fixture.moderation)
            }
            block(member)
        }

    private suspend fun ApplicationTestBuilder.memberPost(
        route: String,
        body: String,
    ): HttpResponse =
        client.post("/v1/tonight/venues/$route") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun ApplicationTestBuilder.adminPost(
        path: String,
        body: String,
        token: String?,
        actor: String?,
        reason: String?,
    ): HttpResponse =
        client.post(path) {
            token?.let { header("X-Admin-Token", it) }
            actor?.let { header("X-Admin-Id", it) }
            reason?.let { header("X-Admin-Reason", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private companion object {
        const val ADMIN_TOKEN = "test-admin-token"
    }
}
