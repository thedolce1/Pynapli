package com.pynapli.server.location

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals a G3-C browse centre into an opaque token bound to one viewer and an expiry: AES-256-GCM with
 * a key derived from the discovery cursor secret under its own label (the DiscoveryCursorCodec
 * pattern). A client can't read the centre back, forge one, or reuse another member's token, so the
 * only browse centres the Grid and Swipe ever rank from are places the browse endpoint validated.
 */
class BrowseTokenCodec(
    secret: String,
) {
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = false
        }

    private val encryptionKey: SecretKeySpec =
        secret
            .also { value -> require(value.isNotBlank()) { "Browse token secret must not be blank." } }
            .toByteArray(StandardCharsets.UTF_8)
            .let { secretBytes ->
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
                SecretKeySpec(mac.doFinal(KEY_DERIVATION_LABEL.toByteArray(StandardCharsets.UTF_8)), "AES")
            }

    private val secureRandom = SecureRandom()

    fun encode(
        viewerUserId: UUID,
        center: BrowseCenter,
        expiresAt: Instant,
    ): String {
        val payload =
            BrowseTokenPayload(
                viewer = viewerUserId.toString(),
                latitude = center.latitude,
                longitude = center.longitude,
                expiresAtEpochSecond = expiresAt.epochSecond,
            )
        val nonce = ByteArray(GCM_NONCE_BYTES).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(TOKEN_VERSION_BYTES)
        val sealed = cipher.doFinal(json.encodeToString(BrowseTokenPayload.serializer(), payload).toByteArray(StandardCharsets.UTF_8))
        return "$TOKEN_VERSION.${Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + sealed)}"
    }

    /**
     * The centre sealed in [token], or null when the token is malformed, tampered with, sealed for
     * another viewer, or expired at [now]. Callers answer null with their surface's
     * `INVALID_BROWSE_TOKEN`, and the client falls back to nearby.
     */
    fun decode(
        token: String,
        viewerUserId: UUID,
        now: Instant,
    ): BrowseCenter? {
        val parts = token.trim().split(".")
        if (parts.size != 2 || parts[0] != TOKEN_VERSION) return null
        val box = runCatching { Base64.getUrlDecoder().decode(parts[1]) }.getOrNull() ?: return null
        if (box.size < GCM_NONCE_BYTES + GCM_TAG_BITS / 8) return null
        val payloadJson =
            runCatching {
                val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(GCM_TAG_BITS, box, 0, GCM_NONCE_BYTES))
                cipher.updateAAD(TOKEN_VERSION_BYTES)
                String(cipher.doFinal(box, GCM_NONCE_BYTES, box.size - GCM_NONCE_BYTES), StandardCharsets.UTF_8)
            }.getOrNull() ?: return null
        val payload = runCatching { json.decodeFromString(BrowseTokenPayload.serializer(), payloadJson) }.getOrNull() ?: return null
        if (payload.viewer != viewerUserId.toString()) return null
        if (now.epochSecond >= payload.expiresAtEpochSecond) return null
        return runCatching { BrowseCenter(latitude = payload.latitude, longitude = payload.longitude) }.getOrNull()
    }

    private companion object {
        const val TOKEN_VERSION = "b1"
        val TOKEN_VERSION_BYTES = TOKEN_VERSION.toByteArray(StandardCharsets.UTF_8)
        const val KEY_DERIVATION_LABEL = "pynapli/browse-center/aes-gcm/v1"
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_NONCE_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

@Serializable
private data class BrowseTokenPayload(
    val viewer: String,
    val latitude: Double,
    val longitude: Double,
    val expiresAtEpochSecond: Long,
)
