package com.pynapli.server.auth

import com.pynapli.server.auth.security.RefreshReplaySeal
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.auth.security.TokenGenerator
import com.pynapli.shared.network.dto.AuthSessionDto
import com.pynapli.shared.network.dto.AuthUserDto
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID

internal class AuthSessionManager(
    private val repository: AuthRepository,
    private val clock: Clock,
    private val cache: AuthAccessSessionCache,
    /** After reuse detection revoked one of [userId]'s sessions: publish it (caches, open sockets). */
    private val onSessionRevokedForReuse: (userId: UUID) -> Unit = {},
) {
    suspend fun createSession(
        user: UserRecord,
        deviceId: String?,
        platform: String?,
        appVersion: String?,
    ): AuthSessionDto {
        val now = clock.instant()
        val accessToken = TokenGenerator.newToken()
        val refreshToken = TokenGenerator.newToken()
        repository.createSession(
            sessionId = UUID.randomUUID(),
            userId = user.id,
            accessTokenHash = Sha256.hash(accessToken),
            refreshTokenHash = Sha256.hash(refreshToken),
            // Client-supplied labels: trimmed and capped so a client can't store arbitrary blobs.
            deviceId = deviceId.capped(128),
            platform = platform.capped(32),
            appVersion = appVersion.capped(64),
            accessExpiresAt = now.plus(AUTH_ACCESS_TOKEN_TTL),
            refreshExpiresAt = now.plus(AUTH_REFRESH_TOKEN_TTL),
        )

        return AuthSessionDto(
            accessToken = accessToken,
            refreshToken = refreshToken,
            user = AuthUserDto(userId = user.id.toString(), status = user.status),
        )
    }

    suspend fun refresh(refreshToken: String): AuthSessionDto {
        val now = clock.instant()
        val presentedRefreshTokenHash = Sha256.hash(refreshToken)
        val session = repository.findSessionByRefreshTokenHash(presentedRefreshTokenHash)
        // Not a current refresh token: it may be one a rotation consumed moments ago.
        if (session == null) return replay(refreshToken, presentedRefreshTokenHash, now)

        if (session.revokedAt != null || session.refreshExpiresAt <= now) {
            throw AuthException("INVALID_REFRESH_TOKEN")
        }
        if (session.userStatus != "active") throw AuthException("ACCOUNT_NOT_ACTIVE")
        cache.remove(session.accessTokenHash)

        val newAccessToken = TokenGenerator.newToken()
        val newRefreshToken = TokenGenerator.newToken()
        val accessExpiresAt = now.plus(AUTH_ACCESS_TOKEN_TTL)
        val refreshExpiresAt = now.plus(AUTH_REFRESH_TOKEN_TTL)
        // Sealed under a key derived from the token being consumed, so only a caller presenting that
        // same token again can get these tokens back (see replay()).
        val sealed = RefreshReplaySeal.seal(refreshToken, session.id, newAccessToken, newRefreshToken)
        val rotated =
            repository.rotateSession(
                sessionId = session.id,
                presentedRefreshTokenHash = presentedRefreshTokenHash,
                accessTokenHash = Sha256.hash(newAccessToken),
                refreshTokenHash = Sha256.hash(newRefreshToken),
                accessExpiresAt = accessExpiresAt,
                refreshExpiresAt = refreshExpiresAt,
                replayNonce = sealed.nonce,
                replayCiphertext = sealed.ciphertext,
                replayExpiresAt = now.plus(AUTH_REFRESH_REPLAY_GRACE),
            )
        // Lost the compare-and-swap: a concurrent request with this same token rotated first. Converge
        // on the tokens it issued rather than rejecting (or minting a second set).
        if (rotated == null) return replay(refreshToken, presentedRefreshTokenHash, now)
        // Evict again now the rotation has committed: an authenticate() racing the window above can
        // re-cache the still-valid old access token, which would otherwise keep working for the TTL.
        cache.remove(session.accessTokenHash)

        return AuthSessionDto(
            accessToken = newAccessToken,
            refreshToken = newRefreshToken,
            user = AuthUserDto(userId = rotated.userId.toString(), status = rotated.userStatus),
        )
    }

    /**
     * Idempotent retry of a refresh whose response was lost (or that lost a race to a concurrent
     * refresh with the same token): within [AUTH_REFRESH_REPLAY_GRACE] of the rotation that consumed
     * [refreshToken], return the very tokens that rotation issued. Mints nothing and writes nothing, so
     * it cannot extend a session; it applies the same revoked/expired/account checks as a refresh, and
     * only the single most recent previous token of an unrevoked session qualifies.
     */
    private suspend fun replay(
        refreshToken: String,
        presentedRefreshTokenHash: String,
        now: Instant,
    ): AuthSessionDto {
        val replay = repository.findRefreshReplay(presentedRefreshTokenHash)
        // Not the session's most recent previous token, or that token's grace is over: if a rotation
        // consumed it, someone is presenting a spent token (SEC-1 reuse detection).
        if (replay == null || replay.replayExpiresAt <= now) {
            revokeOnReuse(presentedRefreshTokenHash, now)
            throw AuthException("INVALID_REFRESH_TOKEN")
        }
        val session = replay.session
        if (session.revokedAt != null || session.refreshExpiresAt <= now) {
            throw AuthException("INVALID_REFRESH_TOKEN")
        }
        val (accessToken, currentRefreshToken) =
            RefreshReplaySeal.open(refreshToken, session.id, replay.nonce, replay.ciphertext)
                ?: throw AuthException("INVALID_REFRESH_TOKEN")
        // Only ever hand back the session's live tokens (written in the same UPDATE as the blob, so
        // this holds unless the row was changed some other way; then refuse rather than guess).
        if (Sha256.hash(accessToken) != session.accessTokenHash || Sha256.hash(currentRefreshToken) != session.refreshTokenHash) {
            throw AuthException("INVALID_REFRESH_TOKEN")
        }
        if (session.userStatus != "active") throw AuthException("ACCOUNT_NOT_ACTIVE")

        return AuthSessionDto(
            accessToken = accessToken,
            refreshToken = currentRefreshToken,
            user = AuthUserDto(userId = session.userId.toString(), status = session.userStatus),
        )
    }

    /**
     * SEC-1 refresh-token reuse detection (OAuth 2.0 Security BCP): a refresh token that a rotation
     * already consumed, presented after its replay grace, means two parties hold this session (the
     * legitimate client and whoever took a copy). Neither can be told apart, so the whole session is
     * revoked and the revocation published; the member signs in again. Inside the grace nothing
     * happens: that is a lost response or two tabs racing (the token is still refused unless it is the
     * one replayable previous token). The answer is INVALID_REFRESH_TOKEN either way.
     */
    private suspend fun revokeOnReuse(
        presentedRefreshTokenHash: String,
        now: Instant,
    ) {
        val consumed = repository.findConsumedRefreshToken(presentedRefreshTokenHash) ?: return
        if (now < consumed.graceEndsAt) return
        if (!repository.revokeSession(consumed.sessionId)) return
        logger.warn("A spent refresh token was presented again; session {} revoked", consumed.sessionId)
        onSessionRevokedForReuse(consumed.userId)
    }

    suspend fun authenticate(accessToken: String): UserRecord {
        val now = clock.instant()
        val accessTokenHash = Sha256.hash(accessToken)
        cache.get(accessTokenHash, now)?.let { return it }

        val session =
            repository.findSessionByAccessTokenHash(accessTokenHash)
                ?: throw AuthException("UNAUTHENTICATED")

        if (session.revokedAt != null || session.accessExpiresAt <= now) throw AuthException("UNAUTHENTICATED")
        if (session.userStatus != "active") throw AuthException("ACCOUNT_NOT_ACTIVE")

        val user = UserRecord(id = session.userId, status = session.userStatus)
        cache.put(
            accessTokenHash = accessTokenHash,
            user = user,
            sessionExpiresAt = session.accessExpiresAt,
            now = now,
        )
        return user
    }

    /** Revokes the session; returns its user when this call revoked it, else null. */
    suspend fun logout(accessToken: String): UUID? {
        val accessTokenHash = Sha256.hash(accessToken)
        cache.remove(accessTokenHash)
        val session =
            repository.findSessionByAccessTokenHash(accessTokenHash)
                ?: return null
        return session.userId.takeIf { repository.revokeSession(session.id) }
    }

    fun forgetCachedAccessTokenHash(accessTokenHash: String) {
        cache.remove(accessTokenHash)
    }

    fun invalidateCachedSessionsForUser(userId: UUID) {
        cache.removeUser(userId)
    }
}

private val logger = LoggerFactory.getLogger(AuthSessionManager::class.java)

private fun String?.capped(maxLength: Int): String? =
    this
        ?.trim()
        ?.take(maxLength)
        ?.takeIf { it.isNotEmpty() }
