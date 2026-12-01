package com.pynapli.server.tonight.checkin

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.shared.network.dto.TonightCheckInRequestDto
import com.pynapli.shared.network.dto.TonightVenueRosterRequestDto
import com.pynapli.shared.network.dto.UpdateTonightCheckInRequestDto
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException

/**
 * Tonight venue check-in routes (T4b, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). Bearer-authed and
 * token-derived; every venue id travels in a JSON body, never a URL. Thin: [TonightCheckInService]
 * enforces every rule. Check-out takes no body, is never rate-limited and never gated.
 */
fun Application.configureTonightCheckInRoutes(
    authService: AuthService,
    service: TonightCheckInService,
) {
    routing {
        post("/v1/me/tonight/check-in") {
            val user = call.authenticatedUser(authService)
            val body =
                call.receiveNullable<TonightCheckInRequestDto>()
                    ?: throw TonightSessionException("TONIGHT_VENUE_NOT_FOUND")
            call.respond(service.checkIn(user.id, body))
        }

        patch("/v1/me/tonight/check-in") {
            val user = call.authenticatedUser(authService)
            val body = call.receiveNullable<UpdateTonightCheckInRequestDto>() ?: UpdateTonightCheckInRequestDto(shareVenueWithPartner = false)
            call.respond(service.update(user.id, body))
        }

        // Leaving is never refused: no body, no limit, no gate, no Redis.
        post("/v1/me/tonight/check-out") {
            val user = call.authenticatedUser(authService)
            call.respond(service.checkOut(user.id))
        }

        post("/v1/me/tonight/check-in/approve") {
            val user = call.authenticatedUser(authService)
            call.respond(service.approve(user.id))
        }

        post("/v1/me/tonight/check-in/decline") {
            val user = call.authenticatedUser(authService)
            call.respond(service.decline(user.id))
        }

        // "Here now": a malformed or missing body gets the same empty answer as everyone not there.
        post("/v1/tonight/venues/here") {
            val user = call.authenticatedUser(authService)
            val venueId = call.rosterVenueIdOrNull()
            call.respond(service.roster(user.id, venueId))
        }
    }
}

private suspend fun ApplicationCall.rosterVenueIdOrNull(): String? =
    try {
        receiveNullable<TonightVenueRosterRequestDto>()?.venueId
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
