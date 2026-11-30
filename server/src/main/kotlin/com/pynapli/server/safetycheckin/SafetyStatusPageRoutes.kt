package com.pynapli.server.safetycheckin

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing

/**
 * PUBLIC: the trusted contacts' status page (TRUST_AND_SAFETY_SPEC "Safety check-in";
 * SECURITY_ROUTE_MATRIX "Public"). No session: the 256-bit token in the path is the capability.
 * Per-IP rate limited (SAFETY_STATUS_PAGE_IP), App Check exempt (a browser, not the app), the token
 * masked in request logs (`loggablePath`), and every failure answers the same 404 page. The forms
 * are POST so a mail scanner that prefetches links can't unsubscribe or report anyone.
 */
internal fun Application.configureSafetyStatusPageRoutes(service: SafetyStatusPageService) {
    routing {
        get("/safety/{token}") {
            val token = call.parameters["token"].orEmpty()
            val view = service.view(token)
            if (view == null) {
                call.respondSafetyPage(SafetyStatusHtml.notFound(), HttpStatusCode.NotFound)
            } else {
                call.respondSafetyPage(SafetyStatusHtml.status(view, token), HttpStatusCode.OK)
            }
        }

        post("/safety/{token}/unsubscribe") {
            val token = call.parameters["token"].orEmpty()
            if (service.unsubscribe(token)) {
                call.respondSafetyPage(SafetyStatusHtml.unsubscribed(), HttpStatusCode.OK)
            } else {
                call.respondSafetyPage(SafetyStatusHtml.notFound(), HttpStatusCode.NotFound)
            }
        }

        post("/safety/{token}/report") {
            val token = call.parameters["token"].orEmpty()
            if (service.report(token)) {
                call.respondSafetyPage(SafetyStatusHtml.reported(), HttpStatusCode.OK)
            } else {
                call.respondSafetyPage(SafetyStatusHtml.notFound(), HttpStatusCode.NotFound)
            }
        }
    }
}

private suspend fun ApplicationCall.respondSafetyPage(
    html: String,
    status: HttpStatusCode,
) {
    response.header("Cache-Control", "no-store")
    response.header("X-Robots-Tag", "noindex, nofollow")
    // No scripts, no external resources; forms post back to this origin only.
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'",
    )
    respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}
