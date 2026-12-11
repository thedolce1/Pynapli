package com.pynapli.server.admin

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.requireAdminActor
import com.pynapli.server.moderation.requiredStepUpAdminReason
import com.pynapli.server.moderation.uuidPathParameter
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

/**
 * Admin-only consolidated user lookup (ADMIN_MODERATION_CONSOLE_SPEC "User Lookup"). Same server-only
 * `X-Admin-Token` + `X-Admin-Id` gate as the other admin routes, and — because a lookup reveals a
 * real user's account state — it additionally requires `X-Admin-Reason` and writes an audit row.
 * Registered only when an admin token is configured.
 */
fun Application.configureAdminUserLookupRoutes(
    config: ServerConfig,
    service: AdminUserLookupService,
    adminMfaGuard: AdminMfaGuard,
) {
    val adminApiToken = config.adminApiToken ?: return

    routing {
        route("/v1/admin/users") {
            get("/{userId}") {
                val actor = call.requireAdminActor(adminApiToken, config)
                requireSeniorAdmin(config, actor.actorId)
                val reason = call.requiredStepUpAdminReason()
                val userId = call.uuidPathParameter("userId", code = "INVALID_USER_ID")
                call.requireAdminMfa(adminMfaGuard, actor.actorId)
                call.respond(service.lookup(actorId = actor.actorId, userId = userId, reason = reason))
            }

            // S2-4c support path: set a member's gender past the in-app lock. Same senior + MFA +
            // reason gate as the lookup; recorded in profile_gender_changes and the admin audit log.
            // SEC-2: every cheap check (reason, id, body, gender key) runs before the code is spent.
            post("/{userId}/gender") {
                val actor = call.requireAdminActor(adminApiToken, config)
                requireSeniorAdmin(config, actor.actorId)
                val reason = call.requiredStepUpAdminReason()
                val userId = call.uuidPathParameter("userId", code = "INVALID_USER_ID")
                val request = call.receive<AdminSetGenderRequestDto>()
                service.validatedGenderKey(request.gender)
                call.requireAdminMfa(adminMfaGuard, actor.actorId)
                call.respond(service.setGender(actorId = actor.actorId, userId = userId, gender = request.gender, reason = reason))
            }
        }
    }
}
