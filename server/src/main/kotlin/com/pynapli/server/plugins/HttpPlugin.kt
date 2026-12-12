package com.pynapli.server.plugins

import com.pynapli.server.media.GCS_IF_GENERATION_MATCH_HEADER
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path

/**
 * CORS for browser clients (the web PWA). Native mobile clients are unaffected — CORS
 * only gates browser-originated requests. Origins are full `scheme://host[:port]`
 * strings from [com.pynapli.server.config.ServerConfig.corsAllowedOrigins]; anything
 * unparseable is ignored rather than widening access.
 */
fun Application.configureHTTP(allowedOrigins: List<String> = emptyList()) {
    install(CORS) {
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        // The shared client attaches this on attested requests; browsers need it allowlisted
        // for the CORS preflight or the whole request is rejected.
        allowHeader(APP_CHECK_HEADER)
        // SEC-5 (#25): the declared client platform (selects the App Check compatibility exemption).
        allowHeader(CLIENT_PLATFORM_HEADER)
        allowHeader(REQUEST_ID_HEADER)
        // SEC-3: the local/demo signed media PUT lists the GCS create-only marker in its upload
        // headers (the route ignores it), so a browser preflight to the local API must allow it.
        allowHeader(GCS_IF_GENERATION_MATCH_HEADER)
        exposeHeader(REQUEST_ID_HEADER)
        allowedOrigins.forEach { origin ->
            val scheme = origin.substringBefore("://", missingDelimiterValue = "")
            val host = origin.substringAfter("://", missingDelimiterValue = "")
            if (scheme.isNotEmpty() && host.isNotEmpty()) {
                allowHost(host, schemes = listOf(scheme))
            }
        }
    }
}

/**
 * Baseline security headers on every response. The API serves JSON only, so the browser may not
 * sniff types, frame it, or send referrers. HSTS is set outside local (local runs plain HTTP).
 *
 * SEC-6 (#63): responses are `Cache-Control: no-store`, so profiles, messages and short-lived signed
 * media URLs are not kept in a shared device's browser cache or by an intermediary. The one exception
 * is the local/demo media download (GET under [LOCAL_MEDIA_DOWNLOAD_PREFIX]): it serves image bytes
 * behind a short-lived signature and keeps its previous caching. Production media is served by GCS or
 * the CDN, never by these routes.
 */
fun Application.configureSecurityHeaders(environment: String) {
    val sendHsts = environment != "local"
    install(
        createApplicationPlugin("PynapliSecurityHeaders") {
            onCall { call ->
                call.response.headers.append("X-Content-Type-Options", "nosniff", safeOnly = false)
                call.response.headers.append("X-Frame-Options", "DENY", safeOnly = false)
                call.response.headers.append("Referrer-Policy", "no-referrer", safeOnly = false)
                val isLocalMediaDownload =
                    call.request.httpMethod == HttpMethod.Get && call.request.path().startsWith(LOCAL_MEDIA_DOWNLOAD_PREFIX)
                if (!isLocalMediaDownload) {
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
                    call.response.headers.append(HttpHeaders.Pragma, "no-cache", safeOnly = false)
                }
                if (sendHsts) {
                    call.response.headers.append("Strict-Transport-Security", "max-age=31536000; includeSubDomains", safeOnly = false)
                }
            }
        },
    )
}

/** The local/demo signed media download routes (MediaRoutes), the only responses left cacheable. */
internal const val LOCAL_MEDIA_DOWNLOAD_PREFIX = "/v1/media/uploads/local/"
