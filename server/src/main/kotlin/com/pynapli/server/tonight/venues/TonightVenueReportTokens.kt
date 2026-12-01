package com.pynapli.server.tonight.venues

import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Keyed pseudonym for a "this venue has closed" report: HMAC-SHA256 over the member and venue under
 * K3 (`PYNAPLI_MET_IN_PERSON_TOKEN_SECRET`, the server's pseudonymous-token key, as in
 * [com.pynapli.server.metinperson.MetInPersonTokens]) with its own domain prefix, so it can never
 * equal a Met in person token. One report per member per venue is enforced on the token; the member id
 * is never stored. Rotating K3 only lets a member report a venue once more.
 */
class TonightVenueReportTokens(
    secret: String,
) {
    // Checked before the key is built (SecretKeySpec itself throws on an empty key).
    private val key =
        run {
            require(secret.isNotEmpty()) { "The venue report key must not be empty" }
            SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM)
        }

    fun reporterToken(
        userId: UUID,
        venueId: UUID,
    ): String {
        // Mac is not thread-safe; one per call is cheap next to the database round trip.
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        val digest = mac.doFinal("tonight-venue-closed:$userId:$venueId".toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        digest.forEach { byte ->
            val value = byte.toInt() and 0xff
            out.append(HEX[value ushr 4])
            out.append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    companion object {
        private const val ALGORITHM = "HmacSHA256"
        private const val HEX = "0123456789abcdef"
    }
}
