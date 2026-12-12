package com.pynapli.server.subscriptions

import com.google.auth.oauth2.TokenVerifier
import com.pynapli.server.admin.AdminMfaGuard
import com.pynapli.server.admin.requireAdminMfa
import com.pynapli.server.admin.requireSeniorAdmin
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import com.pynapli.server.auth.bearerTokenOrNull
import com.pynapli.server.auth.isDirectLoopbackRequest
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.moderation.isConfiguredAdminActor
import com.pynapli.shared.network.dto.SubmitDevStorePurchaseRequestDto
import com.pynapli.shared.network.dto.SubmitPlayStoreSubscriptionPurchaseRequestDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private val rtdnJson = Json { ignoreUnknownKeys = true }

private val devPurchaseLogger = org.slf4j.LoggerFactory.getLogger("com.pynapli.server.subscriptions.DevStorePurchases")

internal const val PLAY_STORE_RTDN_TOKEN_HEADER = "X-Pynapli-Webhook-Token"

fun Application.configureSubscriptionRoutes(
    config: ServerConfig,
    authService: AuthService,
    subscriptionService: SubscriptionService,
) {
    routing {
        get("/v1/subscriptions/entitlement") {
            val user = call.authenticatedUser(authService)
            call.respond(subscriptionService.getEntitlement(user.id))
        }

        get("/v1/subscriptions/inventory") {
            val user = call.authenticatedUser(authService)
            call.respond(subscriptionService.getInventory(user.id))
        }

        post("/v1/subscriptions/play-store/purchases") {
            val user = call.authenticatedUser(authService)
            val request = call.receive<SubmitPlayStoreSubscriptionPurchaseRequestDto>()
            call.respond(subscriptionService.recordPlayStoreSubscriptionPurchase(user.id, request))
        }

        post("/v1/store/play-store/purchases/one-time") {
            val user = call.authenticatedUser(authService)
            val request = call.receive<com.pynapli.shared.network.dto.SubmitPlayStoreProductPurchaseRequestDto>()
            call.respond(subscriptionService.recordPlayStoreProductPurchase(user.id, request))
        }

        // SEC-4 (#4, #12, #19): off by default even locally, and served only to a direct loopback
        // request (no tunnel or proxy header), like the dev sign-up shortcuts. The order is the flag
        // (403 DEV_STORE_PURCHASES_DISABLED), then loopback (404), then auth, so
        // scripts/start-demo-tunnel.ps1 can tell on from off without credentials.
        post("/v1/subscriptions/dev/purchases") {
            if (!config.devStorePurchasesEnabled) throw SubscriptionException("DEV_STORE_PURCHASES_DISABLED")
            if (!call.isDirectLoopbackRequest()) {
                // Header names only: never the peer address.
                devPurchaseLogger.info(
                    "Dev Store purchase refused: not a direct loopback request (headers={})",
                    call.request.headers
                        .names()
                        .sorted(),
                )
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            val user = call.authenticatedUser(authService)
            val request = call.receive<SubmitDevStorePurchaseRequestDto>()
            call.respond(subscriptionService.recordDevStorePurchase(user.id, request))
        }

        post("/v1/boosts") {
            val user = call.authenticatedUser(authService)
            call.respond(subscriptionService.activateBoost(user.id))
        }
    }
}

fun Application.configureSubscriptionAdminRoutes(
    config: ServerConfig,
    subscriptionService: SubscriptionService,
    adminMfaGuard: AdminMfaGuard,
) {
    val adminApiToken = config.adminApiToken ?: return

    routing {
        // SEC-2 gate order on every route here: token and configured actor, senior role, reason, path
        // and body, then the one-time MFA code last, right before the service call, so a refused or
        // malformed request never spends it.
        // Who pays for an adult app is a person lookup, so it takes the support view's gate: a senior
        // admin, a reason, a step-up MFA code, an audit row and the per-IP person-lookup limit.
        get("/v1/admin/subscriptions/users/{userId}/entitlements") {
            val actorId = call.requireSubscriptionAdminActor(adminApiToken, config)
            requireSeniorAdmin(config, actorId)
            val reason = call.requiredSubscriptionAdminReason()
            val userId = call.parameters["userId"] ?: throw SubscriptionException("INVALID_ENTITLEMENT_USER")
            val limit = call.request.queryParameters["limit"]
            subscriptionService.validateEntitlementListing(userIdText = userId, actorId = actorId, reason = reason)
            call.requireAdminMfa(adminMfaGuard, actorId)
            call.respond(
                AdminEntitlementListDto(
                    entitlements =
                        subscriptionService
                            .listStoredEntitlementsForUser(
                                userIdText = userId,
                                limitText = limit,
                                actorId = actorId,
                                reason = reason,
                            ).map { it.toDto() },
                ),
            )
        }

        post("/v1/admin/subscriptions/entitlements") {
            val actorId = call.requireSubscriptionAdminActor(adminApiToken, config)
            requireSeniorAdmin(config, actorId)
            val reason = call.requiredSubscriptionAdminReason()
            val request = call.receive<AdminEntitlementGrantRequestDto>()
            subscriptionService.validateStoredEntitlementGrant(
                userIdText = request.userId,
                tierText = request.tier,
                sourceText = request.source,
                startsAtText = request.startsAt,
                endsAtText = request.endsAt,
                actorId = actorId,
                reason = reason,
            )
            call.requireAdminMfa(adminMfaGuard, actorId)
            call.respond(
                subscriptionService
                    .grantStoredEntitlement(
                        userIdText = request.userId,
                        tierText = request.tier,
                        sourceText = request.source,
                        startsAtText = request.startsAt,
                        endsAtText = request.endsAt,
                        actorId = actorId,
                        reason = reason,
                    ).toDto(),
            )
        }

        post("/v1/admin/subscriptions/entitlements/{entitlementId}/revoke") {
            val actorId = call.requireSubscriptionAdminActor(adminApiToken, config)
            requireSeniorAdmin(config, actorId)
            val reason = call.requiredSubscriptionAdminReason()
            val entitlementId = call.parameters["entitlementId"] ?: throw SubscriptionException("ENTITLEMENT_NOT_FOUND")
            subscriptionService.validateStoredEntitlementRevoke(entitlementIdText = entitlementId, actorId = actorId, reason = reason)
            call.requireAdminMfa(adminMfaGuard, actorId)
            call.respond(
                subscriptionService
                    .revokeStoredEntitlement(
                        entitlementIdText = entitlementId,
                        actorId = actorId,
                        reason = reason,
                    ).toDto(),
            )
        }

        // SEC-2: each manual sync makes up to `limit` Google Play Developer API calls (shared quota
        // with purchase verification and RTDN), so it takes the senior + reason + MFA gate, a per-IP
        // limit (RequestRateLimitPlugin) and an audit row naming who ran it and why.
        post("/v1/admin/subscriptions/play-store/sync") {
            val actorId = call.requireSubscriptionAdminActor(adminApiToken, config)
            requireSeniorAdmin(config, actorId)
            val reason = call.requiredSubscriptionAdminReason()
            val limit =
                call.request.queryParameters["limit"]
                    ?.toIntOrNull()
                    ?.coerceIn(1, 500)
                    ?: config.playStoreSubscriptionSyncBatchSize
            subscriptionService.validateAdminPlayStoreSync(actorId = actorId, reason = reason)
            call.requireAdminMfa(adminMfaGuard, actorId)
            call.respond(subscriptionService.syncDuePlayStoreSubscriptionsForAdmin(limit, actorId, reason).toDto())
        }
    }
}

fun Application.configurePlayStoreRtdnRoutes(
    config: ServerConfig,
    subscriptionService: SubscriptionService,
) {
    if (!config.playStoreRtdnEnabled) return
    if (config.playStoreRtdnWebhookToken == null && config.playStoreRtdnOidcAudience == null) {
        throw IllegalStateException(
            "Play Store RTDN requires PYNAPLI_PLAY_STORE_RTDN_WEBHOOK_TOKEN or PYNAPLI_PLAY_STORE_RTDN_OIDC_AUDIENCE.",
        )
    }

    routing {
        post("/v1/webhooks/play-store/rtdn") {
            call.requirePlayStoreRtdnAuth(config)
            val request = call.receive<PubSubPushRequestDto>()
            call.respond(
                subscriptionService
                    .handlePlayStoreRealTimeDeveloperNotification(request.toPlayStoreRtdnEnvelope(rtdnJson))
                    .toDto(),
            )
        }
    }
}

private fun ApplicationCall.requireSubscriptionAdminActor(
    expectedToken: String,
    config: ServerConfig,
): String {
    val suppliedToken =
        request.headers["X-Admin-Token"]
            ?: bearerTokenOrNull()
            ?: throw SubscriptionException("ADMIN_UNAUTHENTICATED")

    if (!MessageDigest.isEqual(
            expectedToken.toByteArray(StandardCharsets.UTF_8),
            suppliedToken.toByteArray(StandardCharsets.UTF_8),
        )
    ) {
        throw SubscriptionException("ADMIN_FORBIDDEN")
    }

    val actorId =
        request.headers["X-Admin-Id"]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw SubscriptionException("INVALID_ADMIN_ACTOR")
    // SEC-2: with roles configured, only a configured actor may act (see requireAdminActor).
    if (!config.isConfiguredAdminActor(actorId)) throw SubscriptionException("ADMIN_FORBIDDEN")
    return actorId
}

private fun ApplicationCall.requiredSubscriptionAdminReason(): String =
    request.headers["X-Admin-Reason"]
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: throw SubscriptionException("ADMIN_REASON_REQUIRED")

/**
 * SEC-4 (#14, #59, #18): the static token is read from the `X-Pynapli-Webhook-Token` header only, never
 * from the query string (platform request logs and the Pub/Sub subscription config record full URLs).
 * Pub/Sub push can't send custom headers, so production uses the OIDC path: a Google-signed ID token
 * whose audience AND service-account email both match. With an audience but no email configured the
 * OIDC path refuses (any GCP service account can mint a Google ID token for any audience).
 */
private fun ApplicationCall.requirePlayStoreRtdnAuth(config: ServerConfig) {
    val configuredToken = config.playStoreRtdnWebhookToken
    val suppliedStaticToken = request.headers[PLAY_STORE_RTDN_TOKEN_HEADER]
    if (
        configuredToken != null &&
        suppliedStaticToken != null &&
        MessageDigest.isEqual(
            configuredToken.toByteArray(StandardCharsets.UTF_8),
            suppliedStaticToken.toByteArray(StandardCharsets.UTF_8),
        )
    ) {
        return
    }

    val audience = config.playStoreRtdnOidcAudience ?: throw SubscriptionException("RTDN_UNAUTHENTICATED")
    val bearerToken =
        bearerTokenOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: throw SubscriptionException("RTDN_UNAUTHENTICATED")

    val payload =
        runCatching {
            TokenVerifier
                .newBuilder()
                .setIssuer("https://accounts.google.com")
                .setAudience(audience)
                .build()
                .verify(bearerToken)
                .payload
        }.getOrElse {
            throw SubscriptionException("RTDN_FORBIDDEN")
        }

    val expectedEmail = config.playStoreRtdnOidcServiceAccountEmail ?: throw SubscriptionException("RTDN_FORBIDDEN")
    val actualEmail = payload["email"]?.toString()
    val emailVerified = payload["email_verified"] as? Boolean ?: false
    if (actualEmail != expectedEmail || !emailVerified) {
        throw SubscriptionException("RTDN_FORBIDDEN")
    }
}

@Serializable
data class PlayStoreSubscriptionSyncSummaryDto(
    val scanned: Int,
    val verified: Int,
    val active: Int,
    val grace: Int,
    val pending: Int,
    val expired: Int,
    val revoked: Int,
    val invalid: Int,
    val unavailable: Int,
)

@Serializable
data class PlayStoreRtdnProcessingResultDto(
    val status: String,
    val eventType: String,
    val messageId: String,
    val purchaseToken: String? = null,
    val productId: String? = null,
    val subscriptionStatus: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class AdminEntitlementGrantRequestDto(
    val userId: String,
    val tier: String? = null,
    val source: String? = null,
    val startsAt: String? = null,
    val endsAt: String? = null,
)

@Serializable
data class AdminEntitlementListDto(
    val entitlements: List<AdminEntitlementDto>,
)

@Serializable
data class AdminEntitlementDto(
    val entitlementId: String,
    val userId: String,
    val tier: String,
    val source: String,
    val sourceId: String? = null,
    val startsAt: String,
    val endsAt: String? = null,
    val status: String,
)

private fun PlayStoreSubscriptionSyncSummary.toDto(): PlayStoreSubscriptionSyncSummaryDto =
    PlayStoreSubscriptionSyncSummaryDto(
        scanned = scanned,
        verified = verified,
        active = active,
        grace = grace,
        pending = pending,
        expired = expired,
        revoked = revoked,
        invalid = invalid,
        unavailable = unavailable,
    )

private fun PlayStoreRtdnProcessingResult.toDto(): PlayStoreRtdnProcessingResultDto =
    PlayStoreRtdnProcessingResultDto(
        status = status,
        eventType = eventType,
        messageId = messageId,
        purchaseToken = purchaseToken,
        productId = productId,
        subscriptionStatus = subscriptionStatus,
        errorCode = errorCode,
    )

private fun StoredEntitlementRecord.toDto(): AdminEntitlementDto =
    AdminEntitlementDto(
        entitlementId = entitlementId.toString(),
        userId = userId.toString(),
        tier = tier,
        source = source,
        sourceId = sourceId?.toString(),
        startsAt = startsAt.toString(),
        endsAt = endsAt?.toString(),
        status = status,
    )
