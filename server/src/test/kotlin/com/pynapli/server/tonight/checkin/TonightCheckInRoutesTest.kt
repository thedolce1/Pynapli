package com.pynapli.server.tonight.checkin

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.server.tonight.JdbcTonightFeedRepository
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TonightRowVisibility
import com.pynapli.server.tonight.venues.TonightVenueRules
import com.pynapli.server.tonight.venues.insertVenue
import com.pynapli.server.tonight.venues.insertVenueUser
import io.ktor.client.request.header
import io.ktor.client.request.patch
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

/** The check-in routes over HTTP (T4b): auth gates, the one empty roster, and a check-out Redis can't block. */
class TonightCheckInRoutesTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val token = "check-in-route-token"
    private val rateLimits = CountingRateLimitRepository()

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun everyRouteNeedsABearerToken() =
        checkInApplication { _ ->
            val posts = listOf("/v1/me/tonight/check-in", "/v1/me/tonight/check-out", "/v1/me/tonight/check-in/approve", "/v1/me/tonight/check-in/decline", "/v1/tonight/venues/here")
            posts.forEach { path ->
                val response =
                    client.post(path) {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status, path)
            }
            val patch =
                client.patch("/v1/me/tonight/check-in") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"shareVenueWithPartner":true}""")
                }
            assertEquals(HttpStatusCode.Unauthorized, patch.status)
        }

    @Test
    fun theRosterAnswersTheSameEmptyBodyForEveryoneNotThere() =
        checkInApplication { _ ->
            val venue = dataSource.insertVenue("Club Nyx Velvet", 48.8566, 2.3522, TonightVenueRules.STATUS_ACTIVE)
            val bodies =
                listOf(
                    """{"venueId":"$venue"}""",
                    """{"venueId":"${UUID.randomUUID()}"}""",
                    """{"venueId":"not-a-uuid"}""",
                    """{"somethingElse":1}""",
                    "not json",
                ).map { body ->
                    val response = memberPost("/v1/tonight/venues/here", body)
                    assertEquals(HttpStatusCode.OK, response.status, body)
                    response.bodyAsText()
                }
            assertEquals(1, bodies.toSet().size, bodies.toString())
        }

    @Test
    fun checkOutAnswersEvenWithRedisDown() =
        checkInApplication { _ ->
            rateLimits.down = true
            val response = memberPost("/v1/me/tonight/check-out", "")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        }

    @Test
    fun aCheckInWithoutALiveSessionIsAConflict() =
        checkInApplication { member ->
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement("INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status, face_photo_verified_at) VALUES (?, 'Sam', 30, 'single', 'approved', 'visible', now())")
                    .use { statement ->
                        statement.setObject(1, member)
                        statement.executeUpdate()
                    }
            }
            val venue = dataSource.insertVenue("Club Nyx Velvet", 48.8566, 2.3522, TonightVenueRules.STATUS_ACTIVE)
            val response = memberPost("/v1/me/tonight/check-in", """{"venueId":"$venue","delay":"15"}""")
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("TONIGHT_CHECK_IN_NO_LIVE_SESSION"))
        }

    private fun checkInApplication(block: suspend ApplicationTestBuilder.(UUID) -> Unit) =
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
            val service =
                TonightCheckInService(
                    repository = JdbcTonightCheckInRepository(dataSource),
                    sessionRepository = JdbcTonightSessionRepository(dataSource),
                    feedRepository = JdbcTonightFeedRepository(dataSource),
                    rowVisibility =
                        TonightRowVisibility(
                            presenceService = null,
                            mediaAssetUrlResolver = null,
                            blockRepository = JdbcBlockRepository(dataSource),
                            hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource),
                            contactBlockVisibility = null,
                        ),
                    rateLimitService = RateLimitService(rateLimits),
                    notificationPublisher = null,
                    riskPolicyService = null,
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureTonightCheckInRoutes(auth, service)
            }
            block(member)
        }

    private suspend fun ApplicationTestBuilder.memberPost(
        path: String,
        body: String,
    ): HttpResponse =
        client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
}
