package com.pynapli.server.admin

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.config.isProductionLikeEnvironment
import com.pynapli.server.dependencies.RedisCache
import com.pynapli.server.moderation.ModerationException
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val ADMIN_MFA_HEADER = "X-Admin-MFA"

/**
 * Dependency-free RFC 6238 TOTP (HMAC-SHA1, 30s step, 6 digits) — the step-up second factor for
 * sensitive admin actions. Secrets are base32 (RFC 4648, the Google Authenticator format).
 */
object AdminTotp {
    private const val STEP_SECONDS = 30L
    private const val DIGITS = 6
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun base32Decode(secret: String): ByteArray {
        val clean = secret.trim().uppercase().replace("=", "")
        val out = ArrayList<Byte>(clean.length * 5 / 8 + 1)
        var buffer = 0
        var bitsLeft = 0
        for (ch in clean) {
            val value = BASE32_ALPHABET.indexOf(ch)
            if (value < 0) continue
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xff).toByte())
            }
        }
        return out.toByteArray()
    }

    fun generate(
        secretBase32: String,
        timeSeconds: Long,
    ): String {
        val counter = timeSeconds / STEP_SECONDS
        val message = ByteArray(8)
        var value = counter
        for (i in 7 downTo 0) {
            message[i] = (value and 0xffL).toByte()
            value = value shr 8
        }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(base32Decode(secretBase32), "HmacSHA1"))
        val hash = mac.doFinal(message)
        val offset = hash[hash.size - 1].toInt() and 0x0f
        val binary =
            ((hash[offset].toInt() and 0x7f) shl 24) or
                ((hash[offset + 1].toInt() and 0xff) shl 16) or
                ((hash[offset + 2].toInt() and 0xff) shl 8) or
                (hash[offset + 3].toInt() and 0xff)
        return (binary % 1_000_000).toString().padStart(DIGITS, '0')
    }

    /** Verifies [code] within a +/-[window]-step clock-skew tolerance, in constant time per candidate. */
    fun verify(
        secretBase32: String,
        code: String,
        timeSeconds: Long,
        window: Int = 1,
    ): Boolean = matchingStep(secretBase32, code, timeSeconds, window) != null

    /**
     * The time-step (counter) [code] is valid for within the +/-[window] tolerance, or null when it
     * matches none. The admin MFA guard records it so the same code can't be replayed (SEC-2).
     */
    fun matchingStep(
        secretBase32: String,
        code: String,
        timeSeconds: Long,
        window: Int = 1,
    ): Long? {
        val normalized = code.trim()
        if (normalized.length != DIGITS || normalized.any { !it.isDigit() }) return null
        var matched: Long? = null
        // Every candidate is compared (no early exit), so timing doesn't say which step matched.
        for (w in -window..window) {
            val stepTime = timeSeconds + w * STEP_SECONDS
            val candidate = generate(secretBase32, stepTime)
            if (MessageDigest.isEqual(candidate.toByteArray(), normalized.toByteArray()) && matched == null) {
                matched = stepTime / STEP_SECONDS
            }
        }
        return matched
    }

    /** True when [secretBase32] is well-formed base32 holding at least [MIN_SECRET_BYTES] bytes. */
    fun isUsableSecret(secretBase32: String?): Boolean {
        val clean = secretBase32?.trim()?.uppercase()?.replace("=", "") ?: return false
        if (clean.isEmpty() || clean.any { it !in BASE32_ALPHABET }) return false
        return base32Decode(clean).size >= MIN_SECRET_BYTES
    }

    /** 80 bits, RFC 4226's floor (16 base32 characters). */
    const val MIN_SECRET_BYTES = 10
}

/**
 * Stateless step-up check: satisfied when MFA is not enforced, or when [code] is a valid current TOTP
 * for the actor's configured secret. Routes must use [requireAdminMfa] / [AdminMfaGuard] instead, which
 * add replay protection and lockout (SEC-2); this stays for the policy's unit tests.
 */
internal fun adminMfaSatisfied(
    config: ServerConfig,
    actorId: String,
    code: String?,
    nowSeconds: Long = Instant.now().epochSecond,
): Boolean {
    if (!config.adminMfaEnforced) return true
    val secret = config.adminMfaSecrets[actorId] ?: return false
    val presented = code?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return AdminTotp.verify(secret, presented, nowSeconds)
}

/**
 * Requires a valid step-up MFA code for a sensitive admin action (a no-op unless enforced): reads the
 * `X-Admin-MFA` header and lets [guard] decide (replay + lockout aware, SEC-2). The real second factor
 * on top of the shared token + configured actor id.
 */
suspend fun ApplicationCall.requireAdminMfa(
    guard: AdminMfaGuard,
    actorId: String,
) {
    guard.requireValidCode(actorId, request.header(ADMIN_MFA_HEADER))
}

/**
 * Remembers admin TOTP use per actor (SEC-2): the last accepted time-step, so a code is accepted once,
 * and an attempt count per window, so guessing locks the actor out. Backed by Redis in the server.
 */
interface AdminMfaAttemptStore {
    /**
     * Atomically reserves one attempt for [actorId]: false when [maxAttempts] are already counted in
     * the current window (locked out), else counts one and returns true. The window starts at the
     * first counted attempt and lasts [windowSeconds]. Reserving before the compare means parallel
     * guesses can't slip past the cap.
     */
    suspend fun reserveAttempt(
        actorId: String,
        maxAttempts: Long,
        windowSeconds: Long,
    ): Boolean

    /** Gives back a reserved attempt (the code was right), never going below zero. */
    suspend fun releaseAttempt(actorId: String)

    /**
     * Atomically accepts [step] when it is above the last accepted step for [actorId] (and stores it
     * for [ttlSeconds]); false when it is at or below it, i.e. a replay.
     */
    suspend fun claimStep(
        actorId: String,
        step: Long,
        ttlSeconds: Long,
    ): Boolean
}

/**
 * The stateful step-up decision for sensitive admin actions (SEC-2):
 * - off unless `PYNAPLI_ADMIN_MFA_ENFORCED=true`;
 * - a missing code, or an actor without a configured secret, is refused (`ADMIN_MFA_REQUIRED`) and not
 *   counted;
 * - every presented code first reserves an attempt atomically; an actor with [MAX_FAILURES] wrong
 *   codes in [FAILURE_WINDOW_SECONDS] is locked out (`ADMIN_MFA_LOCKED`) until the window ends, even
 *   with a right code;
 * - a wrong code keeps its reserved attempt (`ADMIN_MFA_REQUIRED`); a right one gives it back;
 * - a right code is accepted once: a code at or below the actor's last accepted time-step is refused
 *   (`ADMIN_MFA_CODE_REUSED`), so one code buys one sensitive action and the next waits for the next
 *   30-second code.
 * When the store (Redis) is unreachable, production-like environments refuse (`ADMIN_MFA_UNAVAILABLE`,
 * fail closed); local/test fall back to the stateless check. Logs name the actor only, never a code.
 */
class AdminMfaGuard(
    private val config: ServerConfig,
    private val store: AdminMfaAttemptStore,
    private val nowSeconds: () -> Long = { Instant.now().epochSecond },
) {
    private val failClosed = config.isProductionLikeEnvironment()

    suspend fun requireValidCode(
        actorId: String,
        code: String?,
    ) {
        if (!config.adminMfaEnforced) return
        val secret = config.adminMfaSecrets[actorId] ?: throw ModerationException("ADMIN_MFA_REQUIRED")
        val presented = code?.trim()?.takeIf { it.isNotEmpty() } ?: throw ModerationException("ADMIN_MFA_REQUIRED")

        // Reserve the attempt before comparing (SEC-1's pattern): a wrong code keeps it, a right one
        // gives it back, so only wrong codes count and a burst of parallel guesses can't pass the cap.
        if (guarded { store.reserveAttempt(actorId, MAX_FAILURES, FAILURE_WINDOW_SECONDS) } == false) {
            logger.warn("Admin MFA refused: actor {} is locked out after repeated wrong codes", actorId)
            throw ModerationException("ADMIN_MFA_LOCKED")
        }

        val step = AdminTotp.matchingStep(secret, presented, nowSeconds())
        if (step == null) {
            logger.warn("Admin MFA wrong code for actor {}", actorId)
            throw ModerationException("ADMIN_MFA_REQUIRED")
        }
        guarded { store.releaseAttempt(actorId) }

        if (guarded { store.claimStep(actorId, step, STEP_MEMORY_SECONDS) } == false) {
            logger.warn("Admin MFA code reuse refused for actor {}", actorId)
            throw ModerationException("ADMIN_MFA_CODE_REUSED")
        }
    }

    /** Runs a store call; on failure refuses in production-like environments and returns null elsewhere. */
    private suspend fun <T> guarded(block: suspend () -> T): T? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.error("Admin MFA attempt store unavailable ({})", error::class.simpleName)
            if (failClosed) throw ModerationException("ADMIN_MFA_UNAVAILABLE")
            null
        }

    companion object {
        const val MAX_FAILURES = 5L
        const val FAILURE_WINDOW_SECONDS = 15L * 60L

        // Well past the +/-1 step (about 90s) a code stays valid for, so a replay always finds the step.
        const val STEP_MEMORY_SECONDS = 10L * 60L

        private val logger = LoggerFactory.getLogger(AdminMfaGuard::class.java)
    }
}

/** The server's [AdminMfaAttemptStore]: shared by every replica through Redis. */
class RedisAdminMfaAttemptStore(
    private val redisCache: RedisCache,
) : AdminMfaAttemptStore {
    override suspend fun reserveAttempt(
        actorId: String,
        maxAttempts: Long,
        windowSeconds: Long,
    ): Boolean =
        withContext(Dispatchers.IO) {
            redisCache.commands.eval<Long>(
                RESERVE_ATTEMPT_SCRIPT,
                ScriptOutputType.INTEGER,
                arrayOf(attemptKey(actorId)),
                maxAttempts.toString(),
                windowSeconds.toString(),
            ) == 1L
        }

    override suspend fun releaseAttempt(actorId: String) {
        withContext(Dispatchers.IO) {
            redisCache.commands.eval<Long>(
                RELEASE_ATTEMPT_SCRIPT,
                ScriptOutputType.INTEGER,
                arrayOf(attemptKey(actorId)),
            )
        }
    }

    override suspend fun claimStep(
        actorId: String,
        step: Long,
        ttlSeconds: Long,
    ): Boolean =
        withContext(Dispatchers.IO) {
            redisCache.commands.eval<Long>(
                CLAIM_STEP_SCRIPT,
                ScriptOutputType.INTEGER,
                arrayOf(stepKey(actorId)),
                step.toString(),
                ttlSeconds.toString(),
            ) == 1L
        }

    internal fun attemptKey(actorId: String) = "admin_mfa:attempts:$actorId"

    internal fun stepKey(actorId: String) = "admin_mfa:last_step:$actorId"

    private companion object {
        val RESERVE_ATTEMPT_SCRIPT =
            """
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count >= tonumber(ARGV[1]) then
                return 0
            end
            count = redis.call('INCR', KEYS[1])
            if count == 1 or redis.call('TTL', KEYS[1]) < 0 then
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            end
            return 1
            """.trimIndent()

        val RELEASE_ATTEMPT_SCRIPT =
            """
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count > 0 then
                redis.call('DECR', KEYS[1])
            end
            return 1
            """.trimIndent()

        val CLAIM_STEP_SCRIPT =
            """
            local last = redis.call('GET', KEYS[1])
            if last and tonumber(last) >= tonumber(ARGV[1]) then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
            return 1
            """.trimIndent()
    }
}
