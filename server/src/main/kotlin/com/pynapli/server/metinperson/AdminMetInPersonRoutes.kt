package com.pynapli.server.metinperson

import com.pynapli.server.admin.AdminMfaGuard
import com.pynapli.server.admin.requireAdminMfa
import com.pynapli.server.admin.requireSeniorAdmin
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.ModerationException
import com.pynapli.server.moderation.requireAdminActor
import com.pynapli.server.moderation.requiredStepUpAdminReason
import com.pynapli.server.moderation.uuidPathParameter
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.util.UUID

/**
 * Admin moderation for "Met in person": the minimal read view and three actions, new routes under the
 * existing admin gate. Every route reveals or changes who vouched for whom, so all of them take the
 * same gate as the admin user lookup: admin token + actor, senior role, step-up MFA, and a required
 * `X-Admin-Reason`; each writes its own `met_in_person.*` audit row (plus the request-level row for the
 * POSTs). Not installed without an admin token.
 */
fun Application.configureAdminMetInPersonRoutes(
    config: ServerConfig,
    service: AdminMetInPersonService,
    adminMfaGuard: AdminMfaGuard,
) {
    val adminApiToken = config.adminApiToken ?: return

    // SEC-2: token and actor, senior role and reason here; each route then parses its path and body
    // and spends the one-time MFA code last, so a refused or malformed request never burns it.
    fun ApplicationCall.requireSeniorWithReason(): Pair<String, String> {
        val actor = requireAdminActor(adminApiToken, config)
        requireSeniorAdmin(config, actor.actorId)
        return actor.actorId to requiredStepUpAdminReason()
    }

    fun ApplicationCall.uuidParameter(name: String): UUID = uuidPathParameter(name)

    routing {
        route("/v1/admin/met-in-person") {
            get("/users/{userId}") {
                val (actorId, reason) = call.requireSeniorWithReason()
                val userId = call.uuidParameter("userId")
                call.requireAdminMfa(adminMfaGuard, actorId)
                call.respond(service.view(actorId, userId, reason))
            }

            // Body: { subjectUserId, voided } (false un-voids). The subject is checked against the row's token.
            post("/confirmations/{confirmationId}/void") {
                val (actorId, reason) = call.requireSeniorWithReason()
                val confirmationId = call.uuidParameter("confirmationId")
                val request = call.receive<AdminMetInPersonVoidRequestDto>()
                val subjectUserId = request.subjectUserId.toUserIdOrThrow()
                call.requireAdminMfa(adminMfaGuard, actorId)
                call.respond(
                    service.setConfirmationVoided(
                        actorId = actorId,
                        subjectUserId = subjectUserId,
                        confirmationId = confirmationId,
                        voided = request.voided,
                        reason = reason,
                    ),
                )
            }

            // The voucher id travels in the body, never the path (request-level audit rows store paths).
            post("/vouchers/void") {
                val (actorId, reason) = call.requireSeniorWithReason()
                val request = call.receive<AdminMetInPersonVoidVoucherRequestDto>()
                val voucherUserId = request.voucherUserId.toUserIdOrThrow()
                call.requireAdminMfa(adminMfaGuard, actorId)
                call.respond(service.setVoucherVoided(actorId, voucherUserId, request.voided, reason))
            }

            post("/users/{userId}/freeze") {
                val (actorId, reason) = call.requireSeniorWithReason()
                val userId = call.uuidParameter("userId")
                val request = call.receiveNullable<AdminMetInPersonFreezeRequestDto>()
                call.requireAdminMfa(adminMfaGuard, actorId)
                call.respond(service.setFrozen(actorId, userId, request?.frozen ?: true, reason))
            }
        }
    }
}

private fun String.toUserIdOrThrow(): UUID = runCatching { UUID.fromString(trim()) }.getOrNull() ?: throw ModerationException("INVALID_USER_ID")
