package com.pynapli.server.subscriptions

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SEC-4 (#10): binds a Google Play purchase to the Pynapli account that launched it.
 *
 * The server issues each member a stable opaque id, an HMAC-SHA256 of their user id under
 * `PYNAPLI_PLAY_STORE_ACCOUNT_ID_KEY` (base64url, 43 characters: inside Play's 64-character limit, and
 * no personal data, which Play forbids in this field). The Android app passes it to
 * `BillingFlowParams.Builder.setObfuscatedAccountId`, Google returns it on the verified purchase
 * (`obfuscatedExternalAccountId`), and a purchase is credited or activated only for the account whose
 * id it carries. A token without one is refused when [requireIdentifier] (the default,
 * `PYNAPLI_PLAY_STORE_REQUIRE_ACCOUNT_ID`); turning that off accepts purchases made before the app
 * sent the id (first claim wins, as before).
 *
 * Never rotate the key once purchases exist: every earlier purchase would stop matching its buyer.
 */
class PlayStoreAccountBinding(
    key: String,
    val requireIdentifier: Boolean = true,
) {
    private val keySpec = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)

    fun obfuscatedAccountIdFor(userId: UUID): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(keySpec)
        val digest = mac.doFinal("$DOMAIN$userId".toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * True when a purchase verified with [presentedAccountId] may belong to [userId]. A verifier that
     * never reports account identifiers (the local sandbox) is not checked. [identifierRequired]
     * overrides [requireIdentifier] for a caller that knows better (a stored, already verified
     * purchase re-read by the sync needs only "no different id").
     */
    fun accepts(
        userId: UUID,
        presentedAccountId: String?,
        verifierReportsAccountIds: Boolean,
        identifierRequired: Boolean = requireIdentifier,
    ): Boolean {
        if (!verifierReportsAccountIds) return true
        val presented = presentedAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return !identifierRequired
        return MessageDigest.isEqual(
            presented.toByteArray(StandardCharsets.UTF_8),
            obfuscatedAccountIdFor(userId).toByteArray(StandardCharsets.UTF_8),
        )
    }

    companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val DOMAIN = "pynapli-play-account-v1:"
        const val LOCAL_DEFAULT_KEY = "pynapli-local-dev-play-account-id-key"
    }
}
