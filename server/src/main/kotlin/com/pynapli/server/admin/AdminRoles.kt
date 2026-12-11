package com.pynapli.server.admin

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.ModerationException

const val ADMIN_ROLE_SENIOR = "senior"
const val ADMIN_ROLE_OPERATOR = "operator"

/**
 * Resolves an admin actor's role from the configured role map (`PYNAPLI_ADMIN_ROLES`). Two-tier
 * model: when no roles are configured (local dev only; staging/production refuse to boot without
 * them, SEC-2), enforcement is OFF and every authenticated admin is treated as senior. When roles ARE
 * configured, `requireAdminActor` already refuses an unlisted actor; an unmapped id here still falls
 * back to operator (least privilege).
 */
fun resolveAdminRole(
    config: ServerConfig,
    actorId: String,
): String {
    if (config.adminRoles.isEmpty()) return ADMIN_ROLE_SENIOR
    return config.adminRoles[actorId] ?: ADMIN_ROLE_OPERATOR
}

/**
 * Requires the actor to hold the senior role for a sensitive admin action (PII reveals, entitlement
 * changes, appeal decisions, reported-media removal). A no-op when no roles are configured; otherwise
 * throws `ADMIN_ROLE_REQUIRED` (mapped to 403) for operators / unmapped actors. Note: the actor id is
 * still sent by the caller over the shared admin token (it must be a configured actor, SEC-2), so this
 * is separation-of-duties on top of the token; the real second factor is the step-up MFA gate.
 */
fun requireSeniorAdmin(
    config: ServerConfig,
    actorId: String,
) {
    if (resolveAdminRole(config, actorId) != ADMIN_ROLE_SENIOR) {
        throw ModerationException("ADMIN_ROLE_REQUIRED")
    }
}
