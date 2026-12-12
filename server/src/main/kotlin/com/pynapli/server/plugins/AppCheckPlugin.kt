package com.pynapli.server.plugins

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.safety.AppCheckException
import com.pynapli.server.safety.AppCheckVerifier
import com.pynapli.server.safety.DisabledAppCheckVerifier
import com.pynapli.server.safety.FirebaseAppCheckVerifier
import com.pynapli.server.safety.HeaderPresenceAppCheckVerifier
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path

const val APP_CHECK_HEADER = "X-Firebase-AppCheck"

/**
 * SEC-5 (#25): the client's declared platform ("android", "ios", "web", "desktop"), sent by the shared
 * Ktor client. Client-declared: it only selects the compatibility exemption below, never grants anything.
 */
const val CLIENT_PLATFORM_HEADER = "X-Pynapli-Platform"

private val MUTATING_METHODS = setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)

// Requests that do not originate from an app instance and so cannot carry an App Check token:
// process health checks, the Google Pub/Sub Play RTDN webhook, and the identity-provider age
// callback. Matched by exact path or as a path-segment prefix.
private val EXEMPT_PATH_PREFIXES = listOf("/health", "/v1/webhooks", "/v1/verification/callback")

/**
 * The App Check boundary applies to state-changing requests (POST/PUT/PATCH/DELETE) except those
 * from non-app origins. Pure so the contract is unit-testable without a running pipeline.
 */
internal fun appCheckRequired(
    method: HttpMethod,
    path: String,
): Boolean {
    if (method !in MUTATING_METHODS) return false
    if (EXEMPT_PATH_PREFIXES.any { path == it || path.startsWith("$it/") }) return false
    return true
}

/**
 * SEC-5 (#25): whether a request that must pass App Check does. A token, when sent, is always verified
 * (a bad token never falls back to the exemption). Without one, only a declared platform in
 * [exemptPlatforms] passes (iOS and web until their providers ship); an absent or unknown platform, and
 * Android, are refused.
 */
internal suspend fun appCheckPasses(
    token: String?,
    declaredPlatform: String?,
    exemptPlatforms: Set<String>,
    verifier: AppCheckVerifier,
): Boolean {
    if (!token.isNullOrBlank()) return verifier.verify(token)
    val platform = declaredPlatform?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return platform != "android" && platform in exemptPlatforms
}

private class AppCheckPluginConfig {
    var verifier: AppCheckVerifier = DisabledAppCheckVerifier
    var exemptPlatforms: Set<String> = emptySet()
}

private val AppCheckEnforcement =
    createApplicationPlugin(name = "AppCheckEnforcement", createConfiguration = ::AppCheckPluginConfig) {
        val verifier = pluginConfig.verifier
        val exemptPlatforms = pluginConfig.exemptPlatforms
        onCall { call ->
            val request = call.request
            if (appCheckRequired(request.httpMethod, request.path()) &&
                !appCheckPasses(request.header(APP_CHECK_HEADER), request.header(CLIENT_PLATFORM_HEADER), exemptPlatforms, verifier)
            ) {
                throw AppCheckException("APP_CHECK_REQUIRED")
            }
        }
    }

/** Installs the App Check boundary only when enforced; a no-op in local/dev/test otherwise. */
fun Application.configureAppCheck(
    enforced: Boolean,
    verifier: AppCheckVerifier,
    // SEC-5 (#25): ServerConfig.appCheckExemptPlatforms. Empty: every platform needs a token.
    exemptPlatforms: Set<String> = emptySet(),
) {
    if (!enforced) return
    install(AppCheckEnforcement) {
        this.verifier = verifier
        this.exemptPlatforms = exemptPlatforms
    }
}

/**
 * Picks the verifier for the current config:
 *  - enforcement off                    -> accept all (local/dev/test);
 *  - enforced + project number set      -> cryptographic App Check JWT verification;
 *  - enforced + no project number       -> header-presence only (staged rollout before the project
 *                                          number / Android App Check client are in place).
 */
fun selectAppCheckVerifier(config: ServerConfig): AppCheckVerifier =
    when {
        !config.appCheckEnforced -> DisabledAppCheckVerifier
        config.appCheckProjectNumber != null -> FirebaseAppCheckVerifier.forProject(config.appCheckProjectNumber)
        else -> HeaderPresenceAppCheckVerifier
    }
