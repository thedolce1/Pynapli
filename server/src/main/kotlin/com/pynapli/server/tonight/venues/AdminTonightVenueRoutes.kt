package com.pynapli.server.tonight.venues

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.requireAdminActor
import com.pynapli.server.moderation.requiredAdminReason
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

/**
 * Admin review of the Tonight venue directory (T4a). Registered only when an admin token is
 * configured. Operator-level (`requireAdminActor`, no senior role or MFA): venues are public business
 * data. Every decision needs `X-Admin-Reason` and writes a `tonight_venue.*` /
 * `tonight_venue_suggestion.*` audit row on top of the AdminAuditPlugin trail.
 */
fun Application.configureAdminTonightVenueRoutes(
    config: ServerConfig,
    service: TonightVenueModerationService,
) {
    val adminApiToken = config.adminApiToken ?: return

    routing {
        route("/v1/admin/tonight-venues") {
            get {
                call.requireAdminActor(adminApiToken, config)
                val query = call.request.queryParameters
                call.respond(service.list(query["status"], query["flagged"], query["limit"], query["after"]))
            }

            get("/suggestions") {
                call.requireAdminActor(adminApiToken, config)
                val query = call.request.queryParameters
                call.respond(service.listSuggestions(query["status"], query["limit"]))
            }

            post("/suggestions/{suggestionId}/approve") {
                val actor = call.requireAdminActor(adminApiToken, config)
                val reason = call.requiredAdminReason()
                val body = call.receiveNullable<AdminTonightVenueSuggestionApproveRequestDto>()
                call.respond(service.approveSuggestion(call.parameters["suggestionId"], body, actor.actorId, reason))
            }

            post("/suggestions/{suggestionId}/reject") {
                val actor = call.requireAdminActor(adminApiToken, config)
                val reason = call.requiredAdminReason()
                call.respond(service.rejectSuggestion(call.parameters["suggestionId"], actor.actorId, reason))
            }

            post("/{venueId}/approve") {
                val actor = call.requireAdminActor(adminApiToken, config)
                val reason = call.requiredAdminReason()
                val body = call.receiveNullable<AdminTonightVenueApproveRequestDto>()
                call.respond(service.approve(call.parameters["venueId"], body, actor.actorId, reason))
            }

            post("/{venueId}/reject") {
                val actor = call.requireAdminActor(adminApiToken, config)
                call.respond(service.reject(call.parameters["venueId"], actor.actorId, call.requiredAdminReason()))
            }

            post("/{venueId}/close") {
                val actor = call.requireAdminActor(adminApiToken, config)
                call.respond(service.close(call.parameters["venueId"], actor.actorId, call.requiredAdminReason()))
            }

            post("/{venueId}/reopen") {
                val actor = call.requireAdminActor(adminApiToken, config)
                call.respond(service.reopen(call.parameters["venueId"], actor.actorId, call.requiredAdminReason()))
            }

            post("/{venueId}/edit") {
                val actor = call.requireAdminActor(adminApiToken, config)
                val reason = call.requiredAdminReason()
                val body = call.receiveNullable<AdminTonightVenueEditRequestDto>()
                call.respond(service.edit(call.parameters["venueId"], body, actor.actorId, reason))
            }
        }
    }
}
