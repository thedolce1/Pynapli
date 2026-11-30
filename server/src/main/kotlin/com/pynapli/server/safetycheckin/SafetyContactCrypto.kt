package com.pynapli.server.safetycheckin

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Trusted-contact secrets for the safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"). The server
 * has to send email to these addresses, so they can't be one-way hashed like `users.email_hash`:
 *
 *  - [seal]/[open]: AES-256-GCM (as `SocialTokenSeal`), key = SHA-256 over a purpose label and
 *    PYNAPLI_SAFETY_CONTACT_KEY, a fresh 96-bit nonce per seal, the contact row id and the field as
 *    associated data, so a sealed value opens only on the row and column it was written for.
 *  - [emailHash]: HMAC-SHA256 of the normalised address under a separate label, for per-address rate
 *    limits and opt-outs without opening anything.
 *  - [newToken]/[tokenHash]: the status-page token is 32 random bytes; only its SHA-256 is looked up.
 *
 * Keys are versioned for rotation: [currentVersion] seals and hashes everything new, and rows record
 * the version they were written with (`key_version`). Older keys stay in [keys] so in-flight nights
 * can still be opened and opt-outs stored under an old key still match ([emailHashes]).
 *
 * Nothing here logs.
 */
class SafetyContactCrypto(
    val currentVersion: Int,
    keys: Map<Int, String>,
) {
    /** A single, version-1 key (local, tests). */
    constructor(secret: String) : this(1, mapOf(1 to secret))

    private val sealKeys: Map<Int, SecretKeySpec> =
        keys.mapValues { (_, secret) -> SecretKeySpec(sha256("$SEAL_DOMAIN$secret".toByteArray(Charsets.UTF_8)), "AES") }
    private val hashKeys: Map<Int, ByteArray> =
        keys.mapValues { (_, secret) -> sha256("$HASH_DOMAIN$secret".toByteArray(Charsets.UTF_8)) }

    init {
        require(currentVersion in keys) { "The current safety contact key version has no key." }
    }

    fun seal(
        contactId: UUID,
        field: String,
        value: String,
    ): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, sealKeys.getValue(currentVersion), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associatedData(contactId, field))
        return nonce + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    }

    /** The value, or null when the blob was not sealed by key [keyVersion] for [contactId] and [field]. */
    fun open(
        contactId: UUID,
        field: String,
        sealed: ByteArray,
        keyVersion: Int = currentVersion,
    ): String? {
        val key = sealKeys[keyVersion] ?: return null
        if (sealed.size <= NONCE_BYTES + TAG_BITS / 8) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.copyOfRange(0, NONCE_BYTES)))
            cipher.updateAAD(associatedData(contactId, field))
            cipher.doFinal(sealed.copyOfRange(NONCE_BYTES, sealed.size)).toString(Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: ProviderException) {
            null
        }
    }

    /** The address's keyed hash under the current key (what new rows store). */
    fun emailHash(normalisedEmail: String): String = emailHashUnder(hashKeys.getValue(currentVersion), normalisedEmail)

    /** The address's keyed hash under every known key version, for matching opt-outs written earlier. */
    fun emailHashes(normalisedEmail: String): Map<Int, String> = hashKeys.mapValues { (_, key) -> emailHashUnder(key, normalisedEmail) }

    private fun emailHashUnder(
        key: ByteArray,
        normalisedEmail: String,
    ): String {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(key, HMAC))
        return base64Url(mac.doFinal(normalisedEmail.toByteArray(Charsets.UTF_8)))
    }

    fun newToken(): String = base64Url(ByteArray(TOKEN_BYTES).also(random::nextBytes))

    private fun associatedData(
        contactId: UUID,
        field: String,
    ): ByteArray = "safety-contact:$contactId:$field".toByteArray(Charsets.UTF_8)

    companion object {
        const val FIELD_EMAIL = "email"
        const val FIELD_TOKEN = "token"

        private const val SEAL_DOMAIN = "pynapli-safety-contact-seal-v1:"
        private const val HASH_DOMAIN = "pynapli-safety-contact-hash-v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val HMAC = "HmacSHA256"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val TOKEN_BYTES = 32
        private val random = SecureRandom()

        /** Lookup form of a status-page token. Plain SHA-256: the token is 256 random bits. */
        fun tokenHash(token: String): String = base64Url(sha256(token.toByteArray(Charsets.UTF_8)))

        /** A presented path segment that could be one of our tokens (43 base64url chars). */
        fun looksLikeToken(candidate: String): Boolean =
            candidate.length == TOKEN_CHARS &&
                candidate.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

        private const val TOKEN_CHARS = 43

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
