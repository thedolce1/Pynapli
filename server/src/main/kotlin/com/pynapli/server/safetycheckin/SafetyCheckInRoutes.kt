package com.pynapli.server.safetycheckin

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import com.pynapli.server.safety.SafetyException
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing

/**
 * Member side of the safety check-in (bearer-authed; TRUST_AND_SAFETY_SPEC "Safety check-in"). Thin:
 * [SafetyCheckInService] enforces every rule. Never gated by plan or risk tier ("Do not block safety
 * actions due to risk tier"). In-app only: there are no public routes.
 */
fun Application.configureSafetyCheckInRoutes(
    authService: AuthService,
    service: SafetyCheckInService,
) {
    routing {
        get("/v1/me/safety") {
            val user = call.authenticatedUser(authService)
            call.respond(service.overview(user.id))
        }

        post("/v1/me/safety/share") {
            val user = call.authenticatedUser(authService)
            val body = call.receiveNullable<StartSafetyShareRequestDto>() ?: throw SafetyException("INVALID_SAFETY_REQUEST")
            call.respond(service.start(user.id, body))
        }

        post("/v1/me/safety/share/check-in") {
            val user = call.authenticatedUser(authService)
            val body = call.receiveNullable<SafetyCheckInRequestDto>() ?: SafetyCheckInRequestDto()
            call.respond(service.checkIn(user.id, body))
        }

        delete("/v1/me/safety/share") {
            val user = call.authenticatedUser(authService)
            call.respond(service.end(user.id))
        }
    }
}
