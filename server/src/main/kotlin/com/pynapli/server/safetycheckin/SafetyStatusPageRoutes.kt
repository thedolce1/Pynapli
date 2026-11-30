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
 * masked in request logs (`loggablePath`). The status shows only while the night is live; the stop
 * and report forms keep working until the link is purged. The forms are POST so a mail scanner that
 * prefetches links can't unsubscribe or report anyone.
 */
internal fun Application.configureSafetyStatusPageRoutes(service: SafetyStatusPageService) {
    routing {
        get("/safety/{token}") {
            val token = call.parameters["token"].orEmpty()
            when (val page = service.page(token)) {
                is SafetyPage.Live -> call.respondSafetyPage(SafetyStatusHtml.status(page.view, token), HttpStatusCode.OK)
                is SafetyPage.Ended -> call.respondSafetyPage(SafetyStatusHtml.ended(page.name, token), HttpStatusCode.OK)
                SafetyPage.NotFound -> call.respondSafetyPage(SafetyStatusHtml.notFound(), HttpStatusCode.NotFound)
            }
        }

        post("/safety/{token}/unsubscribe") {
            call.respondUnsubscribe(service, SafetyUnsubscribeScope.ThisPerson)
        }

        post("/safety/{token}/unsubscribe-all") {
            call.respondUnsubscribe(service, SafetyUnsubscribeScope.Everyone)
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

private suspend fun ApplicationCall.respondUnsubscribe(
    service: SafetyStatusPageService,
    scope: SafetyUnsubscribeScope,
) {
    val token = parameters["token"].orEmpty()
    if (service.unsubscribe(token, scope)) {
        respondSafetyPage(SafetyStatusHtml.unsubscribed(scope), HttpStatusCode.OK)
    } else {
        respondSafetyPage(SafetyStatusHtml.notFound(), HttpStatusCode.NotFound)
    }
}

/**
 * Every status-page response: never cached or indexed, no referrer, never framed, a strict CSP. The
 * global security-headers plugin also sends Referrer-Policy, X-Frame-Options and nosniff; these are
 * set here too so the page keeps them even where that plugin isn't installed.
 */
internal suspend fun ApplicationCall.respondSafetyPage(
    html: String,
    status: HttpStatusCode,
) {
    response.header("Cache-Control", "no-store")
    response.header("X-Robots-Tag", "noindex, nofollow")
    if (response.headers["Referrer-Policy"] == null) response.header("Referrer-Policy", "no-referrer")
    if (response.headers["X-Frame-Options"] == null) response.header("X-Frame-Options", "DENY")
    // No scripts, no external resources; forms post back to this origin only.
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'",
    )
    respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}
