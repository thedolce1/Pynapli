package com.pynapli.server.subscriptions

import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

internal class PlayStoreRtdnProcessor(
    private val repository: SubscriptionRepository,
    private val clock: Clock,
    private val playStorePackageName: String,
    private val playStorePurchaseVerifier: PlayStorePurchaseVerifier,
    private val purchaseApplier: PlayStoreSubscriptionPurchaseApplier,
) {
    private val logger = LoggerFactory.getLogger(PlayStoreRtdnProcessor::class.java)

    suspend fun handle(envelope: PlayStoreRtdnEnvelope): PlayStoreRtdnProcessingResult {
        val notification = envelope.notification
        val eventInsert =
            PlayStoreRtdnEventInsert(
                messageId = envelope.messageId,
                packageName = notification.packageName,
                eventType = envelope.eventType,
                notificationType = envelope.notificationType,
                purchaseToken = envelope.purchaseToken,
                productId = envelope.productId,
                eventTime = envelope.eventTime,
                rawPayload = envelope.rawPayload,
            )
        val inserted = repository.insertPlayStoreRtdnEvent(eventInsert)
        if (!inserted) {
            return envelope.result(status = "duplicate")
        }

        if (notification.packageName != playStorePackageName) {
            repository.updatePlayStoreRtdnEventStatus(
                messageId = envelope.messageId,
                processingStatus = "ignored",
                errorCode = "INVALID_PURCHASE_PACKAGE",
            )
            return envelope.result(status = "ignored", errorCode = "INVALID_PURCHASE_PACKAGE")
        }

        return when {
            notification.testNotification != null -> {
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed")
                envelope.result(status = "processed")
            }
            notification.subscriptionNotification != null -> {
                processSubscriptionRtdn(envelope, notification.subscriptionNotification)
            }
            notification.voidedPurchaseNotification != null -> {
                processVoidedPurchaseRtdn(envelope, notification.voidedPurchaseNotification)
            }
            else -> {
                repository.updatePlayStoreRtdnEventStatus(
                    messageId = envelope.messageId,
                    processingStatus = "ignored",
                    errorCode = "UNSUPPORTED_RTDN_EVENT",
                )
                envelope.result(status = "ignored", errorCode = "UNSUPPORTED_RTDN_EVENT")
            }
        }
    }

    private suspend fun processSubscriptionRtdn(
        envelope: PlayStoreRtdnEnvelope,
        notification: PlayStoreSubscriptionNotificationDto,
    ): PlayStoreRtdnProcessingResult {
        val purchaseToken = notification.purchaseToken?.trim()?.takeIf { it.length in 16..4096 }
        if (purchaseToken == null) {
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "INVALID_PURCHASE_TOKEN")
            return envelope.result(
                status = "ignored",
                purchaseToken = notification.purchaseToken,
                productId = notification.subscriptionId,
                errorCode = "INVALID_PURCHASE_TOKEN",
            )
        }

        val stored = repository.findPlayStoreSubscriptionByPurchaseToken(purchaseToken)
        val productId =
            notification.subscriptionId?.trim()?.takeIf { it.isNotEmpty() }
                ?: stored?.productId
        val verification =
            if (productId == null) {
                playStorePurchaseVerifier.verifySubscriptionPurchaseByToken(
                    packageName = playStorePackageName,
                    purchaseToken = purchaseToken,
                )
            } else {
                playStorePurchaseVerifier.verifySubscriptionPurchase(
                    packageName = playStorePackageName,
                    productId = productId,
                    purchaseToken = purchaseToken,
                )
            }

        return when (verification) {
            is PlayStorePurchaseVerificationResult.Invalid -> {
                processInvalidSubscriptionVerification(
                    envelope = envelope,
                    stored = stored,
                    purchaseToken = purchaseToken,
                    productId = productId,
                    errorCode = verification.code,
                )
            }
            PlayStorePurchaseVerificationResult.VerificationUnavailable -> {
                repository.updatePlayStoreRtdnEventStatus(
                    messageId = envelope.messageId,
                    processingStatus = "retry",
                    errorCode = "RTDN_VERIFICATION_UNAVAILABLE",
                )
                throw SubscriptionException("RTDN_VERIFICATION_UNAVAILABLE")
            }
            is PlayStorePurchaseVerificationResult.Verified -> {
                processVerifiedSubscriptionVerification(
                    envelope = envelope,
                    stored = stored,
                    purchaseToken = purchaseToken,
                    purchase = verification.purchase,
                )
            }
        }
    }

    private suspend fun processInvalidSubscriptionVerification(
        envelope: PlayStoreRtdnEnvelope,
        stored: PlayStoreSubscriptionVerificationCandidate?,
        purchaseToken: String,
        productId: String?,
        errorCode: String,
    ): PlayStoreRtdnProcessingResult {
        if (stored != null) {
            purchaseApplier.revokeStoredPurchase(
                stored = stored,
                purchaseToken = purchaseToken,
                externalStatus = errorCode,
                verifiedAt = clock.instant(),
            )
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed", errorCode)
            return envelope.result(
                status = "processed",
                purchaseToken = purchaseToken,
                productId = stored.productId,
                subscriptionStatus = "revoked",
                errorCode = errorCode,
            )
        }

        repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", errorCode)
        return envelope.result(
            status = "ignored",
            purchaseToken = purchaseToken,
            productId = productId,
            errorCode = errorCode,
        )
    }

    private suspend fun processVerifiedSubscriptionVerification(
        envelope: PlayStoreRtdnEnvelope,
        stored: PlayStoreSubscriptionVerificationCandidate?,
        purchaseToken: String,
        purchase: VerifiedPlayStoreSubscriptionPurchase,
    ): PlayStoreRtdnProcessingResult {
        val tier =
            playStoreTierForProduct(purchase.productId)
                ?: stored?.tier
                ?: run {
                    repository.updatePlayStoreRtdnEventStatus(
                        envelope.messageId,
                        "ignored",
                        "INVALID_SUBSCRIPTION_PRODUCT",
                    )
                    return envelope.result(
                        status = "ignored",
                        purchaseToken = purchaseToken,
                        productId = purchase.productId,
                        errorCode = "INVALID_SUBSCRIPTION_PRODUCT",
                    )
                }
        val userId =
            stored?.userId ?: run {
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "PURCHASE_NOT_LINKED")
                return envelope.result(
                    status = "ignored",
                    purchaseToken = purchaseToken,
                    productId = purchase.productId,
                    errorCode = "PURCHASE_NOT_LINKED",
                )
            }
        if (stored != null && purchaseApplier.rejectIfBoundToAnotherAccount(stored, purchase, clock.instant())) {
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed", "PURCHASE_ACCOUNT_MISMATCH")
            return envelope.result(
                status = "processed",
                purchaseToken = purchaseToken,
                productId = purchase.productId,
                errorCode = "PURCHASE_ACCOUNT_MISMATCH",
            )
        }
        val subscription =
            purchaseApplier.applyVerifiedPurchase(
                userId = userId,
                tier = tier,
                purchase = purchase,
                verifiedAt = clock.instant(),
            )
        repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed")
        return envelope.result(
            status = "processed",
            purchaseToken = purchaseToken,
            productId = purchase.productId,
            subscriptionStatus = subscription.status,
        )
    }

    private suspend fun processVoidedPurchaseRtdn(
        envelope: PlayStoreRtdnEnvelope,
        notification: PlayStoreVoidedPurchaseNotificationDto,
    ): PlayStoreRtdnProcessingResult {
        val purchaseToken = notification.purchaseToken?.trim()?.takeIf { it.length in 16..4096 }
        if (purchaseToken == null) {
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "INVALID_PURCHASE_TOKEN")
            return envelope.result(
                status = "ignored",
                purchaseToken = notification.purchaseToken,
                errorCode = "INVALID_PURCHASE_TOKEN",
            )
        }
        if (notification.productType == PLAY_STORE_PRODUCT_TYPE_ONE_TIME) {
            return processVoidedProductPurchase(envelope, notification, purchaseToken)
        }
        val stored = repository.findPlayStoreSubscriptionByPurchaseToken(purchaseToken)
        if (stored == null || notification.productType != PLAY_STORE_PRODUCT_TYPE_SUBSCRIPTION) {
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "PURCHASE_NOT_LINKED")
            return envelope.result(
                status = "ignored",
                purchaseToken = purchaseToken,
                errorCode = "PURCHASE_NOT_LINKED",
            )
        }
        // SEC-4 (#14, #18): never revoke on the notification's word alone. Google's Voided Purchases API
        // must list this token and order (renewals share a token, so the order is matched too).
        confirmVoidWithGoogle(envelope, purchaseToken, notification.orderId)?.let { return it }
        // M2 (RT-2): forfeit included units only when the voided order is the current period's (the
        // latest order we verified). A refund of an old renewal order keeps the revoke but does not
        // claw back this period's units, and its order id is not stored over the latest one (so a
        // second notification about that old order can't then look like the latest).
        val voidsLatestOrder = isLatestOrder(notification.orderId, stored.latestOrderId)
        purchaseApplier.revokeStoredPurchase(
            stored = stored,
            purchaseToken = purchaseToken,
            orderId = notification.orderId?.takeIf { voidsLatestOrder },
            externalStatus = "VOIDED_PURCHASE_REFUND_TYPE_${notification.refundType ?: 0}",
            verifiedAt = clock.instant(),
            clawBack = voidsLatestOrder,
        )
        repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed")
        return envelope.result(
            status = "processed",
            purchaseToken = purchaseToken,
            productId = stored.productId,
            subscriptionStatus = "revoked",
        )
    }

    /**
     * SEC-4 (#16): a refunded or voided one-time product (Boost, Pineapple Likes). A purchase we never
     * credited is ignored before asking Google (no quota spent on noise). Otherwise the void is
     * confirmed with Google, then the units it credited are taken back once per token
     * ([SubscriptionRepository.clawBackPlayStoreProductPurchase]).
     */
    private suspend fun processVoidedProductPurchase(
        envelope: PlayStoreRtdnEnvelope,
        notification: PlayStoreVoidedPurchaseNotificationDto,
        purchaseToken: String,
    ): PlayStoreRtdnProcessingResult {
        if (!repository.hasCreditedPlayStoreProductPurchase(purchaseToken)) {
            repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "PURCHASE_NOT_LINKED")
            return envelope.result(status = "ignored", purchaseToken = purchaseToken, errorCode = "PURCHASE_NOT_LINKED")
        }
        confirmVoidWithGoogle(envelope, purchaseToken, notification.orderId)?.let { return it }
        return when (repository.clawBackPlayStoreProductPurchase(purchaseToken, notification.orderId, clock.instant())) {
            ProductPurchaseClawback.NotLinked -> {
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "PURCHASE_NOT_LINKED")
                envelope.result(status = "ignored", purchaseToken = purchaseToken, errorCode = "PURCHASE_NOT_LINKED")
            }
            is ProductPurchaseClawback.AlreadyVoided -> {
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed", "PURCHASE_ALREADY_VOIDED")
                envelope.result(status = "processed", purchaseToken = purchaseToken, errorCode = "PURCHASE_ALREADY_VOIDED")
            }
            is ProductPurchaseClawback.ClawedBack -> {
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "processed")
                envelope.result(status = "processed", purchaseToken = purchaseToken)
            }
        }
    }

    /**
     * Asks Google whether the purchase was really voided. Null when confirmed (go on); otherwise the
     * result to return: Google unavailable marks the event for retry and throws (Pub/Sub redelivers),
     * and a void Google doesn't know is never acted on. We have not verified that the Voided Purchases
     * API lists a void the moment the RTDN is sent, so while the notification is younger than
     * [VOID_CONFIRMATION_RETRY_WINDOW] an unlisted void is retried the same way (Pub/Sub redelivers with
     * backoff); after that, with no event time, or with one too far in the future to bound the retry,
     * it is ignored with a WARN.
     */
    private suspend fun confirmVoidWithGoogle(
        envelope: PlayStoreRtdnEnvelope,
        purchaseToken: String,
        orderId: String?,
    ): PlayStoreRtdnProcessingResult? {
        val now = clock.instant()
        // The API filters on when Google recorded the void; a day before the event time covers the
        // notification's own delay. Never later than now (a forged future time can't hide a void).
        val eventTime = envelope.eventTime?.takeIf { it <= now } ?: now
        val voidedSince = eventTime.minus(Duration.ofDays(1))
        return when (
            playStorePurchaseVerifier.findVoidedPurchase(
                packageName = playStorePackageName,
                purchaseToken = purchaseToken,
                orderId = orderId?.trim()?.takeIf { it.isNotEmpty() },
                voidedSince = voidedSince,
            )
        ) {
            is PlayStoreVoidedPurchaseLookup.Voided -> null
            PlayStoreVoidedPurchaseLookup.NotVoided -> {
                val reportedAt = envelope.eventTime
                // A time more than a few minutes ahead (beyond clock skew) can't bound a retry: given up.
                val age = reportedAt?.let { Duration.between(it, now) }
                if (age != null && age >= MAX_EVENT_CLOCK_SKEW.negated() && age < VOID_CONFIRMATION_RETRY_WINDOW) {
                    repository.updatePlayStoreRtdnEventStatus(
                        messageId = envelope.messageId,
                        processingStatus = "retry",
                        errorCode = "VOIDED_PURCHASE_NOT_LISTED_YET",
                    )
                    throw SubscriptionException("RTDN_VERIFICATION_UNAVAILABLE")
                }
                logger.warn(
                    "Play voided-purchase RTDN not confirmed by the Voided Purchases API; giving up: messageId={} eventTime={}",
                    envelope.messageId,
                    reportedAt,
                )
                repository.updatePlayStoreRtdnEventStatus(envelope.messageId, "ignored", "VOIDED_PURCHASE_NOT_CONFIRMED")
                envelope.result(status = "ignored", purchaseToken = purchaseToken, errorCode = "VOIDED_PURCHASE_NOT_CONFIRMED")
            }
            PlayStoreVoidedPurchaseLookup.Unavailable -> {
                repository.updatePlayStoreRtdnEventStatus(
                    messageId = envelope.messageId,
                    processingStatus = "retry",
                    errorCode = "RTDN_VERIFICATION_UNAVAILABLE",
                )
                throw SubscriptionException("RTDN_VERIFICATION_UNAVAILABLE")
            }
        }
    }

    private fun PlayStoreRtdnEnvelope.result(
        status: String,
        errorCode: String? = null,
        productId: String? = this.productId,
        purchaseToken: String? = this.purchaseToken,
        subscriptionStatus: String? = null,
    ): PlayStoreRtdnProcessingResult =
        PlayStoreRtdnProcessingResult(
            status = status,
            eventType = eventType,
            messageId = messageId,
            purchaseToken = purchaseToken,
            productId = productId,
            subscriptionStatus = subscriptionStatus,
            errorCode = errorCode,
        )

    private companion object {
        const val PLAY_STORE_PRODUCT_TYPE_SUBSCRIPTION = 1
        const val PLAY_STORE_PRODUCT_TYPE_ONE_TIME = 2

        /**
         * SEC-4: how long after its event time a voided-purchase RTDN that the Voided Purchases API does
         * not list yet keeps being retried (Pub/Sub redelivers with backoff) before it is ignored. The
         * API's listing delay is unverified; 3 days is well inside Pub/Sub's default 7-day retention.
         */
        val VOID_CONFIRMATION_RETRY_WINDOW: Duration = Duration.ofDays(3)

        /** How far ahead of the server clock an RTDN event time may be and still bound a retry. */
        val MAX_EVENT_CLOCK_SKEW: Duration = Duration.ofMinutes(5)

        fun isLatestOrder(
            voidedOrderId: String?,
            latestOrderId: String?,
        ): Boolean {
            val voided = voidedOrderId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val latest = latestOrderId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return voided == latest
        }
    }
}
