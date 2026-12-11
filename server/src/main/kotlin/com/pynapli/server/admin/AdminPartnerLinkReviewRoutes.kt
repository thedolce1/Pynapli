package com.pynapli.server.admin

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.requireAdminActor
import com.pynapli.server.moderation.requiredStepUpAdminReason
import com.pynapli.server.moderation.uuidPathParameter
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

/**
 * Admin-only partner-link review (ADMIN_MODERATION_CONSOLE_SPEC "Partner Link Review"). Registered
 * only when an admin token is configured; every successful review requires a reason and writes an
 * audit row because linked-partner history is sensitive account context.
 */
fun Application.configureAdminPartnerLinkReviewRoutes(
    config: ServerConfig,
    service: AdminPartnerLinkReviewService,
    adminMfaGuard: AdminMfaGuard,
) {
    val adminApiToken = config.adminApiToken ?: return

    routing {
        route("/v1/admin/partner-links") {
            get("/{userId}") {
                val actor = call.requireAdminActor(adminApiToken, config)
                requireSeniorAdmin(config, actor.actorId)
                val reason = call.requiredStepUpAdminReason()
                val userId = call.uuidPathParameter("userId", code = "INVALID_USER_ID")
                call.requireAdminMfa(adminMfaGuard, actor.actorId)
                call.respond(service.review(actorId = actor.actorId, userId = userId, reason = reason))
            }
        }
    }
}
