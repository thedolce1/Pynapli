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
import java.util.Base64
import java.util.UUID

/**
 * Forgot-password and change-password.
 *
 * Forgot password emails an 8-digit code to the address the person types. Pynapli stores only a
 * hash of each email, so the code goes to the typed address once it matches an account; the
 * address itself is never stored. The request can't be used to discover who is on Pynapli: it
 * answers the same way whether or not an account exists, and it never waits on the lookup. The
 * account lookup, the code write and the email all run off the request path, through
 * [launchResetWork] (the server's background scope in production), so a member's request takes no
 * longer than anyone else's and a failed send can't change the answer.
 *
 * SEC-1 review: every request answers with its own opaque handle (`resetRequestId`, 128 random bits),
 * for members and strangers alike, and the code it emails is bound to that handle. A code is checked
 * only together with its handle, and its 5 checks are counted per handle, so guesses made on someone
 * else's handle, or with none, can never spend the owner's code. A new request no longer retires the
 * codes before it. Codes issued per address are capped (10 an hour, 30 a day, across every network);
 * past a cap the answer is the same, only no email goes out.
 *
 * Checking a code does the same reads and the same attempt write whether or not the address is a
 * member, the handle exists or the code is live.
 *
 * Every successful reset or change signs out the account's other sessions: someone resetting a
 * password usually suspects another person has it.
 */
class PasswordRecoveryService(
    private val repository: PasswordRecoveryRepository,
    /** Also sends the SEC-1 account security notices (SocialAuthService, AccountSecurityNotices). */
    val mailer: PasswordResetMailer,
    // Runs a reset request's account work off the request path. No default on purpose: running it
    // inline would make a member's request measurably slower than a stranger's again.
    private val launchResetWork: (suspend () -> Unit) -> Unit,
    private val passwordHasher: PasswordHasher = PasswordHasher(),
    private val clock: Clock = Clock.systemUTC(),
    rateLimitService: RateLimitService? = null,
    private val onSessionsRevoked: (UUID) -> Unit = {},
    private val codeGenerator: () -> String = ::newResetCode,
    private val requestIdGenerator: () -> String = ::newResetRequestId,
) {
    private val validator = AuthRequestValidator(clock)
    private val rateLimitGuard = AuthRateLimitGuard(rateLimitService)

    /**
     * Returns the request's handle (`resetRequestId`), whether or not [email] is a member and whether
     * or not a code goes out. The hard budget is per normalised address + client network (IPv6 /64),
     * so a stranger can't use up the owner's; the per-address issuance caps are soft (past them no
     * email, same answer). All are keyed on the typed address, never on whether it is a member.
     */
    suspend fun requestReset(
        email: String,
        deviceId: String?,
        clientIp: String? = null,
    ): String {
        if (!mailer.isConfigured) throw AuthException("PASSWORD_RESET_UNAVAILABLE")
        val normalized = normalizeEmail(email)
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET, AuthRateLimitGuard.addressAndNetwork(normalized, clientIp), deviceId)
        if (!normalized.contains("@")) throw AuthException("INVALID_EMAIL")

        val requestId = requestIdGenerator()
        // The daily cap is only charged when the hourly one still had room.
        val withinCaps =
            rateLimitGuard.allows(RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_HOURLY, normalized) &&
                rateLimitGuard.allows(RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_DAILY, normalized)
        if (withinCaps) {
            val typedAddress = email.trim()
            val boundTo = requestHash(requestId)
            launchResetWork { sendCodeIfMember(normalized, typedAddress, boundTo) }
        }
        return requestId
    }

    /**
     * After the response: emails a code bound to [requestHash] if [normalized] is an active account,
     * otherwise nothing. Never throws; a failure is logged by exception type only (never the address,
     * the handle or the code).
     */
    private suspend fun sendCodeIfMember(
        normalized: String,
        typedAddress: String,
        requestHash: String,
    ) {
        try {
            val identity = repository.findEmailIdentity(Sha256.hash(normalized)) ?: return
            if (identity.userStatus != "active") return

            val code = codeGenerator()
            repository.insertResetCode(
                codeId = UUID.randomUUID(),
                userId = identity.userId,
                requestHash = requestHash,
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

    /**
     * Sets [newPassword] with the [code] emailed for the request [resetRequestId] answered. The account
     * is the one the code's row belongs to, never the typed address alone: [email] must be that same
     * account, so one account's handle and code can't reset another account's password.
     */
    suspend fun resetPassword(
        resetRequestId: String?,
        email: String,
        code: String,
        newPassword: String,
        clientIp: String? = null,
    ) {
        val normalized = normalizeEmail(email)
        rateLimitGuard.enforce(RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY, AuthRateLimitGuard.addressAndNetwork(normalized, clientIp))
        validator.validateNewPassword(email, newPassword)
        val identity =
            repository
                .findEmailIdentity(Sha256.hash(normalized))
                ?.takeIf { it.userStatus == "active" }
        // The attempt is spent first, atomically, on the handle's own code, and only then compared, so
        // N parallel checks get N distinct attempt numbers and only the first MAX_FAILED_ATTEMPTS are
        // compared at all. A missing or unknown handle runs the same statement (it matches no row), so
        // a wrong answer says nothing about the address, the handle or the code.
        val handle =
            resetRequestId
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_REQUEST_ID_LENGTH }
                ?: requestIdGenerator()
        val live =
            repository
                .spendResetAttempt(requestHash(handle), clock.instant())
                ?.takeIf { it.attempts <= MAX_FAILED_ATTEMPTS }
        val presented = codeHash(live?.userId ?: UUID.randomUUID(), code.trim()).toByteArray()
        val matches = live != null && MessageDigest.isEqual(live.codeHash.toByteArray(), presented)
        if (identity == null || live == null || !matches || live.userId != identity.userId) throw AuthException("INVALID_RESET_CODE")

        // No attempt re-check here: the atomic spend above already decided this check was in budget.
        val applied =
            repository.completeReset(
                codeId = live.id,
                userId = live.userId,
                passwordHash = passwordHasher.hash(newPassword),
            )
        if (!applied) throw AuthException("INVALID_RESET_CODE")
        onSessionsRevoked(live.userId)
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
        const val CODE_LENGTH = 8
        private const val CODE_SPACE = 100_000_000
        private const val MAX_REQUEST_ID_LENGTH = 128
        private const val REQUEST_ID_BYTES = 16
        private val random = SecureRandom()
        private val requestIdEncoder = Base64.getUrlEncoder().withoutPadding()

        fun newResetCode(): String = random.nextInt(CODE_SPACE).toString().padStart(CODE_LENGTH, '0')

        /** 128 random bits, URL-safe base64: opaque to the client. */
        fun newResetRequestId(): String {
            val bytes = ByteArray(REQUEST_ID_BYTES)
            random.nextBytes(bytes)
            return requestIdEncoder.encodeToString(bytes)
        }

        /** What is stored for a handle: only its hash, so a database read can't be replayed as one. */
        fun requestHash(requestId: String): String = Sha256.hash("reset-request:$requestId")
    }
}

interface PasswordRecoveryRepository {
    suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord?

    suspend fun findPasswordHash(userId: UUID): com.pynapli.server.auth.security.PasswordHash?

    /**
     * Stores a new code for [userId], bound to the request whose handle hashes to [requestHash]. Earlier
     * codes stay live (SEC-1 review): a stranger's request must not retire the owner's code.
     */
    suspend fun insertResetCode(
        codeId: UUID,
        userId: UUID,
        requestHash: String,
        codeHash: String,
        expiresAt: Instant,
    )

    /**
     * One statement: adds one attempt to the live code bound to [requestHash] and returns it as it is
     * after the increment, or null when there is no such live code (nothing is written then).
     * Concurrent calls each get their own attempt number.
     */
    suspend fun spendResetAttempt(
        requestHash: String,
        now: Instant,
    ): ResetCodeRecord?

    /**
     * Sets the password, consumes this code and every other live code of [userId], and revokes every
     * session, in one transaction; only while the code is unconsumed and unexpired. False when it no
     * longer is (a double submit). The attempt cap is not re-checked: the spend already decided it.
     */
    suspend fun completeReset(
        codeId: UUID,
        userId: UUID,
        passwordHash: com.pynapli.server.auth.security.PasswordHash,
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
    val userId: UUID,
    val codeHash: String,
    val attempts: Int,
)

/** SEC-1: the neutral notices sent when a typed password approved a sensitive account action. */
enum class AccountSecurityNotice {
    DATA_EXPORT_REQUESTED,
    ACCOUNT_DELETED,
}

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

    /** SEC-1: [notice] just happened on the account. Wording: [SignupEmailWording.accountSecurityNoticeBody]. */
    suspend fun sendAccountSecurityNotice(
        email: String,
        notice: AccountSecurityNotice,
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

    override suspend fun sendAccountSecurityNotice(
        email: String,
        notice: AccountSecurityNotice,
    ) {
        append("${Instant.now()} $email security-notice ${notice.name.lowercase()}")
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

    override suspend fun sendAccountSecurityNotice(
        email: String,
        notice: AccountSecurityNotice,
    ) = throw IllegalStateException("No email provider configured")
}
