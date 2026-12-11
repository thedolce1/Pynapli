package com.pynapli.server.moderation

import com.pynapli.server.auth.bearerTokenOrNull
import com.pynapli.server.config.ServerConfig
import io.ktor.server.application.ApplicationCall
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal data class AdminActor(
    val actorId: String,
)

/**
 * The shared admin token (constant-time compare), then the self-declared `X-Admin-Id`. Once admin
 * roles are configured (always, in production-like environments: SEC-2 startup validation), the id
 * must be one of the configured actors; anything else is `ADMIN_FORBIDDEN`, so a token holder can't
 * act, or be audited, under an invented name.
 */
internal fun ApplicationCall.requireAdminActor(
    expectedToken: String,
    config: ServerConfig,
): AdminActor {
    val suppliedToken =
        request.headers["X-Admin-Token"]
            ?: bearerTokenOrNull()
            ?: throw ModerationException("ADMIN_UNAUTHENTICATED")

    if (!constantTimeEquals(expectedToken, suppliedToken)) {
        throw ModerationException("ADMIN_FORBIDDEN")
    }

    val actorId =
        request.headers["X-Admin-Id"]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw ModerationException("INVALID_ADMIN_ACTOR")
    if (!config.isConfiguredAdminActor(actorId)) throw ModerationException("ADMIN_FORBIDDEN")
    return AdminActor(actorId = actorId)
}

internal fun ApplicationCall.requiredAdminReason(): String =
    request.headers["X-Admin-Reason"]
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: throw ModerationException("MODERATION_REASON_REQUIRED")

private fun constantTimeEquals(
    expected: String,
    actual: String,
): Boolean =
    MessageDigest.isEqual(
        expected.toByteArray(StandardCharsets.UTF_8),
        actual.toByteArray(StandardCharsets.UTF_8),
    )

/** True when no admin roles are configured (local dev), or [actorId] is one of the configured actors. */
internal fun ServerConfig.isConfiguredAdminActor(actorId: String): Boolean = adminRoles.isEmpty() || actorId in adminRoles
