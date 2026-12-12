package com.pynapli.server.subscriptions

import com.google.auth.oauth2.GoogleCredentials
import com.pynapli.server.config.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

interface PlayStorePurchaseVerifier {
    /**
     * SEC-4 (#10): true when a verified purchase carries Google's `obfuscatedExternalAccountId` (or its
     * absence means the app never set one). Only the local sandbox, which never talks to Google, says
     * false; its purchases skip the account binding.
     */
    val reportsAccountIdentifiers: Boolean
        get() = true

    suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult

    suspend fun verifySubscriptionPurchaseByToken(
        packageName: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable

    /** A one-time product (Boost, Pineapple Likes, Intro Notes); unavailable unless implemented. */
    suspend fun verifyProductPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStoreProductVerificationResult = PlayStoreProductVerificationResult.VerificationUnavailable

    /**
     * SEC-4 (#14, #18): asks Google's Voided Purchases API whether [purchaseToken] (and [orderId], when
     * given: subscription renewals share a token) was voided, before a voided-purchase RTDN is acted on.
     * Unavailable unless implemented, so an unverifiable notification is retried, never trusted.
     */
    suspend fun findVoidedPurchase(
        packageName: String,
        purchaseToken: String,
        orderId: String?,
        voidedSince: Instant,
    ): PlayStoreVoidedPurchaseLookup = PlayStoreVoidedPurchaseLookup.Unavailable
}

sealed interface PlayStoreVoidedPurchaseLookup {
    data class Voided(
        val orderId: String?,
    ) : PlayStoreVoidedPurchaseLookup

    /** Google has no void for this token (and order) in the window: the notification is not trusted. */
    data object NotVoided : PlayStoreVoidedPurchaseLookup

    data object Unavailable : PlayStoreVoidedPurchaseLookup
}

data object DisabledPlayStorePurchaseVerifier : PlayStorePurchaseVerifier {
    override suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable

    override suspend fun verifySubscriptionPurchaseByToken(
        packageName: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable
}

sealed interface PlayStorePurchaseVerificationResult {
    data class Verified(
        val purchase: VerifiedPlayStoreSubscriptionPurchase,
    ) : PlayStorePurchaseVerificationResult

    data class Invalid(
        val code: String,
    ) : PlayStorePurchaseVerificationResult

    data object VerificationUnavailable : PlayStorePurchaseVerificationResult
}

data class VerifiedPlayStoreSubscriptionPurchase(
    val productId: String,
    val purchaseToken: String,
    val latestOrderId: String?,
    val subscriptionState: String,
    val acknowledgementState: String?,
    val currentPeriodStart: Instant,
    val currentPeriodEnd: Instant,
    // SEC-4 (#10): externalAccountIdentifiers.obfuscatedExternalAccountId, set by the app at launch.
    val obfuscatedExternalAccountId: String? = null,
)

class GooglePlayStorePurchaseVerifier private constructor(
    private val developerApiBaseUrl: String,
    private val credentials: GoogleCredentials,
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
) : PlayStorePurchaseVerifier {
    private val logger = LoggerFactory.getLogger(GooglePlayStorePurchaseVerifier::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult =
        withContext(Dispatchers.IO) {
            verifySubscriptionPurchaseInternal(
                packageName = packageName,
                expectedProductId = productId,
                purchaseToken = purchaseToken,
            )
        }

    override suspend fun verifySubscriptionPurchaseByToken(
        packageName: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult =
        withContext(Dispatchers.IO) {
            verifySubscriptionPurchaseInternal(
                packageName = packageName,
                expectedProductId = null,
                purchaseToken = purchaseToken,
            )
        }

    override suspend fun verifyProductPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStoreProductVerificationResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val response =
                    sendAuthorized(
                        HttpRequest
                            .newBuilder()
                            .uri(
                                URI.create(
                                    "$developerApiBaseUrl/androidpublisher/v3/applications/${packageName.pathSegment()}" +
                                        "/purchases/products/${productId.pathSegment()}/tokens/${purchaseToken.pathSegment()}",
                                ),
                            ).GET(),
                    )
                when (response.statusCode()) {
                    in 200..299 -> {
                        val root = json.parseToJsonElement(response.body()).jsonObject
                        // purchaseState: 0 purchased, 1 canceled, 2 pending.
                        when (root.stringOrNull("purchaseState")?.toIntOrNull() ?: 0) {
                            0 ->
                                PlayStoreProductVerificationResult.Verified(
                                    orderId = root.stringOrNull("orderId"),
                                    obfuscatedExternalAccountId = root.stringOrNull("obfuscatedExternalAccountId"),
                                )
                            2 -> PlayStoreProductVerificationResult.Pending
                            else -> PlayStoreProductVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")
                        }
                    }
                    400, 404 -> PlayStoreProductVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")
                    else -> {
                        logger.warn("Google Play product verification was unavailable: status={}", response.statusCode())
                        PlayStoreProductVerificationResult.VerificationUnavailable
                    }
                }
            }.getOrElse { error ->
                logger.warn("Google Play product verification failed.", error)
                PlayStoreProductVerificationResult.VerificationUnavailable
            }
        }

    override suspend fun findVoidedPurchase(
        packageName: String,
        purchaseToken: String,
        orderId: String?,
        voidedSince: Instant,
    ): PlayStoreVoidedPurchaseLookup =
        withContext(Dispatchers.IO) {
            runCatching {
                // The API only keeps 30 days and refuses an older startTime; type=1 includes
                // subscriptions. Flat maxResults/token, as in Google's guide and sample request.
                val oldestAllowed = Instant.now().minus(Duration.ofDays(30)).plus(Duration.ofMinutes(5))
                val startTime = maxOf(voidedSince, oldestAllowed).toEpochMilli()
                var pageToken: String? = null
                repeat(VOIDED_PURCHASES_MAX_PAGES) {
                    val query =
                        buildString {
                            append("type=1&maxResults=$VOIDED_PURCHASES_PAGE_SIZE")
                            if (pageToken == null) {
                                append("&startTime=$startTime")
                            } else {
                                append("&token=${pageToken!!.pathSegment()}")
                            }
                        }
                    val response =
                        sendAuthorized(
                            HttpRequest
                                .newBuilder()
                                .uri(
                                    URI.create(
                                        "$developerApiBaseUrl/androidpublisher/v3/applications/${packageName.pathSegment()}" +
                                            "/purchases/voidedpurchases?$query",
                                    ),
                                ).GET(),
                        )
                    if (response.statusCode() !in 200..299) {
                        if (response.statusCode() == 401 || response.statusCode() == 403) {
                            // Not transient: every refund RTDN retries until Pub/Sub drops it. The Play
                            // service account needs the Play Console permission "View financial data,
                            // orders, and cancellation survey responses" (MONETIZATION_SPEC, ops).
                            logger.error(
                                "Google Play voided purchases lookup refused: service account lacks voided-purchases permission " +
                                    "(View financial data in Play Console); refunds are not applied. status={}",
                                response.statusCode(),
                            )
                        } else {
                            logger.warn("Google Play voided purchases lookup was unavailable: status={}", response.statusCode())
                        }
                        return@runCatching PlayStoreVoidedPurchaseLookup.Unavailable
                    }
                    val root = json.parseToJsonElement(response.body()).jsonObject
                    val match =
                        (root["voidedPurchases"] as? JsonArray)
                            ?.mapNotNull { it as? JsonObject }
                            ?.firstOrNull { entry ->
                                entry.stringOrNull("purchaseToken") == purchaseToken &&
                                    (orderId.isNullOrBlank() || entry.stringOrNull("orderId") == orderId)
                            }
                    if (match != null) return@runCatching PlayStoreVoidedPurchaseLookup.Voided(match.stringOrNull("orderId"))
                    pageToken = (root["tokenPagination"] as? JsonObject)?.stringOrNull("nextPageToken")?.takeIf { it.isNotBlank() }
                    if (pageToken == null) return@runCatching PlayStoreVoidedPurchaseLookup.NotVoided
                }
                // More pages than we read: say unavailable (retry) rather than "not voided".
                logger.warn("Google Play voided purchases lookup stopped after {} pages", VOIDED_PURCHASES_MAX_PAGES)
                PlayStoreVoidedPurchaseLookup.Unavailable
            }.getOrElse { error ->
                logger.warn("Google Play voided purchases lookup failed.", error)
                PlayStoreVoidedPurchaseLookup.Unavailable
            }
        }

    private fun verifySubscriptionPurchaseInternal(
        packageName: String,
        expectedProductId: String?,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult =
        runCatching {
            val response =
                sendAuthorized(
                    HttpRequest
                        .newBuilder()
                        .uri(subscriptionV2Uri(packageName, purchaseToken))
                        .GET(),
                )

            when (response.statusCode()) {
                in 200..299 -> verifySuccessfulResponse(packageName, expectedProductId, purchaseToken, response.body())
                400, 404 -> PlayStorePurchaseVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")
                401, 403 -> {
                    logger.error("Google Play verification is unauthorized: status={}", response.statusCode())
                    PlayStorePurchaseVerificationResult.VerificationUnavailable
                }
                else -> {
                    logger.warn(
                        "Google Play verification was unavailable: status={} body={}",
                        response.statusCode(),
                        response.body().take(240),
                    )
                    PlayStorePurchaseVerificationResult.VerificationUnavailable
                }
            }
        }.getOrElse { error ->
            logger.warn("Google Play verification failed.", error)
            PlayStorePurchaseVerificationResult.VerificationUnavailable
        }

    private fun verifySuccessfulResponse(
        packageName: String,
        expectedProductId: String?,
        purchaseToken: String,
        responseBody: String,
    ): PlayStorePurchaseVerificationResult {
        val root = json.parseToJsonElement(responseBody).jsonObject
        val subscriptionState =
            root.stringOrNull("subscriptionState")
                ?: return PlayStorePurchaseVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")
        val startTime =
            root.stringOrNull("startTime")?.let(Instant::parse)
                ?: return PlayStorePurchaseVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")
        val lineItem =
            root["lineItems"]
                ?.jsonArray
                ?.mapNotNull { element -> element as? JsonObject }
                ?.let { items ->
                    if (expectedProductId == null) {
                        items.firstOrNull { it.stringOrNull("productId") != null }
                    } else {
                        items.firstOrNull { it.stringOrNull("productId") == expectedProductId }
                    }
                }
                ?: return PlayStorePurchaseVerificationResult.Invalid("INVALID_SUBSCRIPTION_PRODUCT")
        val productId =
            lineItem.stringOrNull("productId")
                ?: return PlayStorePurchaseVerificationResult.Invalid("INVALID_SUBSCRIPTION_PRODUCT")
        val expiryTime =
            lineItem.stringOrNull("expiryTime")?.let(Instant::parse)
                ?: return PlayStorePurchaseVerificationResult.Invalid("INVALID_PURCHASE_TOKEN")

        val purchase =
            VerifiedPlayStoreSubscriptionPurchase(
                productId = productId,
                purchaseToken = purchaseToken,
                latestOrderId = root.stringOrNull("latestOrderId"),
                subscriptionState = subscriptionState,
                acknowledgementState = root.stringOrNull("acknowledgementState"),
                currentPeriodStart = startTime,
                currentPeriodEnd = expiryTime,
                obfuscatedExternalAccountId =
                    (root["externalAccountIdentifiers"] as? JsonObject)?.stringOrNull("obfuscatedExternalAccountId"),
            )

        if (
            purchase.acknowledgementState == ACKNOWLEDGEMENT_STATE_PENDING &&
            purchase.subscriptionState in ACKNOWLEDGEMENT_ELIGIBLE_STATES
        ) {
            val acknowledgeResponse =
                sendAuthorized(
                    HttpRequest
                        .newBuilder()
                        .uri(acknowledgeUri(packageName, productId, purchaseToken))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(ACKNOWLEDGE_BODY)),
                )
            if (acknowledgeResponse.statusCode() !in 200..299) {
                logger.warn(
                    "Google Play acknowledgement failed: status={} body={}",
                    acknowledgeResponse.statusCode(),
                    acknowledgeResponse.body().take(240),
                )
                return PlayStorePurchaseVerificationResult.VerificationUnavailable
            }
            return PlayStorePurchaseVerificationResult.Verified(
                purchase.copy(acknowledgementState = ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED),
            )
        }

        return PlayStorePurchaseVerificationResult.Verified(purchase)
    }

    private fun sendAuthorized(builder: HttpRequest.Builder): HttpResponse<String> {
        credentials.refreshIfExpired()
        val token =
            credentials.accessToken?.tokenValue
                ?: throw IllegalStateException("Google credentials did not return an access token.")
        return httpClient.send(
            builder
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(20))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }

    private fun subscriptionV2Uri(
        packageName: String,
        purchaseToken: String,
    ): URI =
        URI.create(
            "$developerApiBaseUrl/androidpublisher/v3/applications/${packageName.pathSegment()}" +
                "/purchases/subscriptionsv2/tokens/${purchaseToken.pathSegment()}",
        )

    private fun acknowledgeUri(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): URI =
        URI.create(
            "$developerApiBaseUrl/androidpublisher/v3/applications/${packageName.pathSegment()}" +
                "/purchases/subscriptions/${productId.pathSegment()}/tokens/${purchaseToken.pathSegment()}:acknowledge",
        )

    private fun JsonObject.stringOrNull(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    companion object {
        private const val ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"

        // Voided Purchases API quota: 6000 queries a day and 30 per 30 seconds per app, so a lookup
        // reads at most a few pages of 1000.
        private const val VOIDED_PURCHASES_PAGE_SIZE = 1000
        private const val VOIDED_PURCHASES_MAX_PAGES = 5
        private const val ACKNOWLEDGEMENT_STATE_PENDING = "ACKNOWLEDGEMENT_STATE_PENDING"
        private const val ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED"
        private const val ACKNOWLEDGE_BODY = """{"developerPayload":"pynapli-server"}"""
        private val ACKNOWLEDGEMENT_ELIGIBLE_STATES =
            setOf(
                "SUBSCRIPTION_STATE_ACTIVE",
                "SUBSCRIPTION_STATE_CANCELED",
                "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
            )

        fun fromConfig(config: ServerConfig): GooglePlayStorePurchaseVerifier {
            val credentials =
                config.playStoreServiceAccountJson?.let { json ->
                    ByteArrayInputStream(json.toByteArray(StandardCharsets.UTF_8)).use(GoogleCredentials::fromStream)
                } ?: config.playStoreServiceAccountPath?.let { path ->
                    FileInputStream(path).use(GoogleCredentials::fromStream)
                } ?: GoogleCredentials.getApplicationDefault()

            return GooglePlayStorePurchaseVerifier(
                developerApiBaseUrl = config.playStoreDeveloperApiBaseUrl.trimEnd('/'),
                credentials = credentials.createScoped(listOf(ANDROID_PUBLISHER_SCOPE)),
            )
        }
    }
}

private fun String.pathSegment(): String = URLEncoder.encode(this, StandardCharsets.UTF_8).replace("+", "%20")
