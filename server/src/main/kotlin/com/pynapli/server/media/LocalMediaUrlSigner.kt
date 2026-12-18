package com.pynapli.server.media

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SEC-3 finding 9: HMAC-signed, expiring URLs for the LOCAL dev media routes (`/v1/media/uploads/local/…`),
 * the local twin of the GCS V4 signatures. Before this the local routes took any asset id with no auth,
 * so anyone behind the demo tunnel could overwrite another member's approved photo or keep reading a
 * private-album photo after the grant was revoked.
 *
 * Why signed rather than loopback-only: the Android emulator reaches the host as `10.0.2.2` (which
 * the server sees as loopback), but physical devices on the LAN and the demo tunnel (forwarding
 * headers) are not loopback, and both are supported local-QA targets (`configureRequestMediaBaseUrl`).
 *
 * - GET binds the asset id, the rendition (`orig`, `thumb`, `card`, `private-thumb`, `private-view`) and the expiry.
 * - PUT binds the asset id, the content type, the size cap, the staging flag and the expiry; the route
 *   also requires the request's Content-Type to equal the signed one, and writes create-only.
 *
 * The key is random per server process ([random]): restarting the dev server invalidates outstanding
 * URLs, and clients refetch them like they do expired GCS URLs. Never logs a URL or a signature.
 */
class LocalMediaUrlSigner(
    key: ByteArray,
    private val clock: Clock = Clock.systemUTC(),
    private val getTtl: Duration = Duration.ofMinutes(15),
) {
    private val keySpec = SecretKeySpec(key.copyOf(), HMAC)

    init {
        require(key.size >= MIN_KEY_BYTES) { "local media URL key too short" }
    }

    /** The query string (no leading `?`) for a GET of [rendition] of [mediaAssetId]. */
    fun signGet(
        mediaAssetId: UUID,
        rendition: String,
    ): String {
        val expires = clock.instant().plus(getTtl).epochSecond
        return "exp=$expires&sig=${mac(getPayload(mediaAssetId, rendition, expires))}"
    }

    /** The query string (no leading `?`) for one PUT of [mediaAssetId]. */
    fun signPut(
        mediaAssetId: UUID,
        contentType: String,
        maxBytes: Long,
        staged: Boolean,
        ttl: Duration,
    ): String {
        val expires = clock.instant().plus(ttl).epochSecond
        val stage = if (staged) "1" else "0"
        val sig = mac(putPayload(mediaAssetId, contentType, maxBytes, stage, expires))
        return "ct=${URLEncoder.encode(contentType, StandardCharsets.UTF_8)}&max=$maxBytes&stage=$stage&exp=$expires&sig=$sig"
    }

    fun verifyGet(
        mediaAssetId: UUID,
        rendition: String,
        expires: String?,
        signature: String?,
    ): Boolean {
        val exp = expires?.toLongOrNull() ?: return false
        if (signature == null || exp < clock.instant().epochSecond) return false
        return constantTimeEquals(signature, mac(getPayload(mediaAssetId, rendition, exp)))
    }

    /** The verified PUT grant, or null when the signature is missing, wrong or expired. */
    fun verifyPut(
        mediaAssetId: UUID,
        contentType: String?,
        maxBytes: String?,
        stage: String?,
        expires: String?,
        signature: String?,
    ): LocalPutGrant? {
        val exp = expires?.toLongOrNull() ?: return null
        val max = maxBytes?.toLongOrNull() ?: return null
        if (contentType == null || signature == null || stage !in setOf("0", "1") || exp < clock.instant().epochSecond) return null
        val decodedType = URLDecoder.decode(contentType, StandardCharsets.UTF_8)
        val expected = mac(putPayload(mediaAssetId, decodedType, max, stage!!, exp))
        if (!constantTimeEquals(signature, expected)) return null
        return LocalPutGrant(contentType = decodedType, maxBytes = max, staged = stage == "1")
    }

    private fun getPayload(
        mediaAssetId: UUID,
        rendition: String,
        expires: Long,
    ) = "GET\n$mediaAssetId\n$rendition\n$expires"

    private fun putPayload(
        mediaAssetId: UUID,
        contentType: String,
        maxBytes: Long,
        stage: String,
        expires: Long,
    ) = "PUT\n$mediaAssetId\n${contentType.lowercase()}\n$maxBytes\n$stage\n$expires"

    private fun mac(payload: String): String {
        val mac = Mac.getInstance(HMAC)
        mac.init(keySpec)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun constantTimeEquals(
        a: String,
        b: String,
    ): Boolean = MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

    companion object {
        private const val HMAC = "HmacSHA256"
        private const val MIN_KEY_BYTES = 32

        const val RENDITION_ORIGINAL = "orig"
        const val RENDITION_THUMBNAIL = "thumb"
        const val RENDITION_CARD = "card"

        // Slice 3: the private album / chat photo renditions.
        const val RENDITION_PRIVATE_THUMB = "private-thumb"
        const val RENDITION_PRIVATE_VIEW = "private-view"

        /** A fresh random key: URLs live as long as this server process. */
        fun random(clock: Clock = Clock.systemUTC()): LocalMediaUrlSigner = LocalMediaUrlSigner(ByteArray(32).also(SecureRandom()::nextBytes), clock)
    }
}

/** What a verified local PUT may write. */
data class LocalPutGrant(
    val contentType: String,
    val maxBytes: Long,
    val staged: Boolean,
)
