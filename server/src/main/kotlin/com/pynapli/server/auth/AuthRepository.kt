package com.pynapli.server.auth

import com.pynapli.server.auth.security.PasswordHash
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

interface AuthRepository {
    suspend fun createEmailUser(
        userId: UUID,
        identityId: UUID,
        emailHash: String,
        passwordHash: PasswordHash,
        birthdate: LocalDate,
        displayAge: Int,
        adultConfirmedAt: Instant,
        termsAcceptedAt: Instant,
        termsVersion: String,
        privacyAcceptedAt: Instant,
        privacyVersion: String,
    ): UserRecord

    suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord?

    suspend fun findUser(userId: UUID): UserRecord?

    suspend fun createSession(
        sessionId: UUID,
        userId: UUID,
        accessTokenHash: String,
        refreshTokenHash: String,
        deviceId: String?,
        platform: String?,
        appVersion: String?,
        accessExpiresAt: Instant,
        refreshExpiresAt: Instant,
    ): SessionRecord

    suspend fun findSessionByAccessTokenHash(tokenHash: String): SessionRecord?

    suspend fun findSessionByRefreshTokenHash(tokenHash: String): SessionRecord?

    /**
     * Compare-and-swap rotation: succeeds only while [presentedRefreshTokenHash] is still the
     * session's current refresh token, so a refresh token is exchangeable exactly once even under
     * concurrent requests. Returns null when the session was revoked or already rotated.
     *
     * In the same write, [presentedRefreshTokenHash] becomes the session's previous refresh token and
     * the sealed copy of the tokens this rotation issues ([replayNonce], [replayCiphertext], openable
     * only with the consumed token) is stored until [replayExpiresAt], replacing any earlier one. See
     * [findRefreshReplay].
     */
    suspend fun rotateSession(
        sessionId: UUID,
        presentedRefreshTokenHash: String,
        accessTokenHash: String,
        refreshTokenHash: String,
        accessExpiresAt: Instant,
        refreshExpiresAt: Instant,
        replayNonce: ByteArray,
        replayCiphertext: ByteArray,
        replayExpiresAt: Instant,
    ): SessionRecord?

    /**
     * The unrevoked session whose most recent rotation consumed the refresh token hashing to
     * [previousRefreshTokenHash], with the sealed tokens that rotation issued. Never changes the row.
     */
    suspend fun findRefreshReplay(previousRefreshTokenHash: String): RefreshReplayRecord?

    suspend fun revokeSession(sessionId: UUID): Boolean

    /**
     * SEC-1 reuse detection: the session whose rotation once consumed the refresh token hashing to
     * [tokenHash] (every rotation records it, see [rotateSession]), or null when no rotation did.
     */
    suspend fun findConsumedRefreshToken(tokenHash: String): ConsumedRefreshTokenRecord?

    /**
     * SEC-1 step-up: when the unrevoked session behind [accessTokenHash] was created by a sign-in
     * (refresh rotations never move it), or null when there is no such session.
     */
    suspend fun findSessionSignedInAt(accessTokenHash: String): Instant?

    /** The account's email-and-password sign-in, if it has one (social-only accounts don't). */
    suspend fun findPasswordHash(userId: UUID): PasswordHash?

    /**
     * SEC-1 review, rate-limit keying only: the user behind [accessTokenHash] when it belongs to an
     * unrevoked session whose refresh token is still live, *ignoring the access token's expiry*, so a
     * genuine but expired bearer counts against its member's budget instead of the anonymous one. Never
     * authenticates anything. Null for a token that matches no live session. The default (test fakes)
     * resolves nothing.
     */
    suspend fun findRateLimitUserId(accessTokenHash: String): UUID? = null
}

/** A refresh token a rotation consumed: its session, and when the consumed token's replay grace ended. */
data class ConsumedRefreshTokenRecord(
    val sessionId: UUID,
    val userId: UUID,
    val graceEndsAt: Instant,
)

/**
 * A session's sealed refresh replay: [nonce] and [ciphertext] (AES-GCM, key derived from the consumed
 * refresh token, which is not stored) and the end of its grace. Not a data class: it holds arrays.
 */
class RefreshReplayRecord(
    val session: SessionRecord,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
    val replayExpiresAt: Instant,
)

data class UserRecord(
    val id: UUID,
    val status: String,
)

data class EmailIdentityRecord(
    val userId: UUID,
    val passwordHash: PasswordHash,
    val userStatus: String,
)

data class SessionRecord(
    val id: UUID,
    val userId: UUID,
    val accessTokenHash: String,
    val refreshTokenHash: String,
    val accessExpiresAt: Instant,
    val refreshExpiresAt: Instant,
    val revokedAt: Instant?,
    val userStatus: String,
)
