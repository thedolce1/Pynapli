package com.pynapli.server.auth

import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.auth.security.normalizeEmail
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Forgot-password and change-password.
 *
 * Forgot password emails a 6-digit code to the address the person types. Pynapli stores only a
 * hash of each email, so the code goes to the typed address once it matches an account; the
 * address itself is never stored. The request can't be used to discover who is on Pynapli: it
 * answers the same way whether or not an account exists, and it never waits on the lookup. The
 * account lookup, the code write and the email all run off the request path, through
 * [launchResetWork] (the server's background scope in production), so a member's request takes no
 * longer than anyone else's and a failed send can't change the answer.
 *
 * Checking a code does the same reads and the same failed-attempt write whether or not the address
 * is a member or has a live code.
 *
 * Every successful reset or change signs out the account's other sessions: someone resetting a
 * password usually suspects another person has it.
 */
class PasswordRecoveryService(
    private val repository: PasswordRecoveryRepository,
    /** Also sends the SEC-1 account security notices (SocialAuthService). */
    val mailer: PasswordResetMailer,
    // Runs a reset request's account work off the request path. No default on purpose: running it
    // inline would make a member's request measurably slower than a stranger's again.
    private val launchResetWork: (suspend () -> Unit) -> Unit,
    private val passwordHasher: PasswordHasher = PasswordHasher(),
    private val clock: Clock = Clock.systemUTC(),
    rateLimitService: RateLimitService? = null,
    private val onSessionsRevoked: (UUID) -> Unit = {},
    private val codeGenerator: () -> String = ::newResetCode,
) {
    private val validator = AuthRequestValidator(clock)
    private val rateLimitGuard = AuthRateLimitGuard(rateLimitService)

    /**
     * SEC-1 budgets: hard ones per normalised address + client network (IPv6 /64), so a stranger can't
     * use up the owner's; a short-window one per address across every network, so a distributed
     * attacker gets a bounded number of codes. All are keyed on the typed address, never on whether it
     * is a member, so they answer identically for anyone.
     */
    suspend fun requestReset(
        email: String,
        deviceId: String?,
        clientIp: String? = null,
    ) {
        if (!mailer.isConfigured) throw AuthException("PASSWORD_RESET_UNAVAILABLE")
        val normalized = normalizeEmail(email)
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET, AuthRateLimitGuard.addressAndNetwork(normalized, clientIp), deviceId)
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET_ACCOUNT, normalized)
        if (!normalized.contains("@")) throw AuthException("INVALID_EMAIL")

        val typedAddress = email.trim()
        launchResetWork { sendCodeIfMember(normalized, typedAddress) }
    }

    /**
     * After the response: emails a code if [normalized] is an active account, otherwise nothing.
     * Never throws; a failure is logged by exception type only (never the address or the code).
     */
    private suspend fun sendCodeIfMember(
        normalized: String,
        typedAddress: String,
    ) {
        try {
            val identity = repository.findEmailIdentity(Sha256.hash(normalized)) ?: return
            if (identity.userStatus != "active") return

            val code = codeGenerator()
            repository.replaceResetCode(
                codeId = UUID.randomUUID(),
                userId = identity.userId,
                codeHash = codeHash(identity.userId, code),
                expiresAt = clock.instant().plus(CODE_LIFETIME),
            )
            mailer.sendResetCode(email = typedAddress, code = code)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.error("Account recovery request could not be completed ({})", error.javaClass.simpleName)
        }
    }

    suspend fun resetPassword(
        email: String,
        code: String,
        newPassword: String,
        clientIp: String? = null,
    ) {
        val normalized = normalizeEmail(email)
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY, AuthRateLimitGuard.addressAndNetwork(normalized, clientIp))
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY_ACCOUNT, normalized)
        validator.validateNewPassword(email, newPassword)
        val identity =
            repository
                .findEmailIdentity(Sha256.hash(normalized))
                ?.takeIf { it.userStatus == "active" }
        // SEC-1: the attempt is spent first, atomically, and only then compared, so N parallel
        // guesses get N distinct attempt numbers and only the first MAX_FAILED_ATTEMPTS are compared
        // at all (the same shape as the sign-up code). No account, no live code and a wrong code all
        // run the same two statements (the spend matches no row when there is no live code), so a
        // wrong code says nothing about whether the address is a member.
        val accountId = identity?.userId ?: UUID.randomUUID()
        val live =
            repository
                .spendResetAttempt(accountId, clock.instant())
                ?.takeIf { identity != null && it.attempts <= MAX_FAILED_ATTEMPTS }
        val presented = codeHash(accountId, code.trim()).toByteArray()
        val matches = live != null && MessageDigest.isEqual(live.codeHash.toByteArray(), presented)
        if (identity == null || live == null || !matches) throw AuthException("INVALID_RESET_CODE")

        val applied =
            repository.completeReset(
                codeId = live.id,
                userId = identity.userId,
                passwordHash = passwordHasher.hash(newPassword),
                maxAttempts = MAX_FAILED_ATTEMPTS,
            )
        if (!applied) throw AuthException("INVALID_RESET_CODE")
        onSessionsRevoked(identity.userId)
    }

    suspend fun changePassword(
        userId: UUID,
        accessToken: String,
        currentPassword: String,
        newPassword: String,
    ) {
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_CHANGE, userId.toString())
        validator.validateNewPassword(newPassword)
        val stored = repository.findPasswordHash(userId) ?: throw AuthException("PASSWORD_CHANGE_NOT_AVAILABLE")
        if (!passwordHasher.verify(currentPassword, stored)) throw AuthException("WRONG_CURRENT_PASSWORD")
        repository.changePassword(
            userId = userId,
            passwordHash = passwordHasher.hash(newPassword),
            keepAccessTokenHash = Sha256.hash(accessToken),
        )
        onSessionsRevoked(userId)
    }

    // Salted with the account so equal codes on two accounts never share a hash.
    private fun codeHash(
        userId: UUID,
        code: String,
    ): String = Sha256.hash("$userId:$code")

    companion object {
        private val logger = LoggerFactory.getLogger(PasswordRecoveryService::class.java)
        val CODE_LIFETIME: Duration = Duration.ofMinutes(30)
        const val MAX_FAILED_ATTEMPTS = 5
        private val random = SecureRandom()

        fun newResetCode(): String = (random.nextInt(1_000_000)).toString().padStart(6, '0')
    }
}

interface PasswordRecoveryRepository {
    suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord?

    suspend fun findPasswordHash(userId: UUID): com.pynapli.server.auth.security.PasswordHash?

    /** Retires any earlier unused codes for the user and stores the new one. */
    suspend fun replaceResetCode(
        codeId: UUID,
        userId: UUID,
        codeHash: String,
        expiresAt: Instant,
    )

    /**
     * One statement: adds one attempt to [userId]'s newest live code and returns it as it is after the
     * increment, or null when there is no live code (nothing is written then). Concurrent calls each
     * get their own attempt number.
     */
    suspend fun spendResetAttempt(
        userId: UUID,
        now: Instant,
    ): ResetCodeRecord?

    /**
     * Sets the password, consumes the code and revokes every session, in one transaction; only while
     * the code is unconsumed, unexpired and has spent at most [maxAttempts]. False when it no longer is.
     */
    suspend fun completeReset(
        codeId: UUID,
        userId: UUID,
        passwordHash: com.pynapli.server.auth.security.PasswordHash,
        maxAttempts: Int,
    ): Boolean

    /** Sets the password and revokes every session except the one making the change. */
    suspend fun changePassword(
        userId: UUID,
        passwordHash: com.pynapli.server.auth.security.PasswordHash,
        keepAccessTokenHash: String,
    )
}

/** A live code right after [PasswordRecoveryRepository.spendResetAttempt]: [attempts] includes this one. */
data class ResetCodeRecord(
    val id: UUID,
    val codeHash: String,
    val attempts: Int,
)

/**
 * Delivers the reset code, and (SEC-1) the account security notices. Production needs an email
 * provider (founder setup). Pynapli stores no addresses, so every send goes to an address the member
 * just typed and that hashed to their account.
 */
interface PasswordResetMailer {
    val isConfigured: Boolean

    suspend fun sendResetCode(
        email: String,
        code: String,
    )

    /**
     * SEC-1: a sign-in method ([providerName], e.g. "Google") was just added to the account. Wording:
     * [SignupEmailWording.signInMethodAddedBody] (neutral, names no product).
     */
    suspend fun sendSignInMethodAddedNotice(
        email: String,
        providerName: String,
    )
}

/**
 * Local development only: appends each code to a git-ignored file (default
 * `.pynapli-local-mail/reset-codes.txt`) so the flow can be exercised without an email provider.
 * Codes never go to the server log. Never wired outside PYNAPLI_ENV=local.
 */
class LocalFilePasswordResetMailer(
    private val file: java.io.File = java.io.File(".pynapli-local-mail/reset-codes.txt"),
) : PasswordResetMailer {
    override val isConfigured: Boolean = true

    override suspend fun sendResetCode(
        email: String,
        code: String,
    ) {
        append("${Instant.now()} $email $code")
    }

    override suspend fun sendSignInMethodAddedNotice(
        email: String,
        providerName: String,
    ) {
        append("${Instant.now()} $email sign-in-method-added $providerName")
    }

    private suspend fun append(line: String) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.appendText(line + System.lineSeparator())
        }
    }
}

/** No provider configured: the endpoint answers PASSWORD_RESET_UNAVAILABLE so the app can point to support. */
object UnconfiguredPasswordResetMailer : PasswordResetMailer {
    override val isConfigured: Boolean = false

    override suspend fun sendResetCode(
        email: String,
        code: String,
    ) = throw IllegalStateException("No email provider configured")

    override suspend fun sendSignInMethodAddedNotice(
        email: String,
        providerName: String,
    ) = throw IllegalStateException("No email provider configured")
}
