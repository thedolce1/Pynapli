package com.pynapli.server.profile

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import com.pynapli.shared.profile.ProfileTaxonomies
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Profile slice 3: a bio is up to [ProfileTaxonomies.BIO_MAX_LENGTH] (255, lowered from 500) on every new or
 * edited bio, through PATCH /v1/me/profile. A bio stored before the limit was lowered stays as it is and never
 * blocks saving other fields, whether the request leaves bio out or re-sends it unchanged (editors always send it).
 */
class BioLengthLimitIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun ApplicationTestBuilder.serve() {
        application {
            configureSerialization()
            configureStatusPages()
            configureProfileRoutes(auth, ProfileService(JdbcProfileRepository(dataSource)))
        }
    }

    @Test
    fun aNewBioIsRefusedOver255AndAcceptedAt255() =
        testApplication {
            serve()
            val session = auth.signUpVerified("bio-limit@example.com", PASSWORD)
            val userId = UUID.fromString(session.user.userId)

            val over = client.patchProfile(session.accessToken, """{"displayName":"Maya","bio":"${"x".repeat(256)}"}""")
            assertEquals(HttpStatusCode.BadRequest, over.status)
            assertEquals("INVALID_BIO", over.errorCode())
            assertEquals(null, bio(userId), "a refused bio writes nothing")

            val atLimit = client.patchProfile(session.accessToken, """{"displayName":"Maya","bio":"${"x".repeat(255)}"}""")
            assertEquals(HttpStatusCode.OK, atLimit.status)
            assertEquals(255, bio(userId)?.length)
        }

    @Test
    fun aStoredBioOverTheLimitNeverBlocksSavingOtherFields() =
        testApplication {
            serve()
            val session = auth.signUpVerified("legacy-bio@example.com", PASSWORD)
            val userId = UUID.fromString(session.user.userId)
            val legacyBio = "y".repeat(400)
            // Written before the limit was lowered: the API refuses it now, so it goes straight into the table.
            execute("UPDATE profiles SET bio = ? WHERE user_id = ?", legacyBio, userId)

            // (a) bio left out: the other field saves and the stored bio is kept in full.
            val withoutBio = client.patchProfile(session.accessToken, """{"displayName":"Maya"}""")
            assertEquals(HttpStatusCode.OK, withoutBio.status)
            assertEquals(legacyBio, withoutBio.profileBio())
            assertEquals("Maya", displayName(userId))
            assertEquals(legacyBio, bio(userId))

            // (b) the unchanged bio re-sent (as the editors do) with another field changed: saves too.
            val resent = client.patchProfile(session.accessToken, """{"displayName":"Maya B","bio":"  $legacyBio "}""")
            assertEquals(HttpStatusCode.OK, resent.status)
            assertEquals("Maya B", displayName(userId))
            assertEquals(legacyBio, bio(userId))

            // An edit that is still over the limit is refused, and the stored bio stays.
            val edited = client.patchProfile(session.accessToken, """{"displayName":"Maya C","bio":"${legacyBio}z"}""")
            assertEquals("INVALID_BIO", edited.errorCode())
            assertEquals("Maya B", displayName(userId))
            assertEquals(legacyBio, bio(userId))

            // Shortened to fit: saves.
            val shortened = client.patchProfile(session.accessToken, """{"displayName":"Maya B","bio":"${"y".repeat(255)}"}""")
            assertEquals(HttpStatusCode.OK, shortened.status)
            assertEquals(255, bio(userId)?.length)
        }

    @Test
    fun theParserSkipsTheLengthCheckOnlyForTheStoredBio() {
        val clock = Clock.systemUTC()
        val legacyBio = "y".repeat(400)

        assertEquals(legacyBio, UpdateProfileRequestDto(bio = " $legacyBio ").toProfileUpdate(clock, storedBio = legacyBio).bio)
        assertEquals("x".repeat(255), UpdateProfileRequestDto(bio = "x".repeat(255)).toProfileUpdate(clock).bio)
        assertEquals(
            "INVALID_BIO",
            assertFailsWith<ProfileException> { UpdateProfileRequestDto(bio = "x".repeat(256)).toProfileUpdate(clock) }.code,
        )
        assertEquals(
            "INVALID_BIO",
            assertFailsWith<ProfileException> {
                UpdateProfileRequestDto(bio = "${legacyBio}z").toProfileUpdate(clock, storedBio = legacyBio)
            }.code,
        )
    }

    private suspend fun HttpClient.patchProfile(
        token: String,
        body: String,
    ): HttpResponse =
        patch("/v1/me/profile") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.errorCode(): String =
        JSON
            .parseToJsonElement(bodyAsText())
            .jsonObject["code"]!!
            .jsonPrimitive.content

    private suspend fun HttpResponse.profileBio(): String? =
        JSON
            .parseToJsonElement(bodyAsText())
            .jsonObject["profile"]!!
            .jsonObject["bio"]
            ?.jsonPrimitive
            ?.content

    private fun bio(userId: UUID): String? = stringColumn("SELECT bio FROM profiles WHERE user_id = ?", userId)

    private fun displayName(userId: UUID): String? = stringColumn("SELECT display_name FROM profiles WHERE user_id = ?", userId)

    private fun stringColumn(
        sql: String,
        userId: UUID,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private fun execute(
        sql: String,
        vararg args: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private companion object {
        const val PASSWORD = "bio-limit-password-1"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
