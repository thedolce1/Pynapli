package com.pynapli.server.swipe

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * S2-3 review: the daily deck order and the liker slot positions are keyed with a server-only secret.
 * With a public seed (viewer id + date), a client could recompute its own "natural" order and its liker
 * slots, spot cards lifted out of place, and so tell who liked a Free member: the paid Likes You list.
 * Keyed, neither can be computed outside the server. The key is derived (HMAC, its own domain) from the
 * Swipe deck-token secret at startup, so every replica agrees and nothing new needs provisioning; tests
 * and local development use the fixed default.
 */
internal object SwipeRankingKey {
    private const val DEFAULT_SECRET = "pynapli-local-swipe-ranking-key"

    @Volatile
    private var key: ByteArray = derive(DEFAULT_SECRET)

    /** Called once from the Swipe wiring with the configured deck-token secret. */
    fun configure(deckTokenSecret: String) {
        require(deckTokenSecret.isNotBlank()) { "Swipe ranking key needs a non-blank secret" }
        key = derive(deckTokenSecret)
    }

    /** Hex HMAC-SHA256 of [message] under the ranking key. */
    fun hmacHex(message: String): String = hmac(message).joinToString("") { "%02x".format(it) }

    fun hmac(message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray())
    }

    private fun derive(secret: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal("pynapli:swipe-ranking:v1".toByteArray())
    }
}
