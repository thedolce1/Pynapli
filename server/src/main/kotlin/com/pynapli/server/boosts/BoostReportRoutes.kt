package com.pynapli.server.boosts

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing

/** G3-B Boost report. Owner-only; another person's Boost id answers 404 BOOST_NOT_FOUND. */
fun Application.configureBoostReportRoutes(
    authService: AuthService,
    boostReportService: BoostReportService,
) {
    routing {
        // A constant segment outranks {boostId}, so "latest" never parses as an id.
        get("/v1/boosts/latest/report") {
            val user = call.authenticatedUser(authService)
            call.respond(boostReportService.latestReport(user.id))
        }

        get("/v1/boosts/{boostId}/report") {
            val user = call.authenticatedUser(authService)
            call.respond(boostReportService.report(user.id, call.parameters["boostId"]))
        }

        post("/v1/boosts/{boostId}/report/seen") {
            val user = call.authenticatedUser(authService)
            call.respond(boostReportService.markReportSeen(user.id, call.parameters["boostId"]))
        }
    }
}
