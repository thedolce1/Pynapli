package com.pynapli.server.config

import com.pynapli.server.admin.ADMIN_ROLE_OPERATOR
import com.pynapli.server.admin.ADMIN_ROLE_SENIOR
import com.pynapli.server.admin.AdminTotp
import io.lettuce.core.RedisURI
import io.lettuce.core.SslVerifyMode
import java.net.URI
import java.security.cert.CertificateFactory

data class ServerConfigIssue(
    val code: String,
    val message: String,
)

class ServerConfigException(
    val issues: List<ServerConfigIssue>,
) : IllegalStateException(
        "Invalid Pynapli server configuration: ${issues.joinToString { it.code }}",
    )

data class ServerStartupSummary(
    val environment: String,
    val port: Int,
    val mediaStorageProvider: String,
    // "dev_auto_approve", "manual" or "cloud_vision": which upload-complete scanner is wired.
    val mediaModeration: String,
    val notificationPushProvider: String,
    val appCheckEnforced: Boolean,
    // SEC-5 (#25): platforms allowed without an App Check token (logged at startup so it is never silent).
    val appCheckExemptPlatforms: Set<String>,
    val cloudSqlConfigured: Boolean,
    val redisConfigured: Boolean,
)

fun ServerConfig.validateForStartup() {
    val issues = startupValidationIssues()
    if (issues.isNotEmpty()) {
        throw ServerConfigException(issues)
    }
}

fun ServerConfig.startupSummary(): ServerStartupSummary =
    ServerStartupSummary(
        environment = environment,
        port = port,
        mediaStorageProvider = mediaStorageProvider,
        mediaModeration = if (mediaDevAutoApproveUploads) "dev_auto_approve" else mediaModerationProvider.lowercase(),
        notificationPushProvider = notificationPushProvider,
        appCheckEnforced = appCheckEnforced,
        appCheckExemptPlatforms = if (appCheckEnforced) appCheckExemptPlatforms else emptySet(),
        cloudSqlConfigured = !databaseCloudSqlInstance.isNullOrBlank(),
        redisConfigured = redisUrl.isNotBlank(),
    )

internal fun ServerConfig.startupValidationIssues(): List<ServerConfigIssue> =
    buildList {
        validateCommonSettings(this@startupValidationIssues)
        validateCorsOrigins(this@startupValidationIssues)
        validateProductionLikeSettings(this@startupValidationIssues)
        validateProductionOnlySettings(this@startupValidationIssues)
    }

private fun MutableList<ServerConfigIssue>.validateCommonSettings(config: ServerConfig) {
    // A typo ("prodution") would otherwise run as a non-production environment and skip every
    // production-only guard.
    require(
        condition = config.environment.trim().lowercase() in KNOWN_ENVIRONMENTS,
        code = "UNKNOWN_ENVIRONMENT",
        message = "PYNAPLI_ENV must be one of local, test, staging, prod or production.",
    )
    require(
        condition = config.port in 1..65_535,
        code = "INVALID_PORT",
        message = "PYNAPLI_SERVER_PORT/PORT must be between 1 and 65535.",
    )
    require(
        condition = config.mediaStorageProvider.lowercase() in MEDIA_STORAGE_PROVIDERS,
        code = "INVALID_MEDIA_STORAGE_PROVIDER",
        message = "PYNAPLI_MEDIA_STORAGE_PROVIDER must be local or gcs.",
    )
    require(
        condition = config.mediaModerationProvider.lowercase() in MEDIA_MODERATION_PROVIDERS,
        code = "INVALID_MEDIA_MODERATION_PROVIDER",
        message = "PYNAPLI_MEDIA_MODERATION_PROVIDER must be manual or cloud_vision.",
    )
    // A typo in a ceiling must fail startup, never fall back to a looser or stricter default.
    // VERY_LIKELY is refused: it would switch screening off for that category.
    // Violence stops at POSSIBLE: LIKELY is always the severe signal, so a LIKELY ceiling would be inert.
    require(
        condition =
            listOf(config.mediaModerationMaxAdult, config.mediaModerationMaxRacy)
                .all { it.trim().uppercase() in MEDIA_MODERATION_CEILINGS } &&
                config.mediaModerationMaxViolence.trim().uppercase() in MEDIA_MODERATION_CEILINGS - "LIKELY",
        code = "INVALID_MEDIA_MODERATION_THRESHOLD",
        message =
            "PYNAPLI_MEDIA_MODERATION_MAX_ADULT/_MAX_RACY must each be VERY_UNLIKELY, UNLIKELY, POSSIBLE or LIKELY; " +
                "PYNAPLI_MEDIA_MODERATION_MAX_VIOLENCE must be VERY_UNLIKELY, UNLIKELY or POSSIBLE.",
    )
    require(
        condition = config.mediaDeliveryProvider.lowercase() in MEDIA_DELIVERY_PROVIDERS,
        code = "INVALID_MEDIA_DELIVERY_PROVIDER",
        message = "PYNAPLI_MEDIA_DELIVERY_PROVIDER must be signed_gcs or cdn.",
    )
    require(
        condition = config.notificationPushProvider.lowercase() in NOTIFICATION_PUSH_PROVIDERS,
        code = "INVALID_NOTIFICATION_PUSH_PROVIDER",
        message = "PYNAPLI_NOTIFICATION_PUSH_PROVIDER must be local, firebase, or fcm.",
    )
    if (config.mediaDeliveryProvider.equals("cdn", ignoreCase = true)) {
        requireNonBlank(
            value = config.mediaCdnBaseUrl,
            code = "MEDIA_CDN_BASE_URL_REQUIRED",
            message = "CDN media delivery requires PYNAPLI_MEDIA_CDN_BASE_URL.",
        )
        requireNonBlank(
            value = config.mediaCdnSigningKeyName,
            code = "MEDIA_CDN_KEY_NAME_REQUIRED",
            message = "CDN media delivery requires PYNAPLI_MEDIA_CDN_SIGNING_KEY_NAME.",
        )
        requireNonBlank(
            value = config.mediaCdnSigningKeyBase64Url,
            code = "MEDIA_CDN_SIGNING_KEY_REQUIRED",
            message = "CDN media delivery requires PYNAPLI_MEDIA_CDN_SIGNING_KEY_BASE64URL.",
        )
    }
    if (config.playStoreRtdnEnabled) {
        require(
            condition =
                !config.playStoreRtdnWebhookToken.isNullOrBlank() ||
                    (
                        !config.playStoreRtdnOidcAudience.isNullOrBlank() &&
                            !config.playStoreRtdnOidcServiceAccountEmail.isNullOrBlank()
                    ),
            code = "PLAY_STORE_RTDN_AUTH_REQUIRED",
            message = "Play RTDN requires a webhook token or OIDC audience plus service-account email.",
        )
    }
}

/**
 * Browser origins allowed to call the API (the web PWA). CORS gates browser-originated requests
 * only — native mobile clients are unaffected — so an empty list is a legitimate configuration for
 * a mobile-only deployment and is deliberately NOT an error here.
 *
 * What is checked:
 *
 * - Parseability, in every environment. [com.pynapli.server.plugins.configureHTTP] splits each
 *   entry on "://" and silently ignores anything it cannot split, which is the right default (a
 *   malformed entry must never widen access) but means a scheme-less typo like "app.pynapli.com"
 *   disables the web app in production with no error logged anywhere. Fail at startup instead.
 * - No wildcards in production-like environments. `allowHost("*")` is not how Ktor expresses
 *   "any origin" (that is `anyHost()`), so a "*" entry does not do what whoever wrote it expected —
 *   either way it has no place in a production allowlist.
 * - https only in production-like environments, and no loopback hosts. A plaintext or localhost
 *   origin in a production allowlist is a misconfiguration, and admitting an http:// origin
 *   undercuts the transport guarantees the rest of this file enforces.
 */
private fun MutableList<ServerConfigIssue>.validateCorsOrigins(config: ServerConfig) {
    config.corsAllowedOrigins.forEach { origin ->
        require(
            condition = origin.isParsableCorsOrigin(),
            code = "CORS_ORIGIN_MALFORMED",
            message =
                "PYNAPLI_CORS_ALLOWED_ORIGINS entries must be scheme://host[:port] with no trailing " +
                    "path or slash; '$origin' would be silently ignored.",
        )
    }

    if (!config.isProductionLikeEnvironment()) return

    config.corsAllowedOrigins.forEach { origin ->
        require(
            condition = !origin.contains("*"),
            code = "CORS_ORIGIN_WILDCARD_FORBIDDEN",
            message = "Production-like CORS origins must be exact; '$origin' contains a wildcard.",
        )
        require(
            condition = origin.startsWith("https://", ignoreCase = true),
            code = "CORS_ORIGIN_MUST_BE_HTTPS",
            message = "Production-like CORS origins must use https; '$origin' does not.",
        )
        require(
            condition = !origin.isLoopbackCorsOrigin(),
            code = "CORS_ORIGIN_NOT_PRODUCTION_SAFE",
            message = "Production-like environments must not allow loopback CORS origins; '$origin' is local.",
        )
    }
}

private fun MutableList<ServerConfigIssue>.validateProductionLikeSettings(config: ServerConfig) {
    if (!config.isProductionLikeEnvironment()) return

    validateSocialSignIn(config)
    require(
        condition = !config.databaseUrl.isLocalPostgresUrl(),
        code = "DATABASE_URL_NOT_PRODUCTION_SAFE",
        message = "Production-like environments must not use the local Docker PostgreSQL URL.",
    )
    require(
        condition = config.databasePassword.isProductionSecretValue(),
        code = "DATABASE_PASSWORD_NOT_PRODUCTION_SAFE",
        message = "Production-like environments must set a non-default database password.",
    )
    require(
        condition = !config.redisUrl.isLocalRedisUrl(),
        code = "REDIS_URL_NOT_PRODUCTION_SAFE",
        message = "Production-like environments must not use the local Docker Redis URL.",
    )
    validateRedisTransport(config)
    require(
        condition = config.appCheckEnforced,
        code = "APP_CHECK_ENFORCEMENT_REQUIRED",
        message = "Production-like environments must enable Firebase App Check enforcement.",
    )
    require(
        condition = config.appCheckProjectNumber?.all(Char::isDigit) == true,
        code = "APP_CHECK_PROJECT_NUMBER_REQUIRED",
        message = "Production-like App Check enforcement requires the Firebase project number.",
    )
    // SEC-5 (#25): Android ships an App Check provider, so it is always enforced; only platforms without
    // one (iOS, web) may be exempted, and only by name.
    require(
        condition = config.appCheckExemptPlatforms.none { it == "android" || it == "*" },
        code = "APP_CHECK_ANDROID_EXEMPTION_FORBIDDEN",
        message = "Production-like environments must enforce App Check for Android; exempt only ios or web.",
    )
    require(
        condition = config.mediaStorageProvider.equals("gcs", ignoreCase = true),
        code = "GCS_MEDIA_STORAGE_REQUIRED",
        message = "Production-like environments must use GCS media storage.",
    )
    require(
        condition = config.mediaStorageBucket.isProductionBucketName(),
        code = "MEDIA_BUCKET_NOT_PRODUCTION_SAFE",
        message = "Production-like environments must set a real GCS media bucket.",
    )
    require(
        condition = !config.mediaDevAutoApproveUploads,
        code = "MEDIA_DEV_AUTO_APPROVE_FORBIDDEN",
        message = "Production-like environments must not auto-approve media uploads.",
    )
    if (config.mediaStorageProvider.equals("gcs", ignoreCase = true) ||
        config.mediaModerationProvider.equals("cloud_vision", ignoreCase = true)
    ) {
        require(
            condition = config.hasMediaSigningCredentials(),
            code = "MEDIA_SIGNING_CREDENTIALS_REQUIRED",
            message = "GCS media storage or Cloud Vision moderation requires signing credentials.",
        )
    }
    require(
        condition =
            config.notificationPushProvider.equals("firebase", ignoreCase = true) ||
                config.notificationPushProvider.equals("fcm", ignoreCase = true),
        code = "FIREBASE_PUSH_PROVIDER_REQUIRED",
        message = "Production-like environments must send pushes through Firebase/FCM.",
    )
    requireNonBlank(
        value = config.firebaseProjectId,
        code = "FIREBASE_PROJECT_ID_REQUIRED",
        message = "Production-like Firebase/FCM requires PYNAPLI_FIREBASE_PROJECT_ID.",
    )
    require(
        condition = config.adminApiToken.isStrongRuntimeSecret(),
        code = "ADMIN_API_TOKEN_REQUIRED",
        message = "Production-like admin routes require a strong PYNAPLI_ADMIN_API_TOKEN.",
    )
    validateAdminHardening(config)
    if (!config.ageVerificationProvider.isNullOrBlank()) {
        require(
            condition =
                config.ageVerificationCallbackSecret.isStrongRuntimeSecret() &&
                    config.ageVerificationCallbackSecret != config.adminApiToken,
            code = "AGE_VERIFICATION_CALLBACK_SECRET_REQUIRED",
            message =
                "An age-verification provider requires a strong PYNAPLI_AGE_VERIFICATION_CALLBACK_SECRET, " +
                    "different from the admin token.",
        )
    }
    if (config.playStoreRtdnEnabled) {
        // SEC-4 (#14, #59): a static RTDN token must be strong and its own secret.
        config.playStoreRtdnWebhookToken?.let { token ->
            require(
                condition = token.isStrongRuntimeSecret() && token != config.adminApiToken,
                code = "PLAY_STORE_RTDN_TOKEN_WEAK",
                message =
                    "Production-like Play RTDN needs a strong PYNAPLI_PLAY_STORE_RTDN_WEBHOOK_TOKEN (different from " +
                        "the admin token), or none (OIDC push).",
            )
        }
        // SEC-4 (#18): an OIDC audience without the expected push service account would accept any
        // Google-signed ID token minted for that audience.
        if (!config.playStoreRtdnOidcAudience.isNullOrBlank()) {
            requireNonBlank(
                value = config.playStoreRtdnOidcServiceAccountEmail,
                code = "PLAY_STORE_RTDN_OIDC_EMAIL_REQUIRED",
                message = "Production-like Play RTDN OIDC needs PYNAPLI_PLAY_STORE_RTDN_OIDC_SERVICE_ACCOUNT_EMAIL.",
            )
        }
    }
    require(
        condition = !config.devStorePurchasesEnabled,
        code = "DEV_STORE_PURCHASES_FORBIDDEN",
        message = "Production-like environments must not enable dev store purchases.",
    )
    require(
        condition = !config.devSignupShortcutsEnabled,
        code = "DEV_SIGNUP_SHORTCUTS_FORBIDDEN",
        message = "Production-like environments must not enable the dev sign-up shortcuts.",
    )
    require(
        condition =
            config.discoveryCursorSecret.isStrongRuntimeSecret() &&
                config.activityCursorSecret.isStrongRuntimeSecret() &&
                config.swipeDeckTokenSecret.isStrongRuntimeSecret(),
        code = "RUNTIME_CURSOR_SECRETS_REQUIRED",
        message = "Production-like cursor/deck secrets must be explicit, strong values.",
    )
    require(
        condition =
            setOf(
                config.discoveryCursorSecret,
                config.activityCursorSecret,
                config.swipeDeckTokenSecret,
            ).size == 3,
        code = "RUNTIME_CURSOR_SECRETS_MUST_DIFFER",
        message = "Discovery, Activity, and Swipe deck secrets must be different values.",
    )
    require(
        condition =
            config.contactBlockEmailKey.isStrongRuntimeSecret() &&
                config.contactBlockTargetKey.isStrongRuntimeSecret(),
        code = "CONTACT_BLOCK_KEYS_REQUIRED",
        message = "Production-like environments need explicit, strong PYNAPLI_CONTACT_BLOCK_EMAIL_KEY and PYNAPLI_CONTACT_BLOCK_TARGET_KEY values.",
    )
    require(
        condition =
            setOf(
                config.contactBlockEmailKey,
                config.contactBlockTargetKey,
                config.discoveryCursorSecret,
                config.activityCursorSecret,
                config.swipeDeckTokenSecret,
            ).size == 5,
        code = "CONTACT_BLOCK_KEYS_MUST_DIFFER",
        message = "The two contact block keys must differ from each other and from every cursor/deck secret.",
    )
    // K3 must differ from every other secret, including both contact block keys (which keeps those keys
    // distinct from K3 too: distinctness is symmetric, so one check covers both directions).
    require(
        condition =
            config.metInPersonTokenSecret.isStrongRuntimeSecret() &&
                config.metInPersonTokenSecret !in
                setOf(
                    config.discoveryCursorSecret,
                    config.activityCursorSecret,
                    config.swipeDeckTokenSecret,
                    config.contactBlockEmailKey,
                    config.contactBlockTargetKey,
                    config.adminApiToken,
                ),
        code = "MET_IN_PERSON_TOKEN_SECRET_REQUIRED",
        message = "Production-like environments need a strong, distinct PYNAPLI_MET_IN_PERSON_TOKEN_SECRET.",
    )
    // SEC-4 (#10): the Play account-binding key. Distinct from every other secret, so a leak of one
    // doesn't let anyone compute members' Play account ids.
    require(
        condition =
            config.playStoreAccountIdKey.isStrongRuntimeSecret() &&
                config.playStoreAccountIdKey !in
                setOf(
                    config.discoveryCursorSecret,
                    config.activityCursorSecret,
                    config.swipeDeckTokenSecret,
                    config.contactBlockEmailKey,
                    config.contactBlockTargetKey,
                    config.metInPersonTokenSecret,
                    config.adminApiToken,
                ),
        code = "PLAY_STORE_ACCOUNT_ID_KEY_REQUIRED",
        message = "Production-like environments need a strong, distinct PYNAPLI_PLAY_STORE_ACCOUNT_ID_KEY.",
    )
    // SEC-2: the profiling header is not a secret (any client can send it) and the response headers
    // leak internal counts and timings, so profiling is for local and load-test runs only.
    require(
        condition = !config.apiProfilingEnabled,
        code = "API_PROFILING_FORBIDDEN",
        message = "Production-like environments must not enable API profiling (PYNAPLI_API_PROFILING_ENABLED).",
    )
}

/**
 * SEC-6 (#57): Redis holds rate-limit counters, presence, sessions' revocation fan-out and sign-in
 * nonces, so anything else on the VPC must not be able to read or reset it. Staging/production need
 * TLS with peer verification (`rediss://`, never `verifyPeer=NONE`) and AUTH, with the password in
 * PYNAPLI_REDIS_PASSWORD (a secret) rather than in the URL (a plain env var and a workflow input).
 * A CA certificate, when given, must parse, or every connection would fail its handshake at runtime.
 */
private fun MutableList<ServerConfigIssue>.validateRedisTransport(config: ServerConfig) {
    val uri = runCatching { RedisURI.create(config.redisUrl) }.getOrNull()
    require(
        condition = uri != null && uri.isSsl && uri.verifyMode != SslVerifyMode.NONE,
        code = "REDIS_TLS_REQUIRED",
        message = "Production-like environments need PYNAPLI_REDIS_URL to be rediss:// with peer verification (not verifyPeer=NONE).",
    )
    require(
        condition = runCatching { URI(config.redisUrl).rawUserInfo }.getOrNull().isNullOrEmpty(),
        code = "REDIS_URL_CREDENTIALS_FORBIDDEN",
        message = "Keep the Redis password out of PYNAPLI_REDIS_URL; put it in PYNAPLI_REDIS_PASSWORD (a Secret Manager secret).",
    )
    require(
        condition = !config.redisPassword.isNullOrBlank(),
        code = "REDIS_AUTH_REQUIRED",
        message = "Production-like environments need Redis AUTH: set PYNAPLI_REDIS_PASSWORD (the Memorystore AUTH string).",
    )
    // SEC-6 review: Memorystore signs with a per-instance Google-managed CA the JVM trust store doesn't
    // hold, so without it every connection fails PKIX validation inside RedisCache's eager connect, a
    // boot crash with no config issue code. Required, never "fall back to the JVM trust store".
    requireNonBlank(
        value = config.redisTlsCaCertPem,
        code = "REDIS_TLS_CA_CERT_REQUIRED",
        message = "Production-like environments need PYNAPLI_REDIS_TLS_CA_CERT: the Memorystore server CA (PEM), from Secret Manager.",
    )
    config.redisTlsCaCertPem?.takeIf { it.isNotBlank() }?.let { pem ->
        require(
            condition = pem.isParsableX509Pem(),
            code = "REDIS_TLS_CA_CERT_INVALID",
            message = "PYNAPLI_REDIS_TLS_CA_CERT must be one or more PEM X.509 certificates.",
        )
    }
}

private fun String.isParsableX509Pem(): Boolean =
    runCatching {
        CertificateFactory.getInstance("X.509").generateCertificates(byteInputStream()).isNotEmpty()
    }.getOrDefault(false)

/**
 * SEC-2: the shared admin token alone must never be enough. Staging/production refuse to boot unless
 * step-up MFA is enforced, admin roles are configured (so X-Admin-Id must name a configured actor),
 * and every configured actor has a usable TOTP secret.
 */
private fun MutableList<ServerConfigIssue>.validateAdminHardening(config: ServerConfig) {
    require(
        condition = config.adminMfaEnforced,
        code = "ADMIN_MFA_ENFORCEMENT_REQUIRED",
        message = "Production-like environments must set PYNAPLI_ADMIN_MFA_ENFORCED=true.",
    )
    require(
        condition = config.adminRoles.isNotEmpty(),
        code = "ADMIN_ROLES_REQUIRED",
        message = "Production-like environments must configure PYNAPLI_ADMIN_ROLES (id:senior,id:operator).",
    )
    if (config.adminRoles.isNotEmpty()) {
        // Only the two known roles: a typo ("seniro", "admin") would boot and then refuse every
        // senior action with ADMIN_ROLE_REQUIRED. Names the actor ids, not the values.
        val actorsWithUnknownRole = config.adminRoles.filterValues { it != ADMIN_ROLE_SENIOR && it != ADMIN_ROLE_OPERATOR }.keys
        require(
            condition = actorsWithUnknownRole.isEmpty(),
            code = "ADMIN_ROLES_INVALID",
            message =
                "PYNAPLI_ADMIN_ROLES may only use the roles '$ADMIN_ROLE_SENIOR' and '$ADMIN_ROLE_OPERATOR'; " +
                    "unknown role for: ${actorsWithUnknownRole.sorted().joinToString()}.",
        )
        // Without a senior, every MFA-gated action (lock, ban, entitlement, age review...) is refused.
        require(
            condition = config.adminRoles.values.any { it == ADMIN_ROLE_SENIOR },
            code = "ADMIN_SENIOR_REQUIRED",
            message = "PYNAPLI_ADMIN_ROLES must name at least one '$ADMIN_ROLE_SENIOR' admin.",
        )
    }
    val actorsWithoutSecret = config.adminRoles.keys.filterNot { AdminTotp.isUsableSecret(config.adminMfaSecrets[it]) }
    require(
        condition = actorsWithoutSecret.isEmpty(),
        code = "ADMIN_MFA_SECRETS_REQUIRED",
        // Names the actors (not secrets) so the founder knows which TOTP secret to provision.
        message =
            "Every admin actor needs a base32 TOTP secret of at least 16 characters in PYNAPLI_ADMIN_MFA_SECRETS; " +
                "missing or unusable for: ${actorsWithoutSecret.sorted().joinToString()}.",
    )
}

private fun MutableList<ServerConfigIssue>.validateProductionOnlySettings(config: ServerConfig) {
    if (!config.isProductionEnvironment()) return

    require(
        condition = !config.playStoreSandboxEnabled,
        code = "PLAY_STORE_SANDBOX_FORBIDDEN",
        message = "Production must not enable sandbox Play Billing verification.",
    )
    // Manual moderation in production means every new member's photo waits for a person, so the
    // grid fills with photo-less tiles. It is allowed only with the explicit override.
    require(
        condition =
            !config.mediaModerationProvider.equals("manual", ignoreCase = true) ||
                config.mediaModerationManualInProductionAllowed,
        code = "MEDIA_MODERATION_MANUAL_FORBIDDEN",
        message =
            "Production must pre-screen photos: set PYNAPLI_MEDIA_MODERATION_PROVIDER=cloud_vision, or set " +
                "PYNAPLI_MEDIA_MODERATION_ALLOW_MANUAL_IN_PRODUCTION=true to run manual review on purpose.",
    )
}

/**
 * Continue with Google / Apple in staging/production: the provider endpoints are never overridden
 * (those overrides exist for tests and local fakes only), Apple is either fully configured or not at
 * all, and the key sealing Apple refresh tokens is explicit, strong and used for nothing else.
 */
private fun MutableList<ServerConfigIssue>.validateSocialSignIn(config: ServerConfig) {
    require(
        condition =
            listOf(config.googleJwksUrl, config.appleJwksUrl, config.appleTokenUrl, config.appleRevokeUrl).all { it.isNullOrBlank() },
        code = "SOCIAL_PROVIDER_ENDPOINT_OVERRIDE_FORBIDDEN",
        message = "PYNAPLI_GOOGLE_JWKS_URL / PYNAPLI_APPLE_JWKS_URL / PYNAPLI_APPLE_TOKEN_URL / PYNAPLI_APPLE_REVOKE_URL are for tests only.",
    )
    if (!config.socialSignInEnabled) return
    val appleParts = listOf(config.appleTeamId, config.appleKeyId, config.applePrivateKeyPem)
    require(
        condition = config.appleClientIds.isEmpty() || appleParts.none { it.isNullOrBlank() },
        code = "APPLE_SIGN_IN_INCOMPLETE",
        message = "Sign in with Apple needs PYNAPLI_APPLE_TEAM_ID, PYNAPLI_APPLE_KEY_ID and PYNAPLI_APPLE_PRIVATE_KEY (deletion must revoke Apple tokens).",
    )
    require(
        condition =
            config.socialTokenKey.isStrongRuntimeSecret() &&
                config.socialTokenKey !in
                setOf(
                    config.contactBlockEmailKey,
                    config.contactBlockTargetKey,
                    config.discoveryCursorSecret,
                    config.activityCursorSecret,
                    config.swipeDeckTokenSecret,
                ),
        code = "SOCIAL_TOKEN_KEY_REQUIRED",
        message = "Social sign-in in production-like environments needs an explicit, strong PYNAPLI_SOCIAL_TOKEN_KEY that differs from every other secret.",
    )
}

private fun MutableList<ServerConfigIssue>.require(
    condition: Boolean,
    code: String,
    message: String,
) {
    if (!condition) add(ServerConfigIssue(code, message))
}

private fun MutableList<ServerConfigIssue>.requireNonBlank(
    value: String?,
    code: String,
    message: String,
) {
    require(!value.isNullOrBlank(), code, message)
}

internal fun ServerConfig.isProductionLikeEnvironment(): Boolean = environment.trim().lowercase() in PRODUCTION_LIKE_ENVIRONMENTS

private fun ServerConfig.isProductionEnvironment(): Boolean = environment.trim().lowercase() in PRODUCTION_ENVIRONMENTS

private fun String.isLocalPostgresUrl(): Boolean {
    val normalized = lowercase()
    return normalized == "jdbc:postgresql://localhost:5432/pynapli_dev" ||
        normalized == "jdbc:postgresql://127.0.0.1:5432/pynapli_dev" ||
        normalized == "jdbc:postgresql://host.docker.internal:5432/pynapli_dev" ||
        normalized.contains("localhost") ||
        normalized.contains("127.0.0.1") ||
        normalized.contains("host.docker.internal") ||
        normalized.contains("pynapli_dev") ||
        normalized.contains("pynapli_test")
}

private fun String.isLocalRedisUrl(): Boolean {
    val normalized = lowercase()
    return normalized == "redis://localhost:6379" ||
        normalized == "redis://127.0.0.1:6379" ||
        normalized == "redis://host.docker.internal:6379" ||
        normalized.contains("localhost") ||
        normalized.contains("127.0.0.1") ||
        normalized.contains("host.docker.internal")
}

// Mirrors the scheme/host split in configureHTTP deliberately: this check is only meaningful if it
// agrees with what the plugin actually does with the value. Also rejects a trailing path or slash,
// which would be passed to allowHost() as part of the host and never match a real Origin header.
private fun String.isParsableCorsOrigin(): Boolean {
    val scheme = substringBefore("://", missingDelimiterValue = "")
    val host = substringAfter("://", missingDelimiterValue = "")
    return scheme.isNotEmpty() && host.isNotEmpty() && !host.contains("/")
}

private fun String.isLoopbackCorsOrigin(): Boolean {
    val normalized = lowercase()
    return normalized.contains("localhost") ||
        normalized.contains("127.0.0.1") ||
        normalized.contains("[::1]") ||
        normalized.contains("host.docker.internal")
}

private fun String.isProductionSecretValue(): Boolean = isStrongRuntimeSecret() && this != LOCAL_DATABASE_PASSWORD

private fun String?.isStrongRuntimeSecret(): Boolean =
    !isNullOrBlank() &&
        length >= MINIMUM_RUNTIME_SECRET_LENGTH &&
        !contains("local-dev", ignoreCase = true) &&
        !contains("test-", ignoreCase = true) &&
        !contains("dev_", ignoreCase = true) &&
        !contains("replace-with", ignoreCase = true)

private fun String.isProductionBucketName(): Boolean =
    isNotBlank() &&
        this != LOCAL_MEDIA_BUCKET &&
        !contains("local", ignoreCase = true) &&
        !contains("dev", ignoreCase = true)

private fun ServerConfig.hasMediaSigningCredentials(): Boolean =
    !mediaGcsSigningServiceAccountJson.isNullOrBlank() ||
        !mediaGcsSigningServiceAccountPath.isNullOrBlank() ||
        !firebaseServiceAccountJson.isNullOrBlank() ||
        !firebaseServiceAccountPath.isNullOrBlank()

private const val LOCAL_DATABASE_PASSWORD = "pynapli_dev_password"
private const val LOCAL_MEDIA_BUCKET = "pynapli-local-media"
private const val MINIMUM_RUNTIME_SECRET_LENGTH = 32

private val PRODUCTION_LIKE_ENVIRONMENTS = setOf("staging", "prod", "production")
private val PRODUCTION_ENVIRONMENTS = setOf("prod", "production")
private val KNOWN_ENVIRONMENTS = setOf("local", "test") + PRODUCTION_LIKE_ENVIRONMENTS
private val MEDIA_STORAGE_PROVIDERS = setOf("local", "gcs")
private val MEDIA_MODERATION_PROVIDERS = setOf("manual", "cloud_vision")

// Mirrors SafeSearchPolicy.CONFIGURABLE_CEILINGS (config must not depend on the media package).
private val MEDIA_MODERATION_CEILINGS = setOf("VERY_UNLIKELY", "UNLIKELY", "POSSIBLE", "LIKELY")
private val MEDIA_DELIVERY_PROVIDERS = setOf("signed_gcs", "cdn")
private val NOTIFICATION_PUSH_PROVIDERS = setOf("local", "firebase", "fcm")
