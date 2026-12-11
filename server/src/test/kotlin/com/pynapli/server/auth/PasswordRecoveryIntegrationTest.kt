package com.pynapli.server.auth

import com.pynapli.server.auth.security.PasswordHash
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.PynapliJson
import com.pynapli.shared.network.dto.PasswordResetRequestedDto
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasswordRecoveryIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val hasher = PasswordHasher(iterations = 1_000)
    private val authService = AuthService(JdbcAuthRepository(dataSource), passwordHasher = hasher)
    private val mailer = CapturingMailer()
    private var nextCode = "12345678"
    private val revoked = mutableListOf<UUID>()

    // Work a reset request hands off to run after its response; tests run it with runResetWork().
    private val pendingResetWork = mutableListOf<suspend () -> Unit>()

    private fun recovery(
        clock: Clock = Clock.systemUTC(),
        resetMailer: PasswordResetMailer = mailer,
        repository: PasswordRecoveryRepository = JdbcPasswordRecoveryRepository(dataSource),
        rateLimitService: RateLimitService? = null,
    ) = PasswordRecoveryService(
        repository = repository,
        mailer = resetMailer,
        launchResetWork = { pendingResetWork += it },
        passwordHasher = hasher,
        clock = clock,
        rateLimitService = rateLimitService,
        onSessionsRevoked = { revoked += it },
        codeGenerator = { nextCode },
    )

    private suspend fun runResetWork() {
        while (pendingResetWork.isNotEmpty()) pendingResetWork.removeAt(0).invoke()
    }

    /** A reset request followed by the work it hands off, as the server's background scope would run it. Returns its handle. */
    private suspend fun requestReset(email: String): String {
        val handle = recovery().requestReset(email, deviceId = null)
        runResetWork()
        return handle
    }

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private suspend fun signUp(email: String = "reset@example.com") =
        authService.signUpVerified(
            email = email,
            password = OLD_PASSWORD,
            platform = "test",
            appVersion = "1",
            passwordHasher = hasher,
        )

    private suspend fun signIn(
        password: String,
        email: String = "reset@example.com",
    ) = authService.loginEmail(email, password, null, "test", "1")

    @Test
    fun aCodeFromTheEmailSetsANewPasswordAndSignsOutEverywhere() =
        runBlocking<Unit> {
            val session = signUp()
            val handle = requestReset(" Reset@Example.com ")

            assertEquals(listOf("Reset@Example.com" to "12345678"), mailer.sent)
            recovery().resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD)

            assertFailsWith<AuthException> { signIn(OLD_PASSWORD) }
            signIn(NEW_PASSWORD)
            val error = assertFailsWith<AuthException> { authService.refresh(session.refreshToken) }
            assertEquals("INVALID_REFRESH_TOKEN", error.code)
            assertEquals(listOf(UUID.fromString(session.user.userId)), revoked)
        }

    @Test
    fun codesAreEightDigits() {
        repeat(CODE_SAMPLES) {
            val code = PasswordRecoveryService.newResetCode()
            assertEquals(PasswordRecoveryService.CODE_LENGTH, code.length)
            assertTrue(code.all(Char::isDigit))
        }
        // 128 random bits, URL-safe base64 without padding.
        assertEquals(22, PasswordRecoveryService.newResetRequestId().length)
        assertNotEquals(PasswordRecoveryService.newResetRequestId(), PasswordRecoveryService.newResetRequestId())
    }

    @Test
    fun aCodeWorksOnce() =
        runBlocking<Unit> {
            signUp()
            val handle = requestReset("reset@example.com")
            recovery().resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD)

            val error = assertFailsWith<AuthException> { recovery().resetPassword(handle, "reset@example.com", "12345678", "another-password-1") }
            assertEquals("INVALID_RESET_CODE", error.code)
        }

    @Test
    fun aCodeNeedsTheHandleOfTheRequestThatSentIt() =
        runBlocking<Unit> {
            signUp()
            requestReset("reset@example.com")

            for (handle in listOf(null, "", PasswordRecoveryService.newResetRequestId())) {
                val error = assertFailsWith<AuthException> { recovery().resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD) }
                assertEquals("INVALID_RESET_CODE", error.code)
            }
            signIn(OLD_PASSWORD)
        }

    @Test
    fun anUnknownEmailGetsAHandleTooButNothingIsSent() =
        runBlocking<Unit> {
            val handle = requestReset("nobody@example.com")

            assertTrue(handle.isNotBlank())
            assertTrue(mailer.sent.isEmpty())
        }

    @Test
    fun aNewRequestNoLongerRetiresTheCodeBeforeIt() =
        runBlocking<Unit> {
            signUp()
            val first = requestReset("reset@example.com")
            nextCode = "87654321"
            val second = requestReset("reset@example.com")

            // A code is checked only with its own request's handle.
            assertFailsWith<AuthException> { recovery().resetPassword(second, "reset@example.com", "12345678", NEW_PASSWORD) }
            // Someone else asking for a code (the second request) did not kill the owner's first one.
            recovery().resetPassword(first, "reset@example.com", "12345678", NEW_PASSWORD)
            signIn(NEW_PASSWORD)
            // A finished reset retires every other code of the account.
            val error = assertFailsWith<AuthException> { recovery().resetPassword(second, "reset@example.com", "87654321", "another-password-1") }
            assertEquals("INVALID_RESET_CODE", error.code)
        }

    @Test
    fun fiveWrongChecksOnAHandleKillItsCode() =
        runBlocking<Unit> {
            signUp()
            val handle = requestReset("reset@example.com")
            repeat(PasswordRecoveryService.MAX_FAILED_ATTEMPTS) {
                assertFailsWith<AuthException> { recovery().resetPassword(handle, "reset@example.com", "00000000", NEW_PASSWORD) }
            }

            val error = assertFailsWith<AuthException> { recovery().resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD) }
            assertEquals("INVALID_RESET_CODE", error.code)
        }

    @Test
    fun junkChecksOnAnotherHandleOrNoneNeverSpendTheOwnersCode() =
        runBlocking<Unit> {
            signUp()
            val owner = requestReset("reset@example.com")
            // The attacker knows the address, so they can get a handle of their own (its code goes to the
            // owner's inbox, which they can't read) and guess on it, or guess with no handle at all.
            nextCode = "55555555"
            val attacker = requestReset("reset@example.com")
            repeat(JUNK_CHECKS) {
                assertFailsWith<AuthException> { recovery().resetPassword(attacker, "reset@example.com", "00000000", NEW_PASSWORD) }
                assertFailsWith<AuthException> { recovery().resetPassword(null, "reset@example.com", "00000000", NEW_PASSWORD) }
                assertFailsWith<AuthException> {
                    recovery().resetPassword(PasswordRecoveryService.newResetRequestId(), "reset@example.com", "12345678", NEW_PASSWORD)
                }
            }

            recovery().resetPassword(owner, "reset@example.com", "12345678", NEW_PASSWORD)
            signIn(NEW_PASSWORD)
        }

    @Test
    fun oneAccountsHandleAndCodeCanNotResetAnotherAccount() =
        runBlocking<Unit> {
            signUp()
            signUp(email = "attacker@example.com")
            nextCode = "24681357"
            val attackersOwn = requestReset("attacker@example.com")

            // The attacker holds a valid handle and code, for their own account, and types the victim's address.
            val error =
                assertFailsWith<AuthException> {
                    recovery().resetPassword(attackersOwn, "reset@example.com", "24681357", NEW_PASSWORD)
                }
            assertEquals("INVALID_RESET_CODE", error.code)
            signIn(OLD_PASSWORD)
            assertFailsWith<AuthException> { signIn(NEW_PASSWORD) }
            signIn(OLD_PASSWORD, email = "attacker@example.com")
        }

    @Test
    fun anExpiredCodeIsRefused() =
        runBlocking<Unit> {
            signUp()
            val handle = requestReset("reset@example.com")
            val later = Clock.fixed(Instant.now().plus(PasswordRecoveryService.CODE_LIFETIME).plusSeconds(60), ZoneOffset.UTC)

            assertFailsWith<AuthException> { recovery(clock = later).resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD) }
        }

    @Test
    fun withoutAnEmailProviderResetSaysItIsUnavailable() =
        runBlocking<Unit> {
            signUp()
            val error =
                assertFailsWith<AuthException> {
                    recovery(resetMailer = UnconfiguredPasswordResetMailer).requestReset("reset@example.com", null)
                }
            assertEquals("PASSWORD_RESET_UNAVAILABLE", error.code)
        }

    @Test
    fun aResetRequestTouchesNoAccountBeforeItAnswersMemberOrNot() =
        runBlocking<Unit> {
            signUp()
            val repository = RecordingRecoveryRepository(JdbcPasswordRecoveryRepository(dataSource))

            recovery(repository = repository).requestReset("reset@example.com", null)
            recovery(repository = repository).requestReset("nobody@example.com", null)

            // Both have answered: nothing has been looked up, written or sent for either.
            assertEquals(emptyList<String>(), repository.calls)
            assertTrue(mailer.sent.isEmpty())
            assertEquals(2, pendingResetWork.size)

            runResetWork()

            // Afterwards the member gets a code and an email; the stranger gets a lookup and nothing else.
            assertEquals(listOf("findEmailIdentity", "insertResetCode", "findEmailIdentity"), repository.calls)
            assertEquals(listOf("reset@example.com" to "12345678"), mailer.sent)
        }

    @Test
    fun aResetRequestAnswersIdenticallyOverHttpForAMemberAndAStranger() =
        testApplication {
            signUp()
            val recoveryService = recovery()
            application {
                configureSerialization()
                configureStatusPages()
                configureAuthRoutes(authService, passwordRecoveryService = recoveryService)
            }

            suspend fun request(email: String): HttpResponse =
                client.post("/v1/auth/password/reset-request") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"$email"}""")
                }

            val member = request("reset@example.com")
            val stranger = request("nobody@example.com")

            assertEquals(HttpStatusCode.OK, member.status)
            assertEquals(member.status, stranger.status)
            // Each answer carries its own random handle; apart from that the bodies are the same.
            val memberBody = PynapliJson.decodeFromString(PasswordResetRequestedDto.serializer(), member.bodyAsText())
            val strangerBody = PynapliJson.decodeFromString(PasswordResetRequestedDto.serializer(), stranger.bodyAsText())
            val memberHandle = assertNotNull(memberBody.resetRequestId)
            val strangerHandle = assertNotNull(strangerBody.resetRequestId)
            assertEquals(memberHandle.length, strangerHandle.length)
            assertNotEquals(memberHandle, strangerHandle)
            assertEquals(memberBody.copy(resetRequestId = null), strangerBody.copy(resetRequestId = null))
            assertEquals(member.bodyAsText().replace(memberHandle, "H"), stranger.bodyAsText().replace(strangerHandle, "H"))
            assertEquals(member.comparableHeaders(), stranger.comparableHeaders())
            assertTrue(mailer.sent.isEmpty(), "nothing is sent before the response")

            runResetWork()
            assertEquals(listOf("reset@example.com" to "12345678"), mailer.sent)
        }

    @Test
    fun aFailedSendNoLongerChangesTheAnswerForAMember() =
        runBlocking<Unit> {
            signUp()

            // Before, a member whose email failed got PASSWORD_RESET_UNAVAILABLE while a stranger
            // got "sent": an oracle. Now the request has answered before the send is tried, and the
            // failure stays in the background work (logged, never thrown).
            val failing = FailingMailer()
            recovery(resetMailer = failing).requestReset("reset@example.com", null)
            recovery(resetMailer = failing).requestReset("nobody@example.com", null)
            assertEquals(0, failing.attempts)

            runResetWork()
            assertEquals(1, failing.attempts, "only the member's send is tried")
        }

    @Test
    fun theRateLimitTreatsAMemberAndAStrangerAlike() =
        runBlocking<Unit> {
            signUp()
            val limits = RateLimitService(CountingRateLimitRepository())

            for (email in listOf("reset@example.com", "nobody@example.com")) {
                repeat(RESET_REQUESTS_PER_HOUR) { recovery(rateLimitService = limits).requestReset(email, null) }
                val error = assertFailsWith<AuthException> { recovery(rateLimitService = limits).requestReset(email, null) }
                assertEquals("RATE_LIMITED", error.code, email)
            }
            // Only allowed requests hand off work: one per allowed request, member or not.
            assertEquals(RESET_REQUESTS_PER_HOUR * 2, pendingResetWork.size)
        }

    @Test
    fun pastTheIssuanceCapsARequestAnswersTheSameButSendsNoCode() =
        runBlocking<Unit> {
            signUp()
            val counters = CountingRateLimitRepository()
            val limits = RateLimitService(counters)

            for (email in listOf("reset@example.com", "nobody@example.com")) {
                // Spread over many networks, so only the per-address issuance cap can bind.
                repeat(ISSUED_PER_HOUR) { index ->
                    assertTrue(recovery(rateLimitService = limits).requestReset(email, null, clientIp = "192.0.2.$index").isNotBlank())
                }
                val before = pendingResetWork.size
                val handle = recovery(rateLimitService = limits).requestReset(email, null, clientIp = "198.51.100.7")
                assertTrue(handle.isNotBlank(), "past the cap the answer is the same: a handle, no error")
                assertEquals(before, pendingResetWork.size, "but no code is issued ($email)")
            }
            runResetWork()
            assertEquals(ISSUED_PER_HOUR, mailer.sent.size)

            // The daily cap holds across hours: let the hourly windows end and keep asking.
            var hour = 0
            while (mailer.sent.size < ISSUED_PER_DAY) {
                counters.counts.keys.removeIf { it.contains(":${RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_HOURLY}:") }
                repeat(ISSUED_PER_HOUR) { index ->
                    recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = "203.0.113.${hour * 20 + index}")
                }
                runResetWork()
                hour++
            }
            counters.counts.keys.removeIf { it.contains(":${RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_HOURLY}:") }
            recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = "203.0.113.250")
            runResetWork()
            assertEquals(ISSUED_PER_DAY, mailer.sent.size)
        }

    @Test
    fun aWrongCodeDoesTheSameWorkForAMemberAStrangerAndAnAccountWithoutACode() =
        runBlocking<Unit> {
            signUp()
            signUp(email = "nocode@example.com")
            val memberHandle = requestReset("reset@example.com")
            val strangerHandle = requestReset("nobody@example.com")
            val repository = RecordingRecoveryRepository(JdbcPasswordRecoveryRepository(dataSource))
            val expected = listOf("findEmailIdentity", "spendResetAttempt")

            for ((email, handle) in listOf("reset@example.com" to memberHandle, "nobody@example.com" to strangerHandle, "nocode@example.com" to null)) {
                repository.calls.clear()
                val error =
                    assertFailsWith<AuthException> {
                        recovery(repository = repository).resetPassword(handle, email, "00000000", NEW_PASSWORD)
                    }
                assertEquals("INVALID_RESET_CODE", error.code, email)
                assertEquals(expected, repository.calls, email)
            }
            // The member's real code still works after one wrong try.
            recovery().resetPassword(memberHandle, "reset@example.com", "12345678", NEW_PASSWORD)
            signIn(NEW_PASSWORD)
        }

    @Test
    fun parallelSpendsOnOneCodeGetDistinctAttemptNumbersSoTheCapHolds() =
        runBlocking<Unit> {
            signUp()
            val handle = requestReset("reset@example.com")
            val repository = JdbcPasswordRecoveryRepository(dataSource)

            // SEC-1: every spend is one statement, so 40 concurrent checks against the real database get
            // 40 different numbers and exactly MAX_FAILED_ATTEMPTS of them are in budget. A read-then-
            // increment spend hands several callers the same number and fails this.
            val attempts =
                (1..PARALLEL_GUESSES)
                    .map { async(Dispatchers.IO) { repository.spendResetAttempt(PasswordRecoveryService.requestHash(handle), Instant.now())?.attempts } }
                    .awaitAll()
                    .map { assertNotNull(it) }
            assertEquals((1..PARALLEL_GUESSES).toList(), attempts.sorted())
            assertEquals(PasswordRecoveryService.MAX_FAILED_ATTEMPTS, attempts.count { it <= PasswordRecoveryService.MAX_FAILED_ATTEMPTS })
        }

    @Test
    fun aParallelBurstThroughTheServiceComparesAtMostFiveChecksAndNeverCompletes() =
        runBlocking<Unit> {
            signUp()
            val handle = requestReset("reset@example.com")
            val repository = SpendRecordingRepository(JdbcPasswordRecoveryRepository(dataSource))

            (1..PARALLEL_GUESSES)
                .map { index ->
                    async(Dispatchers.IO) {
                        runCatching {
                            recovery(repository = repository).resetPassword(handle, "reset@example.com", index.toString().padStart(8, '9'), NEW_PASSWORD)
                        }
                    }
                }.awaitAll()
                .forEach { assertTrue(it.isFailure) }

            // Every check spent its own attempt number, and only MAX_FAILED_ATTEMPTS of them were within
            // budget (compared at all). None of them reached completeReset.
            val spent = repository.spentAttempts.toList()
            assertEquals((1..PARALLEL_GUESSES).toList(), spent.sorted())
            assertEquals(PasswordRecoveryService.MAX_FAILED_ATTEMPTS, spent.count { it <= PasswordRecoveryService.MAX_FAILED_ATTEMPTS })
            assertEquals(0, repository.completions.get())

            // The burst spent far more than the cap: the right code no longer works.
            val error = assertFailsWith<AuthException> { recovery().resetPassword(handle, "reset@example.com", "12345678", NEW_PASSWORD) }
            assertEquals("INVALID_RESET_CODE", error.code)
            signIn(OLD_PASSWORD)
        }

    @Test
    fun caseVariantsOfAnAddressShareOneBudget() =
        runBlocking<Unit> {
            signUp()
            val limits = RateLimitService(CountingRateLimitRepository())
            val variants = listOf("reset@example.com", "Reset@Example.com", " RESET@example.com ", "reSet@EXAMPLE.com")

            repeat(RESET_REQUESTS_PER_HOUR) { recovery(rateLimitService = limits).requestReset(variants[it % variants.size], null, clientIp = "203.0.113.5") }
            val error =
                assertFailsWith<AuthException> {
                    recovery(rateLimitService = limits).requestReset("RESET@EXAMPLE.COM", null, clientIp = "203.0.113.5")
                }
            assertEquals("RATE_LIMITED", error.code)
        }

    @Test
    fun aStrangerFillingTheirOwnBudgetDoesNotLockTheOwnerOutOfRecovery() =
        runBlocking<Unit> {
            signUp()
            val limits = RateLimitService(CountingRateLimitRepository())
            val attacker = "2001:db8:aaaa:1::1"

            repeat(RESET_REQUESTS_PER_HOUR) { recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = attacker) }
            assertFailsWith<AuthException> { recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = attacker) }
            // Another address in the same /64 is the same network, not a fresh budget.
            assertFailsWith<AuthException> {
                recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = "2001:db8:aaaa:1:ffff::9")
            }

            // The owner, on their own network, still gets a code.
            recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = "198.51.100.20")
            runResetWork()
            assertEquals("12345678", mailer.sent.last().second)
        }

    @Test
    fun guessesFromManyNetworksNeverRefuseTheOwnersOwnCheck() =
        runBlocking<Unit> {
            signUp()
            val limits = RateLimitService(CountingRateLimitRepository())
            val owner = recovery(rateLimitService = limits).requestReset("reset@example.com", null, clientIp = "198.51.100.20")
            runResetWork()

            // SEC-1 review: there is no per-address ceiling on checks any more (guesses are bounded by
            // issued codes x 5), so a distributed attacker can't fill one and lock the owner out.
            repeat(JUNK_CHECKS * 2) { index ->
                val error =
                    assertFailsWith<AuthException> {
                        recovery(rateLimitService = limits).resetPassword(null, "reset@example.com", "00000000", NEW_PASSWORD, clientIp = "192.0.2.$index")
                    }
                assertEquals("INVALID_RESET_CODE", error.code)
            }

            recovery(rateLimitService = limits).resetPassword(owner, "reset@example.com", "12345678", NEW_PASSWORD, clientIp = "198.51.100.20")
            signIn(NEW_PASSWORD)
        }

    @Test
    fun changingPasswordKeepsThisDeviceAndSignsOutTheOthers() =
        runBlocking<Unit> {
            val here = signUp()
            val elsewhere = signIn(OLD_PASSWORD)
            val userId = UUID.fromString(here.user.userId)

            val wrong =
                assertFailsWith<AuthException> {
                    recovery().changePassword(userId, here.accessToken, "not-my-password!", NEW_PASSWORD)
                }
            assertEquals("WRONG_CURRENT_PASSWORD", wrong.code)

            recovery().changePassword(userId, here.accessToken, OLD_PASSWORD, NEW_PASSWORD)

            authService.invalidateCachedSessionsForUser(userId)
            assertEquals(userId, authService.authenticate(here.accessToken).id)
            assertFailsWith<AuthException> { authService.authenticate(elsewhere.accessToken) }
            signIn(NEW_PASSWORD)
            assertNull(mailer.sent.firstOrNull())
        }

    private fun HttpResponse.comparableHeaders(): Map<String, List<String>> =
        headers
            .entries()
            .filterNot { it.key.equals(HttpHeaders.Date, ignoreCase = true) || it.key.equals(HttpHeaders.ContentLength, ignoreCase = true) }
            .associate { it.key.lowercase() to it.value }

    private class CapturingMailer : PasswordResetMailer {
        val sent = mutableListOf<Pair<String, String>>()
        override val isConfigured = true

        override suspend fun sendResetCode(
            email: String,
            code: String,
        ) {
            sent += email to code
        }

        override suspend fun sendSignInMethodAddedNotice(
            email: String,
            providerName: String,
        ) {
            sent += email to "notice:$providerName"
        }

        override suspend fun sendAccountSecurityNotice(
            email: String,
            notice: AccountSecurityNotice,
        ) {
            sent += email to "notice:$notice"
        }
    }

    private class FailingMailer : PasswordResetMailer {
        var attempts = 0
        override val isConfigured = true

        override suspend fun sendResetCode(
            email: String,
            code: String,
        ) {
            attempts += 1
            throw IllegalStateException("provider down")
        }

        override suspend fun sendSignInMethodAddedNotice(
            email: String,
            providerName: String,
        ): Unit = throw IllegalStateException("provider down")

        override suspend fun sendAccountSecurityNotice(
            email: String,
            notice: AccountSecurityNotice,
        ): Unit = throw IllegalStateException("provider down")
    }

    /** Records which repository calls a flow makes, in order, and passes them through. */
    private open class RecordingRecoveryRepository(
        private val delegate: PasswordRecoveryRepository,
    ) : PasswordRecoveryRepository {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord? {
            calls += "findEmailIdentity"
            return delegate.findEmailIdentity(emailHash)
        }

        override suspend fun findPasswordHash(userId: UUID): PasswordHash? {
            calls += "findPasswordHash"
            return delegate.findPasswordHash(userId)
        }

        override suspend fun insertResetCode(
            codeId: UUID,
            userId: UUID,
            requestHash: String,
            codeHash: String,
            expiresAt: Instant,
        ) {
            calls += "insertResetCode"
            delegate.insertResetCode(codeId, userId, requestHash, codeHash, expiresAt)
        }

        override suspend fun spendResetAttempt(
            requestHash: String,
            now: Instant,
        ): ResetCodeRecord? {
            calls += "spendResetAttempt"
            return delegate.spendResetAttempt(requestHash, now)
        }

        override suspend fun completeReset(
            codeId: UUID,
            userId: UUID,
            passwordHash: PasswordHash,
        ): Boolean {
            calls += "completeReset"
            return delegate.completeReset(codeId, userId, passwordHash)
        }

        override suspend fun changePassword(
            userId: UUID,
            passwordHash: PasswordHash,
            keepAccessTokenHash: String,
        ) {
            calls += "changePassword"
            delegate.changePassword(userId, passwordHash, keepAccessTokenHash)
        }
    }

    /** Thread-safe: records every attempt number the real spend handed out, and every completion. */
    private class SpendRecordingRepository(
        private val delegate: PasswordRecoveryRepository,
    ) : RecordingRecoveryRepository(delegate) {
        val spentAttempts: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        val completions =
            java.util.concurrent.atomic
                .AtomicInteger()

        override suspend fun spendResetAttempt(
            requestHash: String,
            now: Instant,
        ): ResetCodeRecord? = delegate.spendResetAttempt(requestHash, now)?.also { spentAttempts += it.attempts }

        override suspend fun completeReset(
            codeId: UUID,
            userId: UUID,
            passwordHash: PasswordHash,
        ): Boolean {
            completions.incrementAndGet()
            return delegate.completeReset(codeId, userId, passwordHash)
        }
    }

    private companion object {
        const val OLD_PASSWORD = "old-password-123"
        const val NEW_PASSWORD = "new-password-456"

        // RateLimitService's AUTH_PASSWORD_RESET budget (per address + network).
        const val RESET_REQUESTS_PER_HOUR = 5

        // RateLimitService's AUTH_PASSWORD_RESET_ISSUE_HOURLY / _DAILY caps (per address, every network).
        const val ISSUED_PER_HOUR = 10
        const val ISSUED_PER_DAY = 30
        const val PARALLEL_GUESSES = 40
        const val JUNK_CHECKS = 10
        const val CODE_SAMPLES = 200
    }
}
