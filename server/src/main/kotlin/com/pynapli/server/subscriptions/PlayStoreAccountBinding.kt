package com.pynapli.server.subscriptions

import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SEC-4 (#10): binds a Google Play purchase to the Pynapli account that launched it.
 *
 * The server issues each member a stable opaque id, an HMAC-SHA256 of their user id under
 * `PYNAPLI_PLAY_STORE_ACCOUNT_ID_KEY` (base64url, 43 characters: inside Play's 64-character limit, and
 * no personal data, which Play forbids in this field). The Android app passes it to
 * `BillingFlowParams.Builder.setObfuscatedAccountId`, Google returns it on the verified purchase
 * (`obfuscatedExternalAccountId`), and a purchase that carries a DIFFERENT account's id is refused.
 *
 * A purchase with no id at all is accepted under the earlier rule (first claim wins: a second account
 * gets `PURCHASE_ALREADY_LINKED` / `INVALID_PURCHASE_TOKEN`). Play attaches no id to purchases that never
 * went through the app's billing flow: a promo code redeemed in the Play Store, a purchase started from
 * the Play Store, possibly a resubscribe from Play's subscription center. Refusing those would leave
 * them unacknowledged, and Google auto-refunds them after 3 days. Each is logged (no token, no user).
 *
 * Never rotate the key once purchases exist: every earlier purchase would stop matching its buyer.
 */
class PlayStoreAccountBinding(
    key: String,
) {
    private val keySpec = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)
    private val absentIdentifierCount = AtomicLong()

    fun obfuscatedAccountIdFor(userId: UUID): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(keySpec)
        val digest = mac.doFinal("$DOMAIN$userId".toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * False only when a purchase verified with [presentedAccountId] carries another account's id. A
     * verifier that never reports account identifiers (the local sandbox) is not checked. An absent id
     * is accepted (first claim wins, enforced by the caller's storage). Only a member's own submission
     * ([countAbsent], the submit paths) logs and counts it, so sync and RTDN re-verifications of the
     * same purchase don't inflate the count; [context] names the path for the log line.
     */
    fun accepts(
        userId: UUID,
        presentedAccountId: String?,
        verifierReportsAccountIds: Boolean,
        context: String = "purchase",
        countAbsent: Boolean = true,
    ): Boolean {
        if (!verifierReportsAccountIds) return true
        val presented = presentedAccountId?.trim()?.takeIf { it.isNotEmpty() }
        if (presented == null) {
            if (!countAbsent) return true
            val count = absentIdentifierCount.incrementAndGet()
            logger.info("Play purchase verified without an obfuscatedAccountId; first claim wins: path={} seen={}", context, count)
            return true
        }
        return MessageDigest.isEqual(
            presented.toByteArray(StandardCharsets.UTF_8),
            obfuscatedAccountIdFor(userId).toByteArray(StandardCharsets.UTF_8),
        )
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PlayStoreAccountBinding::class.java)
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val DOMAIN = "pynapli-play-account-v1:"
        const val LOCAL_DEFAULT_KEY = "pynapli-local-dev-play-account-id-key"
    }
}
