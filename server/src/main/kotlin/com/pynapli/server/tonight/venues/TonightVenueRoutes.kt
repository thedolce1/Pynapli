package com.pynapli.server.tonight.venues

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.shared.network.dto.ReportTonightVenueClosedRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.JsonElement

/**
 * Member side of the Tonight venue directory (T4a, PLAYING_TONIGHT_SPEC "Venue check-in (T4)").
 * Bearer-authed and token-derived; every request is a POST body so venue ids and typed text never sit
 * in URLs or request logs. Thin: [TonightVenueService] enforces every rule and rate limit.
 */
fun Application.configureTonightVenueRoutes(
    authService: AuthService,
    service: TonightVenueService,
) {
    routing {
        post("/v1/tonight/venues/nearby") {
            val user = call.authenticatedUser(authService)
            val body = call.receiveNullable<TonightVenueNearbyRequestDto>() ?: TonightVenueNearbyRequestDto()
            call.respond(service.nearby(user.id, body))
        }

        post("/v1/tonight/venues/suggest") {
            val user = call.authenticatedUser(authService)
            // Decoded strictly by the service: any field outside the contract (coordinates) is refused.
            val body = call.receiveNullable<JsonElement>()
            call.respond(service.suggest(user.id, body))
        }

        post("/v1/tonight/venues/report-closed") {
            val user = call.authenticatedUser(authService)
            val body =
                call.receiveNullable<ReportTonightVenueClosedRequestDto>()
                    ?: throw TonightSessionException("TONIGHT_VENUE_NOT_FOUND")
            call.respond(service.reportClosed(user.id, body))
        }
    }
}
