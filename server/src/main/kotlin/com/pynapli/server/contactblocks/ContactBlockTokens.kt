package com.pynapli.server.contactblocks

import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The keyed tokens behind "Hide from people you know" (TRUST_AND_SAFETY_SPEC, "Contact blocks").
 *
 * - [emailToken]: HMAC-SHA256(K1, normalised address), stored for each added address. Never the plain
 *   SHA-256 that `users.email_hash` holds, so the table can't be joined to `email_hash` without K1.
 * - [memberToken]: HMAC-SHA256(K2, "member:" + emailToken), stored as `users.contact_token` for each
 *   member whose address is verified, so rows and members can't be joined without K2 either.
 * - [targetToken]: HMAC-SHA256(K2, "target:" + member id), written when a row is bound to the member
 *   who owns the address. A viewer's own token is computed per request to find who hides from them.
 * - [exemptToken]: HMAC-SHA256(K2, "exempt:" + member id), written instead when the pair had already
 *   interacted. It matches no viewer lookup, and without K2 it looks exactly like a bound row.
 *
 * Both keys come from configuration (ServerConfig.contactBlockEmailKey / contactBlockTargetKey);
 * production-like environments refuse to start without explicit, distinct values.
 */
class ContactBlockTokens(
    emailKey: String,
    targetKey: String,
) {
    private val emailKeySpec = SecretKeySpec(emailKey.toByteArray(Charsets.UTF_8), ALGORITHM)
    private val targetKeySpec = SecretKeySpec(targetKey.toByteArray(Charsets.UTF_8), ALGORITHM)

    init {
        require(emailKey.isNotEmpty() && targetKey.isNotEmpty()) { "Contact block keys must not be empty" }
    }

    /** [normalisedEmail] must already be normalised exactly as `users.email_hash` is (normalizeEmail). */
    fun emailToken(normalisedEmail: String): String = hmac(emailKeySpec, normalisedEmail)

    /**
     * What `users.contact_token` holds for a verified member: HMAC-SHA256(K2, "member:" + [emailToken]).
     * Deliberately not the row's [emailToken] itself, so a copy of both tables can't be joined without
     * K2 (the resolver computes this per pending row and looks members up by it).
     */
    fun memberToken(emailToken: String): String = hmac(targetKeySpec, "member:$emailToken")

    fun targetToken(userId: UUID): String = hmac(targetKeySpec, "target:$userId")

    fun exemptToken(userId: UUID): String = hmac(targetKeySpec, "exempt:$userId")

    /**
     * S2-4c gender lock fingerprint (V154 gender_lock_fingerprints): HMAC-SHA256(K2,
     * "gender-lock:" + [kind] + ":" + [value]), where [value] is `users.email_hash` for kind `email`
     * and the provider subject for `google` / `apple`. The "gender-lock:" prefix keeps it apart from
     * every other K2 token, so a fingerprint never equals a contact or target token. Never stored with
     * a user id, never returned by an API, never logged.
     */
    fun genderLockFingerprint(
        kind: String,
        value: String,
    ): String = hmac(targetKeySpec, "gender-lock:$kind:$value")

    /**
     * RT-5 D4: the AES-256 key that seals a deletion fingerprint's safety record (V172 `safety_seal`):
     * HMAC-SHA256(K2, "deletion-seal:" + [kind] + ":" + [value]), with the same [value] as
     * [genderLockFingerprint]. Its own prefix, so it never equals a fingerprint or any other token, and
     * it is never stored: the seal opens only when the same identifier signs up again.
     */
    fun deletionSealKey(
        kind: String,
        value: String,
    ): ByteArray = hmacBytes(targetKeySpec, "deletion-seal:$kind:$value")

    /**
     * SEC-7 (#14): what the account-farm ledger (`account_device_links.device_hash`) stores for a sign-up's
     * device id: HMAC-SHA256(K2, "device-ledger:" + [deviceId]). Before, a bare SHA-256 of a predictable
     * device id, which anyone holding the raw id could link. Its own prefix, so it never equals any other
     * K2 token. Never returned by an API, never logged.
     */
    fun deviceLedgerKey(deviceId: String): String = hmac(targetKeySpec, "device-ledger:$deviceId")

    private fun hmacBytes(
        key: SecretKeySpec,
        value: String,
    ): ByteArray {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        return mac.doFinal(value.toByteArray(Charsets.UTF_8))
    }

    private fun hmac(
        key: SecretKeySpec,
        value: String,
    ): String {
        // Mac instances aren't thread-safe; one per call is cheap next to the query it feeds.
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        return encoder.encodeToString(mac.doFinal(value.toByteArray(Charsets.UTF_8)))
    }

    companion object {
        private const val ALGORITHM = "HmacSHA256"
        private val encoder = Base64.getUrlEncoder().withoutPadding()

        /** Local development and tests only (ServerConfig refuses these values outside local/test). */
        const val LOCAL_DEV_EMAIL_KEY = "pynapli-local-dev-contact-block-email-key"
        const val LOCAL_DEV_TARGET_KEY = "pynapli-local-dev-contact-block-target-key"

        fun localDevelopment(): ContactBlockTokens = ContactBlockTokens(LOCAL_DEV_EMAIL_KEY, LOCAL_DEV_TARGET_KEY)
    }
}
