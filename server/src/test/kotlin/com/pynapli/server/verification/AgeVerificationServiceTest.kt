package com.pynapli.server.verification

import com.pynapli.server.admin.AdminTotp
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.testsupport.denyingRateLimitService
import com.pynapli.server.testsupport.testAdminMfaGuard
import com.pynapli.server.testsupport.testServerConfig
import com.pynapli.shared.network.dto.AgeVerificationCallbackRequestDto
import com.pynapli.shared.network.dto.StartAgeVerificationRequestDto
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val MFA_SECRET = "JBSWY3DPEHPK3PXP"

class AgeVerificationServiceTest {
    private val now = Instant.parse("2026-05-12T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun startRequiresExplicitAdultConfirmation() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = false))
                }

            assertEquals("ADULT_CONFIRMATION_REQUIRED", error.code)
        }

    @Test
    fun startRejectsRateLimitedUserBeforeCreatingVerification() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service =
                AgeVerificationService(
                    repository,
                    clock,
                    rateLimitService = denyingRateLimitService(),
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
                }

            assertEquals("RATE_LIMITED", error.code)
            assertEquals(0, repository.records.size)
        }

    @Test
    fun startRequiresBirthdateOnProfile() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = null)),
                    clock,
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
                }

            assertEquals("BIRTHDATE_REQUIRED", error.code)
        }

    @Test
    fun startRejectsUnderageProfile() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("2010-01-01"))),
                    clock,
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
                }

            assertEquals("AGE_RESTRICTED", error.code)
        }

    @Test
    fun startCreatesOnePendingManualReviewForAdultProfile() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock)

            val first = service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val second = service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))

            assertEquals("pending", first.status)
            assertEquals("pending", second.status)
            assertEquals(1, repository.records.size)
            assertEquals("manual_review", repository.records.single().method)
        }

    @Test
    fun approvedReviewReturnsVerifiedStatusAndMarksProfileVerified() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock)
            service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val verificationId =
                repository.records
                    .single()
                    .id
                    .toString()

            val status =
                service.review(
                    verificationId,
                    AdminAgeVerificationReviewRequestDto(status = "approved", reason = "manual age check"),
                    actorId = "admin-1",
                )

            assertEquals("verified", status.status)
            assertEquals(now.toString(), status.verifiedAt)
            assertEquals(now, assertNotNull(repository.profileState.ageVerifiedAt))
        }

    @Test
    fun rejectedReviewDoesNotMarkProfileVerified() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock)
            service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val verificationId =
                repository.records
                    .single()
                    .id
                    .toString()

            val status =
                service.review(
                    verificationId,
                    AdminAgeVerificationReviewRequestDto(status = "rejected", reason = "could not verify"),
                    actorId = "admin-1",
                )

            assertEquals("rejected", status.status)
            assertEquals(null, status.verifiedAt)
            assertEquals(null, repository.profileState.ageVerifiedAt)
        }

    @Test
    fun adminAgeReviewNeedsASeniorAReasonAndAValidMfaCode() =
        testApplication {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock)
            service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val verificationId = repository.records.single().id
            val config =
                testServerConfig().copy(
                    adminApiToken = "test-admin-token",
                    adminRoles = mapOf("senior-1" to "senior", "ops-1" to "operator"),
                    adminMfaEnforced = true,
                    adminMfaSecrets = mapOf("senior-1" to MFA_SECRET),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAgeVerificationAdminRoutes(config, service, adminMfaGuard = testAdminMfaGuard(config))
            }

            suspend fun review(
                actorId: String,
                reason: String?,
                mfa: String?,
            ) = client.post("/v1/admin/verification/age/$verificationId/review") {
                header("X-Admin-Token", "test-admin-token")
                header("X-Admin-Id", actorId)
                reason?.let { header("X-Admin-Reason", it) }
                mfa?.let { header("X-Admin-MFA", it) }
                contentType(ContentType.Application.Json)
                setBody("""{"status":"approved"}""")
            }
            val code = AdminTotp.generate(MFA_SECRET, Instant.now().epochSecond)

            val operator = review("ops-1", "id checked", code)
            assertEquals(HttpStatusCode.Forbidden, operator.status)
            assertTrue(operator.bodyAsText().contains("ADMIN_ROLE_REQUIRED"))
            assertEquals(HttpStatusCode.Forbidden, review("stranger", "id checked", code).status, "an unconfigured actor is refused")
            assertEquals(HttpStatusCode.BadRequest, review("senior-1", null, code).status, "a reason is required")
            val noCode = review("senior-1", "id checked", null)
            assertEquals(HttpStatusCode.Forbidden, noCode.status)
            assertTrue(noCode.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
            assertEquals(null, repository.profileState.ageVerifiedAt, "nobody was marked an adult without the gate")

            assertEquals(HttpStatusCode.OK, review("senior-1", "id checked", code).status)
            assertEquals("senior-1", repository.records.single().reviewerId)
            assertEquals("id checked", repository.records.single().reviewReason, "the header reason is recorded")
            assertNotNull(repository.profileState.ageVerifiedAt)
        }

    @Test
    fun providerCallbacksAuthenticateWithTheirOwnSignedSecretNotTheAdminToken() =
        testApplication {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val secret = "callback-secret-for-tests-0123456789abcdef"
            application {
                configureSerialization()
                configureStatusPages()
                configureAgeVerificationCallbackRoute(
                    testServerConfig().copy(adminApiToken = "test-admin-token", ageVerificationCallbackSecret = secret),
                    AgeVerificationService(repository, clock),
                    nowSeconds = { now.epochSecond },
                )
            }
            val body = """{"userId":"$userId","provider":"persona","providerReference":"ref-1","status":"verified"}"""

            suspend fun callback(
                timestamp: Long?,
                signature: String?,
                adminToken: String? = null,
            ) = client.post("/v1/verification/callback") {
                timestamp?.let { header(AGE_VERIFICATION_TIMESTAMP_HEADER, it.toString()) }
                signature?.let { header(AGE_VERIFICATION_SIGNATURE_HEADER, it) }
                adminToken?.let {
                    header("X-Admin-Token", it)
                    header("X-Admin-Id", "provider")
                    header("X-Admin-Reason", "callback")
                }
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            val ts = now.epochSecond
            assertEquals(HttpStatusCode.Unauthorized, callback(null, null, adminToken = "test-admin-token").status, "the admin token is no longer accepted")
            assertEquals(HttpStatusCode.Unauthorized, callback(ts, AgeVerificationCallbackSignature.sign("some-other-secret", ts, body)).status)
            assertEquals(HttpStatusCode.Unauthorized, callback(ts - 600, AgeVerificationCallbackSignature.sign(secret, ts - 600, body)).status, "stale")
            assertEquals(0, repository.records.size)

            val ok = callback(ts, AgeVerificationCallbackSignature.sign(secret, ts, body))
            assertEquals(HttpStatusCode.OK, ok.status)
            assertEquals("provider_callback", repository.records.single().method)
        }

    @Test
    fun withoutACallbackSecretTheCallbackRouteIsNotServed() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureAgeVerificationCallbackRoute(testServerConfig().copy(adminApiToken = "test-admin-token"), AgeVerificationService(InMemoryAgeVerificationRepository(profile(UUID.randomUUID(), birthdate = LocalDate.parse("1990-01-01"))), clock))
                configureAgeVerificationAdminRoutes(testServerConfig().copy(adminApiToken = "test-admin-token"), AgeVerificationService(InMemoryAgeVerificationRepository(profile(UUID.randomUUID(), birthdate = LocalDate.parse("1990-01-01"))), clock), adminMfaGuard = testAdminMfaGuard(testServerConfig().copy(adminApiToken = "test-admin-token")))
            }
            val response =
                client.post("/v1/verification/callback") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "provider")
                    header("X-Admin-Reason", "callback")
                    contentType(ContentType.Application.Json)
                    setBody("""{"status":"verified"}""")
                }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun verifiedProviderCallbackCreatesRecordAndMarksProfileVerified() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock)

            val status =
                service.callback(
                    AgeVerificationCallbackRequestDto(
                        userId = userId.toString(),
                        provider = "persona",
                        providerReference = "provider-ref-1",
                        status = "verified",
                    ),
                    actorId = "provider-worker",
                    fallbackReason = "provider callback",
                )

            assertEquals("verified", status.status)
            assertEquals(now.toString(), status.verifiedAt)
            assertEquals(now, repository.profileState.ageVerifiedAt)
            assertEquals("provider_callback", repository.records.single().method)
            assertEquals("provider-ref-1", repository.records.single().providerReference)
        }

    @Test
    fun requirementsAdvertisesOnlyManualReviewWithoutProvider() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                )

            val requirements = service.requirements(userId)

            assertEquals(1, requirements.acceptedMethods.size)
            assertEquals("manual_review", requirements.acceptedMethods.single().method)
        }

    @Test
    fun startRejectsProviderMethodWhenNoProviderConfigured() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(
                        userId,
                        StartAgeVerificationRequestDto(confirmedAdult = true, method = "provider_hosted"),
                    )
                }

            assertEquals("INVALID_VERIFICATION_METHOD", error.code)
        }

    @Test
    fun requirementsAdvertisesProviderMethodWhenConfigured() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                    provider = testProvider(),
                )

            val requirements = service.requirements(userId)

            assertEquals(2, requirements.acceptedMethods.size)
            assertEquals(
                listOf("manual_review", "provider_hosted"),
                requirements.acceptedMethods.map { it.method },
            )
            assertEquals("Persona ID", requirements.acceptedMethods[1].label)
        }

    @Test
    fun startWithProviderMethodReturnsPendingRedirectAndPersistsProvider() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock, provider = testProvider())

            val status =
                service.start(
                    userId,
                    StartAgeVerificationRequestDto(confirmedAdult = true, method = "provider_hosted"),
                )

            assertEquals("pending", status.status)
            assertNotNull(status.redirectUrl)
            assertNotNull(status.providerReference)
            val record = repository.records.single()
            assertEquals("provider_hosted", record.method)
            assertEquals("persona", record.provider)
            assertEquals(status.providerReference, record.providerReference)
        }

    @Test
    fun manualReviewStillWorksWithProviderConfigured() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service = AgeVerificationService(repository, clock, provider = testProvider())

            val status = service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))

            assertEquals("pending", status.status)
            assertEquals(null, status.redirectUrl)
            assertEquals("manual_review", repository.records.single().method)
        }

    @Test
    fun requirementsInEnhancedMarketAcceptsOnlyTheProviderMethod() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                    provider = testProvider(),
                    marketPolicy = enhancedMarkets("uk"),
                )

            // Mixed case proves the market token is normalized before the policy sees it.
            val requirements = service.requirements(userId, market = "UK")

            assertEquals(true, requirements.enhancedRequired)
            assertEquals(listOf("provider_hosted"), requirements.acceptedMethods.map { it.method })
        }

    @Test
    fun requirementsMarketFlagIsIgnoredWithoutAProvider() =
        runBlocking {
            val userId = UUID.randomUUID()
            val service =
                AgeVerificationService(
                    InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01"))),
                    clock,
                    marketPolicy = enhancedMarkets("uk"),
                )

            // Fail-open: a flagged market without a configured provider must not
            // strand users with no accepted verification method.
            val requirements = service.requirements(userId, market = "uk")

            assertEquals(false, requirements.enhancedRequired)
            assertEquals(listOf("manual_review"), requirements.acceptedMethods.map { it.method })
        }

    @Test
    fun startRejectsManualReviewInEnhancedMarket() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service =
                AgeVerificationService(
                    repository,
                    clock,
                    provider = testProvider(),
                    marketPolicy = enhancedMarkets("uk"),
                )

            val error =
                assertFailsWith<VerificationException> {
                    service.start(
                        userId,
                        StartAgeVerificationRequestDto(confirmedAdult = true, market = "uk"),
                    )
                }

            assertEquals("ENHANCED_VERIFICATION_REQUIRED", error.code)
            assertEquals(0, repository.records.size)
        }

    @Test
    fun startAllowsProviderMethodInEnhancedMarket() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service =
                AgeVerificationService(
                    repository,
                    clock,
                    provider = testProvider(),
                    marketPolicy = enhancedMarkets("uk"),
                )

            val status =
                service.start(
                    userId,
                    StartAgeVerificationRequestDto(confirmedAdult = true, method = "provider_hosted", market = "uk"),
                )

            assertEquals("pending", status.status)
            assertEquals("provider_hosted", repository.records.single().method)
        }

    @Test
    fun baselineMarketsKeepManualReviewWithAPolicyConfigured() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val service =
                AgeVerificationService(
                    repository,
                    clock,
                    provider = testProvider(),
                    marketPolicy = enhancedMarkets("uk"),
                )

            val status =
                service.start(
                    userId,
                    StartAgeVerificationRequestDto(confirmedAdult = true, market = "us"),
                )

            assertEquals("pending", status.status)
            assertEquals("manual_review", repository.records.single().method)
        }

    @Test
    fun approvedReviewPublishesRiskLoweringSignal() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val riskSignals = RecordingVerificationRiskSignals()
            val service = AgeVerificationService(repository, clock, verificationRiskSignals = riskSignals)
            service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val verificationId =
                repository.records
                    .single()
                    .id
                    .toString()

            service.review(
                verificationId,
                AdminAgeVerificationReviewRequestDto(status = "approved", reason = "manual age check"),
                actorId = "admin-1",
            )

            assertEquals(listOf(userId), riskSignals.passedUserIds)
        }

    @Test
    fun rejectedOutcomesDoNotPublishRiskSignalAndVerifiedCallbackDoes() =
        runBlocking {
            val userId = UUID.randomUUID()
            val repository = InMemoryAgeVerificationRepository(profile(userId, birthdate = LocalDate.parse("1990-01-01")))
            val riskSignals = RecordingVerificationRiskSignals()
            val service = AgeVerificationService(repository, clock, verificationRiskSignals = riskSignals)
            service.start(userId, StartAgeVerificationRequestDto(confirmedAdult = true))
            val verificationId =
                repository.records
                    .single()
                    .id
                    .toString()

            service.review(
                verificationId,
                AdminAgeVerificationReviewRequestDto(status = "rejected", reason = "could not verify"),
                actorId = "admin-1",
            )
            assertEquals(emptyList(), riskSignals.passedUserIds)

            service.callback(
                AgeVerificationCallbackRequestDto(
                    userId = userId.toString(),
                    provider = "persona",
                    providerReference = "provider-ref-9",
                    status = "verified",
                ),
                actorId = "provider-worker",
                fallbackReason = "provider callback",
            )
            assertEquals(listOf(userId), riskSignals.passedUserIds)
        }

    private fun enhancedMarkets(vararg markets: String): AgeVerificationMarketPolicy = AgeVerificationMarketPolicy { market -> market in markets }

    private fun testProvider(): AgeVerificationProvider =
        RedirectAgeVerificationProvider(
            providerName = "persona",
            label = "Persona ID",
            redirectBaseUrl = "https://verify.example.com/start",
        )

    private fun profile(
        userId: UUID,
        birthdate: LocalDate?,
    ): AgeVerificationProfileState =
        AgeVerificationProfileState(
            userId = userId,
            birthdate = birthdate,
            ageVerifiedAt = null,
        )
}

private class RecordingVerificationRiskSignals : com.pynapli.server.safety.VerificationRiskSignalPublisher {
    val passedUserIds = mutableListOf<UUID>()

    override suspend fun recordAgeVerificationPassed(userId: UUID) {
        passedUserIds += userId
    }
}

private class InMemoryAgeVerificationRepository(
    initialProfileState: AgeVerificationProfileState,
) : AgeVerificationRepository {
    var profileState = initialProfileState
        private set
    val records = mutableListOf<AgeVerificationRecord>()

    override suspend fun getProfileState(userId: UUID): AgeVerificationProfileState? = profileState.takeIf { it.userId == userId }

    override suspend fun latestForUser(userId: UUID): AgeVerificationRecord? = records.filter { it.userId == userId }.maxByOrNull { it.requestedAt }

    override suspend fun findById(verificationId: UUID): AgeVerificationRecord? = records.firstOrNull { it.id == verificationId }

    override suspend fun findByProviderReference(
        provider: String,
        providerReference: String,
    ): AgeVerificationRecord? = records.firstOrNull { it.provider == provider && it.providerReference == providerReference }

    override suspend fun createPending(
        verificationId: UUID,
        userId: UUID,
        market: String,
        method: String,
        provider: String,
        providerReference: String?,
        requestedAt: Instant,
    ): AgeVerificationRecord {
        val record =
            AgeVerificationRecord(
                id = verificationId,
                userId = userId,
                market = market,
                method = method,
                provider = provider,
                providerReference = providerReference,
                status = "pending",
                requestedAt = requestedAt,
                verifiedAt = null,
                expiresAt = null,
                reviewedAt = null,
                reviewerId = null,
                reviewReason = null,
            )
        records += record
        return record
    }

    override suspend fun recordCallback(
        verificationId: UUID,
        userId: UUID,
        market: String,
        method: String,
        provider: String,
        providerReference: String?,
        status: String,
        verifiedAt: Instant?,
        expiresAt: Instant?,
        reviewerId: String,
        reason: String?,
        reviewedAt: Instant,
    ): AgeVerificationRecord {
        val record =
            AgeVerificationRecord(
                id = verificationId,
                userId = userId,
                market = market,
                method = method,
                provider = provider,
                providerReference = providerReference,
                status = status,
                requestedAt = reviewedAt,
                verifiedAt = verifiedAt,
                expiresAt = expiresAt,
                reviewedAt = reviewedAt,
                reviewerId = reviewerId,
                reviewReason = reason,
            )
        records.removeAll { it.id == verificationId }
        records += record
        if (status == "verified" && verifiedAt != null) {
            profileState = profileState.copy(ageVerifiedAt = verifiedAt)
        }
        return record
    }

    override suspend fun review(
        verificationId: UUID,
        status: String,
        verifiedAt: Instant?,
        expiresAt: Instant?,
        reviewerId: String,
        reason: String?,
        reviewedAt: Instant,
    ): AgeVerificationRecord? {
        val index = records.indexOfFirst { it.id == verificationId }
        if (index == -1) return null
        val record =
            records[index].copy(
                status = status,
                verifiedAt = verifiedAt,
                expiresAt = expiresAt,
                reviewedAt = reviewedAt,
                reviewerId = reviewerId,
                reviewReason = reason,
            )
        records[index] = record
        if (status == "verified" && verifiedAt != null) {
            profileState = profileState.copy(ageVerifiedAt = verifiedAt)
        }
        return record
    }
}
