package com.pynapli.server.auth

import com.pynapli.server.auth.security.PasswordHash
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.InMemoryEmailSignupRepository
import com.pynapli.server.testsupport.denyingRateLimitService
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.dto.ReauthCredentialsDto
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AuthServiceTest {
    @Test
    fun signupCreatesSessionAndMeCanAuthenticate() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val session = signup(service, repository, deviceId = "device-1", platform = "android", appVersion = "0.1")

            val user = service.authenticate(session.accessToken)

            assertEquals(session.user.userId, user.id.toString())
            assertEquals("active", user.status)
        }

    @Test
    fun loginRejectsWrongPassword() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            signup(service, repository)

            val error =
                assertFailsWith<AuthException> {
                    service.loginEmail("alex@example.com", "wrong horse battery", null, null, null)
                }

            assertEquals("INVALID_CREDENTIALS", error.code)
        }

    @Test
    fun refreshRotatesTokens() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)

            val refreshed = service.refresh(session.refreshToken)

            assertEquals(session.user.userId, refreshed.user.userId)
            assertNotEquals(session.accessToken, refreshed.accessToken)
            assertNotEquals(session.refreshToken, refreshed.refreshToken)
        }

    @Test
    fun aRetriedRefreshWithTheConsumedTokenReturnsTheSameSession() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)

            val refreshed = service.refresh(session.refreshToken)
            val retried = service.refresh(session.refreshToken)

            assertEquals(refreshed, retried)
            service.authenticate(retried.accessToken)
            Unit
        }

    @Test
    fun refreshInvalidatesCachedOldAccessToken() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)
            service.authenticate(session.accessToken)

            service.refresh(session.refreshToken)

            val error =
                assertFailsWith<AuthException> {
                    service.authenticate(session.accessToken)
                }
            assertEquals("UNAUTHENTICATED", error.code)
        }

    @Test
    fun logoutInvalidatesCachedAccessToken() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)
            service.authenticate(session.accessToken)

            assertEquals(true, service.logout(session.accessToken))

            val error =
                assertFailsWith<AuthException> {
                    service.authenticate(session.accessToken)
                }
            assertEquals("UNAUTHENTICATED", error.code)
        }

    // Privacy review F3: only real use counts as activity, and logout ends presence.
    @Test
    fun authenticateWithoutActivityNeverRunsThePresenceHook() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val active = mutableListOf<UUID>()
            val service = AuthService(repository, onAuthenticated = { active += it })
            val session = signup(service, repository)
            val userId = UUID.fromString(session.user.userId)

            service.authenticateWithoutActivity(session.accessToken)
            assertEquals(emptyList(), active)
            service.authenticate(session.accessToken)
            assertEquals(listOf(userId), active)
        }

    @Test
    fun logoutEndsPresenceForTheSignedOutUserAndCountsAsNoActivity() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val active = mutableListOf<UUID>()
            val ended = mutableListOf<UUID>()
            val service = AuthService(repository, onAuthenticated = { active += it }, onPresenceEnded = { ended += it })
            val session = signup(service, repository)

            assertEquals(true, service.logout(session.accessToken))
            assertEquals(listOf(UUID.fromString(session.user.userId)), ended)
            assertEquals(emptyList(), active)

            // An unknown token revokes nothing and ends nothing.
            assertEquals(false, service.logout("not-a-token"))
            assertEquals(1, ended.size)
        }

    @Test
    fun aFailingPresenceEndNeverFailsLogout() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository, onPresenceEnded = { error("redis down") })
            val session = signup(service, repository)

            assertEquals(true, service.logout(session.accessToken))
        }

    @Test
    fun userCacheInvalidationForcesFreshAccountStatusCheck() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)
            val userId = UUID.fromString(session.user.userId)
            service.authenticate(session.accessToken)
            repository.setUserStatus(userId, "deleted")

            service.invalidateCachedSessionsForUser(userId)

            val error =
                assertFailsWith<AuthException> {
                    service.authenticate(session.accessToken)
                }
            assertEquals("ACCOUNT_NOT_ACTIVE", error.code)
        }

    @Test
    fun suspendedCurrentUserCannotAuthenticateExistingSession() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            val session = signup(service, repository)
            repository.setUserStatus(UUID.fromString(session.user.userId), "suspended")

            val error =
                assertFailsWith<AuthException> {
                    service.authenticate(session.accessToken)
                }

            assertEquals("ACCOUNT_NOT_ACTIVE", error.code)
        }

    @Test
    fun shortPasswordIsRejected() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val error =
                assertFailsWith<AuthException> {
                    signup(service, repository, password = "short")
                }

            assertEquals("PASSWORD_TOO_SHORT", error.code)
        }

    @Test
    fun tenCharactersIsEnoughAndNineIsNot() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val nine = assertFailsWith<AuthException> { signup(service, repository, email = "nine@example.com", password = "nine-char") }
            assertEquals("PASSWORD_TOO_SHORT", nine.code)

            val session = signup(service, repository, email = "ten@example.com", password = "ten-chars!")
            assertTrue(session.accessToken.isNotBlank())
        }

    @Test
    fun aCommonPasswordIsRefusedTheSameForAMemberAndAStranger() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)
            signup(service, repository, email = "member@example.com")

            // Checked before any address lookup, case-insensitively: identical for both addresses.
            val member = assertFailsWith<AuthException> { signup(service, repository, email = "member@example.com", password = "Password123") }
            val stranger = assertFailsWith<AuthException> { signup(service, repository, email = "stranger@example.com", password = "PASSWORD123") }

            assertEquals("PASSWORD_TOO_COMMON", member.code)
            assertEquals(member.code, stranger.code)
        }

    @Test
    fun signupStoresBirthdateAndAcceptanceState() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val session = signup(service, repository, birthdate = "1990-05-13")
            val profile = repository.signupProfiles.getValue(UUID.fromString(session.user.userId))

            assertEquals(LocalDate.parse("1990-05-13"), profile.birthdate)
            assertEquals(true, profile.adultConfirmed)
            assertEquals(true, profile.termsAccepted)
            assertEquals(true, profile.privacyAccepted)
        }

    @Test
    fun signupRequiresBirthdate() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val error =
                assertFailsWith<AuthException> {
                    signup(service, repository, birthdate = null)
                }

            assertEquals("BIRTHDATE_REQUIRED", error.code)
        }

    @Test
    fun signupRejectsUnderageBirthdate() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val error =
                assertFailsWith<AuthException> {
                    signup(service, repository, birthdate = "2010-01-01")
                }

            assertEquals("AGE_RESTRICTED", error.code)
        }

    @Test
    fun signupRequiresAgeAndTermsAcceptance() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository)

            val adultError =
                assertFailsWith<AuthException> {
                    signup(service, repository, confirmedAdult = false)
                }
            val termsError =
                assertFailsWith<AuthException> {
                    signup(service, repository, acceptedTerms = false)
                }
            val privacyError =
                assertFailsWith<AuthException> {
                    signup(service, repository, acceptedPrivacy = false)
                }

            assertEquals("ADULT_CONFIRMATION_REQUIRED", adultError.code)
            assertEquals("TERMS_ACCEPTANCE_REQUIRED", termsError.code)
            assertEquals("PRIVACY_ACCEPTANCE_REQUIRED", privacyError.code)
        }

    @Test
    fun signupRejectsRateLimitedEmailBeforeCreatingUser() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository, rateLimitService = denyingRateLimitService())

            val error =
                assertFailsWith<AuthException> {
                    signup(service, repository, rateLimitService = denyingRateLimitService())
                }

            assertEquals("RATE_LIMITED", error.code)
            assertEquals(0, repository.signupProfiles.size)
        }

    @Test
    fun loginRejectsRateLimitedEmailBeforeCredentialLookup() =
        runBlocking {
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository, rateLimitService = denyingRateLimitService())

            val error =
                assertFailsWith<AuthException> {
                    service.loginEmail("alex@example.com", "correct horse battery", null, null, null)
                }

            assertEquals("RATE_LIMITED", error.code)
        }

    @Test
    fun signupRaisesAccountFarmSignalOnceTooManyAccountsShareADevice() =
        runBlocking {
            val ledger = InMemoryDeviceFarmRepository()
            val publisher = RecordingDeviceRiskSignalPublisher()
            val repository = InMemoryAuthRepository()
            val service =
                AuthService(
                    repository,
                    deviceFarmRepository = ledger,
                    deviceRiskSignalPublisher = publisher,
                    deviceLedgerKey = LEDGER_TOKENS::deviceLedgerKey,
                )

            // First three accounts on the same device stay under the threshold (4).
            signup(service, repository, email = "farm1@example.com", deviceId = "farm-device")
            signup(service, repository, email = "farm2@example.com", deviceId = "farm-device")
            signup(service, repository, email = "farm3@example.com", deviceId = "farm-device")
            assertEquals(0, publisher.signals.size)

            // The fourth account from the same device crosses the threshold and raises the signal.
            signup(service, repository, email = "farm4@example.com", deviceId = "farm-device")
            assertEquals(1, publisher.signals.size)
            assertEquals(4, publisher.signals.single().distinctAccountCount)
            assertEquals(24L, publisher.signals.single().windowHours)
        }

    /** SEC-7 (#14): the ledger holds a K2-keyed code, never the raw id or its bare SHA-256. */
    @Test
    fun theDeviceLedgerStoresAKeyedCodeNotABareHash() =
        runBlocking<Unit> {
            val ledger = InMemoryDeviceFarmRepository()
            val repository = InMemoryAuthRepository()
            val service =
                AuthService(
                    repository,
                    deviceFarmRepository = ledger,
                    deviceLedgerKey = LEDGER_TOKENS::deviceLedgerKey,
                )

            signup(service, repository, email = "keyed@example.com", deviceId = "device-123")

            val stored = ledger.storedHashes().single()
            assertEquals(LEDGER_TOKENS.deviceLedgerKey("device-123"), stored)
            assertTrue(
                stored != "device-123" && stored !=
                    com.pynapli.server.auth.security.Sha256
                        .hash("device-123"),
            )
        }

    @Test
    fun withoutALedgerKeyNothingIsRecorded() =
        runBlocking<Unit> {
            val ledger = InMemoryDeviceFarmRepository()
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository, deviceFarmRepository = ledger)

            signup(service, repository, email = "unkeyed@example.com", deviceId = "device-123")

            assertTrue(ledger.storedHashes().isEmpty())
        }

    @Test
    fun signupAndLoginRecordAuthoritativeProductMetrics() =
        runBlocking {
            val metrics =
                com.pynapli.server.metrics
                    .ProductMetrics()
            val repository = InMemoryAuthRepository()
            val service = AuthService(repository, productMetrics = metrics)

            signup(service, repository, email = "kpi@example.com", password = "correct horse battery")
            service.loginEmail("kpi@example.com", "correct horse battery", null, null, null)

            assertEquals(1, metrics.countFor(com.pynapli.server.metrics.ProductMetrics.SIGNUP))
            assertEquals(1, metrics.countFor(com.pynapli.server.metrics.ProductMetrics.LOGIN))
        }

    @Test
    fun signupWithoutDeviceIdNeverRaisesAFarmSignal() =
        runBlocking {
            val ledger = InMemoryDeviceFarmRepository()
            val publisher = RecordingDeviceRiskSignalPublisher()
            val repository = InMemoryAuthRepository()
            val service =
                AuthService(
                    repository,
                    deviceFarmRepository = ledger,
                    deviceRiskSignalPublisher = publisher,
                    deviceLedgerKey = LEDGER_TOKENS::deviceLedgerKey,
                )

            repeat(6) { index -> signup(service, repository, email = "nodevice$index@example.com", deviceId = null) }

            assertEquals(0, publisher.signals.size)
        }
}

/** An account through the real (in-memory) verified email sign-up, then its first session. */
private suspend fun signup(
    service: AuthService,
    repository: InMemoryAuthRepository,
    email: String = "alex@example.com",
    password: String = "correct horse battery",
    birthdate: String? = "1990-01-01",
    confirmedAdult: Boolean = true,
    acceptedTerms: Boolean = true,
    acceptedPrivacy: Boolean = true,
    deviceId: String? = null,
    platform: String? = null,
    appVersion: String? = null,
    rateLimitService: RateLimitService? = null,
    passwordHasher: PasswordHasher = PasswordHasher(iterations = 1_000),
) = service.signUpVerified(
    email = email,
    password = password,
    birthdate = birthdate,
    deviceId = deviceId,
    platform = platform,
    appVersion = appVersion,
    repository = InMemoryEmailSignupRepository(repository),
    rateLimitService = rateLimitService,
    passwordHasher = passwordHasher,
    confirmedAdult = confirmedAdult,
    acceptedTerms = acceptedTerms,
    acceptedPrivacy = acceptedPrivacy,
)

private class InMemoryAuthRepository : AuthRepository {
    private val users = linkedMapOf<UUID, UserRecord>()
    private val identitiesByEmailHash = linkedMapOf<String, EmailIdentityRecord>()
    private val sessions = linkedMapOf<UUID, SessionRecord>()
    private val replays = linkedMapOf<UUID, InMemoryReplay>()
    val signupProfiles = linkedMapOf<UUID, SignupProfile>()

    override suspend fun createEmailUser(
        userId: UUID,
        identityId: UUID,
        emailHash: String,
        passwordHash: PasswordHash,
        birthdate: LocalDate,
        displayAge: Int,
        adultConfirmedAt: Instant,
        termsAcceptedAt: Instant,
        termsVersion: String,
        privacyAcceptedAt: Instant,
        privacyVersion: String,
    ): UserRecord {
        if (identitiesByEmailHash.containsKey(emailHash)) throw AuthException("EMAIL_ALREADY_EXISTS")
        val user = UserRecord(userId, "active")
        users[userId] = user
        identitiesByEmailHash[emailHash] = EmailIdentityRecord(userId, passwordHash, "active")
        signupProfiles[userId] =
            SignupProfile(
                birthdate = birthdate,
                displayAge = displayAge,
                adultConfirmed = adultConfirmedAt == termsAcceptedAt,
                termsAccepted = termsVersion.isNotBlank(),
                privacyAccepted = privacyVersion.isNotBlank(),
            )
        return user
    }

    override suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord? = identitiesByEmailHash[emailHash]

    override suspend fun findUser(userId: UUID): UserRecord? = users[userId]

    override suspend fun createSession(
        sessionId: UUID,
        userId: UUID,
        accessTokenHash: String,
        refreshTokenHash: String,
        deviceId: String?,
        platform: String?,
        appVersion: String?,
        accessExpiresAt: Instant,
        refreshExpiresAt: Instant,
    ): SessionRecord {
        val session =
            SessionRecord(
                id = sessionId,
                userId = userId,
                accessTokenHash = accessTokenHash,
                refreshTokenHash = refreshTokenHash,
                accessExpiresAt = accessExpiresAt,
                refreshExpiresAt = refreshExpiresAt,
                revokedAt = null,
                userStatus = users[userId]?.status ?: "active",
            )
        sessions[sessionId] = session
        return session
    }

    override suspend fun findSessionByAccessTokenHash(tokenHash: String): SessionRecord? = sessions.values.firstOrNull { it.accessTokenHash == tokenHash }?.withCurrentUserStatus()

    override suspend fun findSessionByRefreshTokenHash(tokenHash: String): SessionRecord? = sessions.values.firstOrNull { it.refreshTokenHash == tokenHash }?.withCurrentUserStatus()

    override suspend fun rotateSession(
        sessionId: UUID,
        presentedRefreshTokenHash: String,
        accessTokenHash: String,
        refreshTokenHash: String,
        accessExpiresAt: Instant,
        refreshExpiresAt: Instant,
        replayNonce: ByteArray,
        replayCiphertext: ByteArray,
        replayExpiresAt: Instant,
    ): SessionRecord? {
        val current = sessions[sessionId] ?: return null
        if (current.revokedAt != null || current.refreshTokenHash != presentedRefreshTokenHash) return null
        val rotated =
            current.copy(
                accessTokenHash = accessTokenHash,
                refreshTokenHash = refreshTokenHash,
                accessExpiresAt = accessExpiresAt,
                refreshExpiresAt = refreshExpiresAt,
            )
        sessions[sessionId] = rotated
        replays[sessionId] = InMemoryReplay(presentedRefreshTokenHash, replayNonce, replayCiphertext, replayExpiresAt)
        return rotated.withCurrentUserStatus()
    }

    override suspend fun findRefreshReplay(previousRefreshTokenHash: String): RefreshReplayRecord? {
        val (sessionId, replay) = replays.entries.firstOrNull { it.value.previousRefreshTokenHash == previousRefreshTokenHash } ?: return null
        val session = sessions[sessionId]?.takeIf { it.revokedAt == null } ?: return null
        return RefreshReplayRecord(session.withCurrentUserStatus(), replay.nonce, replay.ciphertext, replay.expiresAt)
    }

    override suspend fun revokeSession(sessionId: UUID): Boolean {
        val current = sessions[sessionId] ?: return false
        sessions[sessionId] = current.copy(revokedAt = Instant.now())
        replays.remove(sessionId)
        return true
    }

    // Reuse detection and the step-up are covered against Postgres (RefreshRotationIntegrationTest,
    // ReauthIntegrationTest); this fake keeps no consumed-token history.
    override suspend fun findConsumedRefreshToken(tokenHash: String): ConsumedRefreshTokenRecord? = null

    override suspend fun findSessionSignedInAt(accessTokenHash: String): Instant? = sessions.values.firstOrNull { it.accessTokenHash == accessTokenHash && it.revokedAt == null }?.let { Instant.now() }

    override suspend fun findPasswordHash(userId: UUID): PasswordHash? = identitiesByEmailHash.values.firstOrNull { it.userId == userId }?.passwordHash

    private class InMemoryReplay(
        val previousRefreshTokenHash: String,
        val nonce: ByteArray,
        val ciphertext: ByteArray,
        val expiresAt: Instant,
    )

    fun setUserStatus(
        userId: UUID,
        status: String,
    ) {
        users[userId] = users.getValue(userId).copy(status = status)
        identitiesByEmailHash.replaceAll { _, identity ->
            if (identity.userId == userId) identity.copy(userStatus = status) else identity
        }
    }

    private fun SessionRecord.withCurrentUserStatus(): SessionRecord = copy(userStatus = users[userId]?.status ?: userStatus)
}

private data class SignupProfile(
    val birthdate: LocalDate,
    val displayAge: Int,
    val adultConfirmed: Boolean,
    val termsAccepted: Boolean,
    val privacyAccepted: Boolean,
)

private val LEDGER_TOKENS =
    com.pynapli.server.contactblocks.ContactBlockTokens
        .localDevelopment()

private class InMemoryDeviceFarmRepository : DeviceFarmRepository {
    private data class Link(
        val deviceHash: String,
        val userId: UUID,
        val createdAt: Instant,
    )

    private val links = mutableListOf<Link>()

    fun storedHashes(): List<String> = links.map { it.deviceHash }

    override suspend fun linkDeviceToAccount(
        deviceHash: String,
        userId: UUID,
        occurredAt: Instant,
    ) {
        if (links.none { it.deviceHash == deviceHash && it.userId == userId }) {
            links += Link(deviceHash, userId, occurredAt)
        }
    }

    override suspend fun countDistinctAccountsForDevice(
        deviceHash: String,
        since: Instant,
    ): Int =
        links
            .filter { it.deviceHash == deviceHash && !it.createdAt.isBefore(since) }
            .map { it.userId }
            .distinct()
            .size
}

private data class RecordedDeviceFarmSignal(
    val userId: UUID,
    val distinctAccountCount: Int,
    val windowHours: Long,
)

private class RecordingDeviceRiskSignalPublisher : com.pynapli.server.safety.DeviceRiskSignalPublisher {
    val signals = mutableListOf<RecordedDeviceFarmSignal>()

    override suspend fun recordDeviceAccountFarm(
        userId: UUID,
        distinctAccountCount: Int,
        windowHours: Long,
    ) {
        signals += RecordedDeviceFarmSignal(userId, distinctAccountCount, windowHours)
    }
}

class AuthLoginRateLimitTest {
    private val limits = CountingRateLimitRepository()
    private val rateLimits = RateLimitService(limits)
    private val accounts = InMemoryAuthRepository()
    private val service =
        AuthService(
            repository = accounts,
            passwordHasher = PasswordHasher(iterations = 1_000),
            rateLimitService = rateLimits,
        )

    // Sign-up shares the limiter, so the Redis-down case below covers it too.
    private suspend fun signup() =
        service.signUpVerified(
            email = EMAIL,
            password = PASSWORD,
            repository = InMemoryEmailSignupRepository(accounts),
            rateLimitService = rateLimits,
        )

    private suspend fun login(
        password: String,
        clientIp: String,
    ) = service.loginEmail(EMAIL, password, "device", "android", "1.0", clientIp = clientIp)

    @Test
    fun anAttackerElsewhereCannotLockTheRealUserOutWithBadPasswords() =
        runBlocking {
            signup()
            repeat(40) { runCatching { login("wrong password guess", ATTACKER_IP) } }

            val session = login(PASSWORD, REAL_USER_IP)
            assertEquals(false, session.accessToken.isEmpty())
        }

    @Test
    fun guessingFromOneAddressStopsAfterTenFailuresEvenWithTheRightPassword() =
        runBlocking {
            signup()
            repeat(10) {
                assertEquals("INVALID_CREDENTIALS", assertFailsWith<AuthException> { login("wrong password guess", ATTACKER_IP) }.code)
            }

            assertEquals("RATE_LIMITED", assertFailsWith<AuthException> { login(PASSWORD, ATTACKER_IP) }.code)
            // Guessing at an account that doesn't exist counts the same way.
            repeat(10) { runCatching { service.loginEmail("nobody@example.com", "a long enough guess", null, null, null, clientIp = ATTACKER_IP) } }
            assertEquals(
                "RATE_LIMITED",
                assertFailsWith<AuthException> { service.loginEmail("nobody@example.com", "a long enough guess", null, null, null, clientIp = ATTACKER_IP) }.code,
            )
        }

    @Test
    fun rotatingAddressesInsideOneIpv6Slash64IsStillOneAddress() =
        runBlocking {
            signup()
            // SEC-1: a fresh source address per guess inside one /64 doesn't buy fresh budgets.
            repeat(10) { index ->
                assertEquals("INVALID_CREDENTIALS", assertFailsWith<AuthException> { login("wrong password guess", "2001:db8:77:1:$index::1") }.code)
            }
            assertEquals("RATE_LIMITED", assertFailsWith<AuthException> { login(PASSWORD, "2001:db8:77:1:abcd::9") }.code)
            // Another /64 (a different client) is unaffected.
            assertEquals(false, login(PASSWORD, "2001:db8:77:2::1").accessToken.isEmpty())
        }

    @Test
    fun stepUpPasswordChecksStopAtTenAnHourPerAccount() =
        runBlocking {
            val session = signup()
            val userId = UUID.fromString(session.user.userId)
            // SEC-1: asking for credentials spends nothing; only a real check does.
            repeat(15) {
                assertEquals("REAUTH_REQUIRED", assertFailsWith<AuthException> { service.requireRecentAuthentication(session.accessToken, userId, null) }.code)
            }
            repeat(10) {
                assertEquals(
                    "REAUTH_FAILED",
                    assertFailsWith<AuthException> {
                        service.requireRecentAuthentication(session.accessToken, userId, ReauthCredentialsDto(EMAIL, "wrong password guess"))
                    }.code,
                )
            }
            assertEquals(
                "RATE_LIMITED",
                assertFailsWith<AuthException> {
                    service.requireRecentAuthentication(session.accessToken, userId, ReauthCredentialsDto(EMAIL, PASSWORD))
                }.code,
            )
        }

    @Test
    fun theSharedAddressAndNetworkKeyBucketsIpv6ToItsSlash64() {
        assertEquals("a@x.com|2001:db8:1:2::/64", AuthRateLimitGuard.addressAndNetwork("a@x.com", "2001:db8:1:2:3:4:5:6"))
        assertEquals("a@x.com|203.0.113.9", AuthRateLimitGuard.addressAndNetwork("a@x.com", " 203.0.113.9 "))
        assertEquals("a@x.com|unknown-address", AuthRateLimitGuard.addressAndNetwork("a@x.com", null))
    }

    @Test
    fun successfulSignInsNeverSpendTheFailureBudget() =
        runBlocking {
            signup()
            repeat(30) { login(PASSWORD, REAL_USER_IP) }
            repeat(9) { runCatching { login("one typo too many", REAL_USER_IP) } }

            assertEquals(false, login(PASSWORD, REAL_USER_IP).accessToken.isEmpty())
        }

    @Test
    fun pastThePerAccountCeilingAttemptsAreSlowedNotRefused() =
        runBlocking {
            val slowdowns = mutableListOf<Long>()
            val guard = AuthRateLimitGuard(RateLimitService(limits), slowdown = { slowdowns += it })

            // A distributed attack: 100 failures from addresses that each stay under their own limit.
            repeat(100) { index -> guard.recordLoginFailure(EMAIL, "198.51.100.${index % 50}") }
            guard.beforeLoginAttempt(EMAIL, "203.0.113.200")
            assertEquals(listOf(AuthRateLimitGuard.LOGIN_SLOWDOWN_MILLIS), slowdowns)

            guard.beforeLoginAttempt("someone.else@example.com", "203.0.113.200")
            assertEquals(1, slowdowns.size, "other accounts are not slowed")
        }

    @Test
    fun whileRedisIsDownSignUpSignInAndRefreshStillWorkUnderAnInProcessLimit() =
        runBlocking {
            limits.down = true

            val session = signup()
            assertEquals(false, service.refresh(session.refreshToken).accessToken.isEmpty())
            assertEquals(false, login(PASSWORD, REAL_USER_IP).accessToken.isEmpty())
            // Still bounded: guessing from one address stops on the in-process counters.
            repeat(10) { runCatching { login("wrong password guess", ATTACKER_IP) } }
            assertEquals("RATE_LIMITED", assertFailsWith<AuthException> { login(PASSWORD, ATTACKER_IP) }.code)
        }

    private companion object {
        const val EMAIL = "alex@example.com"
        const val PASSWORD = "correct horse battery"
        const val ATTACKER_IP = "198.51.100.66"
        const val REAL_USER_IP = "203.0.113.20"
    }
}

/**
 * Sign-in must not say whether an address is a member: an unknown address costs the same password
 * check as a wrong password and gets the same answer. Asserts the work done, not wall-clock time.
 */
class LoginMembershipOracleTest {
    private val hasher = CountingPasswordHasher()
    private val repository = InMemoryAuthRepository()
    private val service = AuthService(repository, passwordHasher = hasher)

    private suspend fun signupMember() = signup(service, repository, email = MEMBER, password = PASSWORD, passwordHasher = hasher)

    @Test
    fun anUnknownAddressCostsOnePasswordCheckAtTheCurrentParameters() =
        runBlocking {
            signupMember()

            val unknown = assertFailsWith<AuthException> { service.loginEmail(STRANGER, PASSWORD, null, null, null) }
            assertEquals(listOf(hasher.iterations), hasher.verifiedIterations)

            hasher.verifiedIterations.clear()
            val wrongPassword = assertFailsWith<AuthException> { service.loginEmail(MEMBER, WRONG_PASSWORD, null, null, null) }
            assertEquals(listOf(hasher.iterations), hasher.verifiedIterations)

            assertEquals("INVALID_CREDENTIALS", unknown.code)
            assertEquals(wrongPassword.code, unknown.code)
        }

    @Test
    fun anUnknownAddressGetsTheWrongPasswordResponseFieldForField() =
        testApplication {
            signupMember()
            repository.setUserStatus(UUID.fromString(signup(service, repository, email = SUSPENDED, password = PASSWORD, passwordHasher = hasher).user.userId), "suspended")
            application {
                configureSerialization()
                configureStatusPages()
                configureAuthRoutes(service)
            }

            suspend fun login(
                email: String,
                password: String,
            ): HttpResponse =
                client.post("/v1/auth/email/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"$email","password":"$password"}""")
                }

            val wrongPassword = login(MEMBER, WRONG_PASSWORD)
            val unknown = login(STRANGER, WRONG_PASSWORD)
            val suspendedWrongPassword = login(SUSPENDED, WRONG_PASSWORD)

            assertEquals(HttpStatusCode.Unauthorized, wrongPassword.status)
            val expectedBody = wrongPassword.bodyAsText()
            assertTrue(expectedBody.contains("\"INVALID_CREDENTIALS\""), expectedBody)
            for (response in listOf(unknown, suspendedWrongPassword)) {
                assertEquals(wrongPassword.status, response.status)
                assertEquals(expectedBody, response.bodyAsText())
                assertEquals(wrongPassword.comparableHeaders(), response.comparableHeaders())
            }

            // Account status is only revealed to someone who knows the password.
            val suspendedRightPassword = login(SUSPENDED, PASSWORD)
            assertEquals(HttpStatusCode.Forbidden, suspendedRightPassword.status)
            assertTrue(suspendedRightPassword.bodyAsText().contains("\"ACCOUNT_NOT_ACTIVE\""))
        }

    @Test
    fun aNonActiveAccountRevealsItsStatusOnlyAfterTheRightPassword() =
        runBlocking {
            val userId = UUID.fromString(signupMember().user.userId)
            repository.setUserStatus(userId, "banned")

            val wrong = assertFailsWith<AuthException> { service.loginEmail(MEMBER, WRONG_PASSWORD, null, null, null) }
            assertEquals("INVALID_CREDENTIALS", wrong.code)
            val right = assertFailsWith<AuthException> { service.loginEmail(MEMBER, PASSWORD, null, null, null) }
            assertEquals("ACCOUNT_NOT_ACTIVE", right.code)
            assertEquals(2, hasher.verifiedIterations.size)
        }

    @Test
    fun theDecoyHashUsesTheCurrentParametersAndMatchesNothing() {
        assertEquals(hasher.iterations, hasher.decoyHash.iterations)
        assertEquals(false, hasher.verify(PASSWORD, hasher.decoyHash))
        assertEquals(false, hasher.verify("", hasher.decoyHash))
    }

    private fun HttpResponse.comparableHeaders(): Map<String, List<String>> =
        headers
            .entries()
            .filterNot { it.key.equals(HttpHeaders.Date, ignoreCase = true) }
            .associate { it.key.lowercase() to it.value }

    /** Counts every password check and the iteration count it ran at. */
    private class CountingPasswordHasher : PasswordHasher(iterations = 1_000) {
        val verifiedIterations = mutableListOf<Int>()

        override fun verify(
            password: String,
            stored: PasswordHash,
        ): Boolean {
            verifiedIterations += stored.iterations
            return super.verify(password, stored)
        }
    }

    private companion object {
        const val MEMBER = "member@example.com"
        const val SUSPENDED = "suspended@example.com"
        const val STRANGER = "stranger@example.com"
        const val PASSWORD = "correct horse battery"
        const val WRONG_PASSWORD = "wrong horse battery"
    }
}
