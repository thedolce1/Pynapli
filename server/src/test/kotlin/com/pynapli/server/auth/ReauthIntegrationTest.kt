package com.pynapli.server.auth

import com.pynapli.server.account.AccountLifecycleService
import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.account.configureAccountLifecycleRoutes
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.auth.social.InMemorySocialNonceStore
import com.pynapli.server.auth.social.JdbcSocialIdentityRepository
import com.pynapli.server.auth.social.SocialAuthService
import com.pynapli.server.auth.social.SocialProvider
import com.pynapli.server.auth.social.SocialTokenSeal
import com.pynapli.server.auth.social.configureSocialAuthRoutes
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.FakeIdentityProvider
import com.pynapli.server.testsupport.FakeIdentityProvider.Companion.str
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.QueuedSignupWork
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.server.testsupport.testGenderLockFingerprints
import com.pynapli.shared.network.dto.AccountDataExportDto
import com.pynapli.shared.network.dto.AuthSessionDto
import com.pynapli.shared.network.dto.DataExportRequestDto
import com.pynapli.shared.network.dto.DeleteAccountRequestDto
import com.pynapli.shared.network.dto.LinkSocialIdentityRequestDto
import com.pynapli.shared.network.dto.ReauthCredentialsDto
import com.pynapli.shared.network.dto.SocialNonceDto
import com.pynapli.shared.network.dto.SocialSignInRequestDto
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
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
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SEC-1 step-up: adding a sign-in method, requesting the data export and deleting the account need
 * more than a session. Password accounts re-enter email + password; accounts without one need a
 * session signed in within [AUTH_REAUTH_WINDOW] (a refresh does not restart that clock).
 */
class ReauthIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val hasher = PasswordHasher(iterations = 1_000)
    private val authService = AuthService(JdbcAuthRepository(dataSource), passwordHasher = hasher)
    private val idp = FakeIdentityProvider()
    private val nonces = InMemorySocialNonceStore()
    private val work = QueuedSignupWork()
    private val notices = RecordingNoticeMailer()

    private val socialAuthService =
        SocialAuthService(
            verifiers = mapOf(SocialProvider.GOOGLE to idp.verifier(SocialProvider.GOOGLE)),
            nonceStore = nonces,
            repository = JdbcSocialIdentityRepository(dataSource, testGenderLockFingerprints()),
            authService = authService,
            tokenSeal = SocialTokenSeal("social-token-key-for-the-integration-tests-only"),
            appleTokenClient = null,
            appleGrantRevoker = null,
            launchBackground = work::launch,
            securityNoticeMailer = notices,
        )

    private val lifecycleRepository =
        JdbcAccountLifecycleRepository(
            dataSource,
            ContactBlockTokens.localDevelopment(),
            metInPersonAccountData =
                com.pynapli.server.metinperson.MetInPersonAccountData
                    .localDevelopment(),
        )

    private val lifecycle =
        AccountLifecycleService(
            lifecycleRepository,
            rateLimitService = RateLimitService(CountingRateLimitRepository()),
            securityNotices = AccountSecurityNotices(notices, work::launch),
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @AfterTest
    fun close() = idp.close()

    private fun ApplicationTestBuilder.serve() {
        application {
            configureSerialization()
            configureStatusPages()
            configureSocialAuthRoutes(authService, socialAuthService)
            configureAccountLifecycleRoutes(authService, lifecycle)
        }
    }

    @Test
    fun aPasswordAccountMustReenterItsPasswordToExportOrDelete() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)
            val token = member.accessToken

            // No body at all (an older client) and a body without credentials both need the step-up.
            val bare = client.post("/v1/account/data-export") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, bare.status)
            assertEquals("REAUTH_REQUIRED", bare.errorCode())
            assertEquals("REAUTH_REQUIRED", client.export(token, null).errorCode())

            assertEquals("REAUTH_FAILED", client.export(token, ReauthCredentialsDto(EMAIL, "not-the-password-1")).errorCode())
            assertEquals("REAUTH_FAILED", client.export(token, ReauthCredentialsDto("someone@else.example", PASSWORD)).errorCode())
            assertEquals(HttpStatusCode.OK, client.export(token, ReauthCredentialsDto("  Member@Example.com ", PASSWORD)).status)

            val noCredentials = client.delete(token, null)
            assertEquals(HttpStatusCode.Forbidden, noCredentials.status)
            assertEquals("REAUTH_REQUIRED", noCredentials.errorCode())
            assertEquals(0, count("SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", UUID.fromString(member.user.userId)))

            assertEquals(HttpStatusCode.OK, client.delete(token, ReauthCredentialsDto(EMAIL, PASSWORD)).status)
            assertEquals(1, count("SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", UUID.fromString(member.user.userId)))
        }

    @Test
    fun aTypedPasswordThatApprovesAnExportOrADeletionTellsTheInbox() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)

            assertEquals(HttpStatusCode.OK, client.export(member.accessToken, ReauthCredentialsDto(" Member@Example.com ", PASSWORD)).status)
            assertTrue(notices.sent.isEmpty(), "the notice goes off the request path")
            work.runAll()
            assertEquals(listOf("Member@Example.com" to "DATA_EXPORT_REQUESTED"), notices.sent)

            assertEquals(HttpStatusCode.OK, client.delete(member.accessToken, ReauthCredentialsDto(EMAIL, PASSWORD)).status)
            work.runAll()
            assertEquals("member@example.com" to "ACCOUNT_DELETED", notices.sent.last())
        }

    @Test
    fun aFreshSocialSignInApprovesWithoutANotice() =
        testApplication {
            serve()
            val session = client.socialSignUp("g-fresh")
            assertEquals(HttpStatusCode.OK, client.export(session.accessToken, null).status)
            work.runAll()
            assertTrue(notices.sent.isEmpty(), "no typed address to tell")
        }

    @Test
    fun challengesAndWrongPasswordsNeverSpendTheExportBudget() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)

            // SEC-1 review: DATA_EXPORT (5 a day) is charged only when an export is created, so challenges
            // and mistyped passwords leave all five exports available. (This AuthService has no limiter, so
            // AUTH_REAUTH plays no part: the 429 below can only be DATA_EXPORT.)
            repeat(3) {
                assertEquals("REAUTH_REQUIRED", client.export(member.accessToken, null).errorCode())
                assertEquals("REAUTH_FAILED", client.export(member.accessToken, ReauthCredentialsDto(EMAIL, "not-the-password-1")).errorCode())
            }
            repeat(DATA_EXPORTS_PER_DAY) {
                assertEquals(HttpStatusCode.OK, client.export(member.accessToken, ReauthCredentialsDto(EMAIL, PASSWORD)).status)
            }
            val limited = client.export(member.accessToken, ReauthCredentialsDto(EMAIL, PASSWORD))
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertEquals("RATE_LIMITED", limited.errorCode())
        }

    @Test
    fun theDownloadLinkIsOnlyHandedOutBehindTheStepUp() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)
            val token = member.accessToken
            val created = client.export(token, ReauthCredentialsDto(EMAIL, PASSWORD))
            val requestId = UUID.fromString(JSON.decodeFromString(AccountDataExportDto.serializer(), created.bodyAsText()).requestId)

            // Not ready yet: there is no link to hand out.
            assertEquals(HttpStatusCode.NotFound, client.exportLink(token, ReauthCredentialsDto(EMAIL, PASSWORD)).status)

            // The export worker's two steps: claim it, then store the archive.
            assertEquals(requestId, lifecycleRepository.claimNextPendingExport(java.time.Duration.ofMinutes(10), maxAttempts = 3)?.id)
            lifecycleRepository.markExportReady(
                requestId = requestId,
                downloadUrl = "https://dl.example/$requestId?key=secret",
                completedAt = java.time.Instant.now(),
                expiresAt =
                    java.time.Instant
                        .now()
                        .plus(java.time.Duration.ofDays(7)),
            )

            // A stolen session alone sees the status, never the link (finding 3).
            val status = client.get("/v1/account/data-export") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, status.status)
            val statusBody = JSON.decodeFromString(AccountDataExportDto.serializer(), status.bodyAsText())
            assertEquals("ready", statusBody.status)
            assertNull(statusBody.downloadUrl)
            assertTrue("dl.example" !in status.bodyAsText())

            assertEquals("REAUTH_REQUIRED", client.exportLink(token, null).errorCode())
            assertEquals("REAUTH_FAILED", client.exportLink(token, ReauthCredentialsDto(EMAIL, "not-the-password-1")).errorCode())
            val link = client.exportLink(token, ReauthCredentialsDto(EMAIL, PASSWORD))
            assertEquals(HttpStatusCode.OK, link.status)
            assertEquals(
                "https://dl.example/$requestId?key=secret",
                JSON.decodeFromString(AccountDataExportDto.serializer(), link.bodyAsText()).downloadUrl,
            )
        }

    @Test
    fun anotherAccountsPasswordDoesNotPassTheStepUp() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)
            authService.signUpVerified("other@example.com", "other-password-1", passwordHasher = hasher)
            val response = client.export(member.accessToken, ReauthCredentialsDto("other@example.com", "other-password-1"))
            assertEquals("REAUTH_FAILED", response.errorCode())
        }

    @Test
    fun linkingStepsUpFirstSoTheProviderTokenSurvivesForTheRetryAndTheInboxIsTold() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)
            val nonce = client.nonce()
            val idToken = idp.idToken(SocialProvider.GOOGLE, "g-member", nonce, email = "member@gmail.com", emailVerified = str("true"))

            val first = client.link(member.accessToken, idToken, nonce, reauth = null)
            assertEquals(HttpStatusCode.Forbidden, first.status)
            assertEquals("REAUTH_REQUIRED", first.errorCode())
            assertEquals(0, count("SELECT count(*) FROM auth_identities WHERE provider = 'google'"))

            // The same token and nonce still work once the member confirms it's them.
            val retried = client.link(member.accessToken, idToken, nonce, reauth = ReauthCredentialsDto(EMAIL, PASSWORD))
            assertEquals(HttpStatusCode.OK, retried.status)
            assertEquals(1, count("SELECT count(*) FROM auth_identities WHERE provider = 'google'"))

            assertTrue(notices.sent.isEmpty(), "the notice goes off the request path")
            work.runAll()
            assertEquals(listOf(EMAIL to "Google"), notices.sent)
        }

    @Test
    fun aWrongPasswordNeverLinks() =
        testApplication {
            serve()
            val member = authService.signUpVerified(EMAIL, PASSWORD, passwordHasher = hasher)
            val nonce = client.nonce()
            val idToken = idp.idToken(SocialProvider.GOOGLE, "g-member", nonce)
            val response = client.link(member.accessToken, idToken, nonce, reauth = ReauthCredentialsDto(EMAIL, "not-the-password-1"))
            assertEquals("REAUTH_FAILED", response.errorCode())
            assertEquals(0, count("SELECT count(*) FROM auth_identities WHERE provider = 'google'"))
            work.runAll()
            assertTrue(notices.sent.isEmpty())
        }

    @Test
    fun anAccountWithoutAPasswordNeedsARecentSignInThatARefreshDoesNotRenew() =
        testApplication {
            serve()
            val session = client.socialSignUp("g-only")
            val userId = UUID.fromString(session.user.userId)

            // Just signed in: no password to ask for, so the fresh session is enough.
            assertEquals(HttpStatusCode.OK, client.export(session.accessToken, null).status)

            execute("UPDATE user_sessions SET created_at = now() - interval '11 minutes' WHERE user_id = ?", userId)
            val stale = client.export(session.accessToken, null)
            assertEquals(HttpStatusCode.Forbidden, stale.status)
            assertEquals("RECENT_SIGN_IN_REQUIRED", stale.errorCode())

            // A refresh rotates the tokens on the same session row, so it is still an old sign-in.
            val refreshed = authService.refresh(session.refreshToken)
            assertEquals("RECENT_SIGN_IN_REQUIRED", client.export(refreshed.accessToken, null).errorCode())
            assertEquals("RECENT_SIGN_IN_REQUIRED", client.delete(refreshed.accessToken, null).errorCode())
            assertEquals(0, count("SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", userId))

            // Signing in again gives a fresh session that passes.
            val again = client.socialSignIn("g-only")
            assertEquals(HttpStatusCode.OK, client.delete(again.accessToken, null).status)
        }

    private suspend fun HttpClient.export(
        token: String,
        reauth: ReauthCredentialsDto?,
    ): HttpResponse =
        post("/v1/account/data-export") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(JSON.encodeToString(DataExportRequestDto.serializer(), DataExportRequestDto(reauth)))
        }

    private suspend fun HttpClient.exportLink(
        token: String,
        reauth: ReauthCredentialsDto?,
    ): HttpResponse =
        post("/v1/account/data-export/link") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(JSON.encodeToString(DataExportRequestDto.serializer(), DataExportRequestDto(reauth)))
        }

    private suspend fun HttpClient.delete(
        token: String,
        reauth: ReauthCredentialsDto?,
    ): HttpResponse =
        post("/v1/account/delete") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(JSON.encodeToString(DeleteAccountRequestDto.serializer(), DeleteAccountRequestDto("DELETE", reauth)))
        }

    private suspend fun HttpClient.link(
        token: String,
        idToken: String,
        nonce: String,
        reauth: ReauthCredentialsDto?,
    ): HttpResponse =
        post("/v1/auth/identities/google") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(JSON.encodeToString(LinkSocialIdentityRequestDto.serializer(), LinkSocialIdentityRequestDto(idToken, nonce, null, reauth)))
        }

    private suspend fun HttpClient.nonce(): String = JSON.decodeFromString(SocialNonceDto.serializer(), post("/v1/auth/social/nonce").bodyAsText()).nonce

    private suspend fun HttpClient.socialSignUp(subject: String): AuthSessionDto = socialSignIn(subject, birthdate = "1990-01-01")

    private suspend fun HttpClient.socialSignIn(
        subject: String,
        birthdate: String? = null,
    ): AuthSessionDto {
        val nonce = nonce()
        val response =
            post("/v1/auth/social/google") {
                contentType(ContentType.Application.Json)
                setBody(
                    JSON.encodeToString(
                        SocialSignInRequestDto.serializer(),
                        SocialSignInRequestDto(
                            idToken = idp.idToken(SocialProvider.GOOGLE, subject, nonce),
                            nonce = nonce,
                            birthdate = birthdate,
                            confirmedAdult = birthdate != null,
                            acceptedTerms = birthdate != null,
                            acceptedPrivacy = birthdate != null,
                            platform = "android",
                            appVersion = "1.0",
                        ),
                    ),
                )
            }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return JSON.decodeFromString(AuthSessionDto.serializer(), response.bodyAsText())
    }

    private suspend fun HttpResponse.errorCode(): String =
        JSON
            .parseToJsonElement(bodyAsText())
            .jsonObject["code"]!!
            .jsonPrimitive.content

    private fun count(
        sql: String,
        vararg args: Any,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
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

    private class RecordingNoticeMailer : PasswordResetMailer {
        val sent = mutableListOf<Pair<String, String>>()
        override val isConfigured: Boolean = true

        override suspend fun sendResetCode(
            email: String,
            code: String,
        ) = Unit

        override suspend fun sendSignInMethodAddedNotice(
            email: String,
            providerName: String,
        ) {
            sent += email to providerName
        }

        override suspend fun sendAccountSecurityNotice(
            email: String,
            notice: AccountSecurityNotice,
        ) {
            sent += email to notice.name
        }
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
        const val EMAIL = "member@example.com"
        const val PASSWORD = "reauth-test-password-1"

        // RateLimitService's DATA_EXPORT budget (per member, per day).
        const val DATA_EXPORTS_PER_DAY = 5
    }
}
