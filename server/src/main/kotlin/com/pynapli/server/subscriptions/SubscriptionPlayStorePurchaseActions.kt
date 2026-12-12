package com.pynapli.server.subscriptions

import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.shared.network.dto.SubmitPlayStoreSubscriptionPurchaseRequestDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionPurchaseSyncResponseDto
import com.pynapli.shared.network.dto.SubscriptionPurchaseSyncStatus
import java.time.Clock
import java.util.UUID

internal class SubscriptionPlayStorePurchaseActions(
    private val repository: SubscriptionRepository,
    private val clock: Clock,
    private val playStorePackageName: String,
    private val playStorePurchaseVerifier: PlayStorePurchaseVerifier,
    private val purchaseApplier: PlayStoreSubscriptionPurchaseApplier,
    private val accountBinding: PlayStoreAccountBinding,
    private val rateLimitService: RateLimitService?,
    private val productMetrics: com.pynapli.server.metrics.ProductMetrics?,
    private val getEntitlement: suspend (UUID) -> SubscriptionEntitlementDto,
) {
    suspend fun recordPlayStoreSubscriptionPurchase(
        userId: UUID,
        request: SubmitPlayStoreSubscriptionPurchaseRequestDto,
    ): SubscriptionPurchaseSyncResponseDto {
        rateLimitService.enforceSubscriptionRateLimit(userId, RateLimitedAction.STORE_PURCHASE)
        val productId = request.productId.trim()
        val purchaseToken = request.purchaseToken.trim()
        val packageName = request.packageName.trim()
        if (productId.isEmpty()) throw SubscriptionException("INVALID_SUBSCRIPTION_PRODUCT")
        if (purchaseToken.length !in 16..4096) throw SubscriptionException("INVALID_PURCHASE_TOKEN")
        if (packageName != playStorePackageName) throw SubscriptionException("INVALID_PURCHASE_PACKAGE")

        val tier = playStoreTierForProduct(productId) ?: throw SubscriptionException("INVALID_SUBSCRIPTION_PRODUCT")
        val now = clock.instant()
        return when (
            val verification =
                playStorePurchaseVerifier.verifySubscriptionPurchase(
                    packageName = packageName,
                    productId = productId,
                    purchaseToken = purchaseToken,
                )
        ) {
            is PlayStorePurchaseVerificationResult.Invalid -> throw SubscriptionException(verification.code)
            PlayStorePurchaseVerificationResult.VerificationUnavailable -> {
                repository.upsertPendingPlayStoreSubscriptionPurchase(
                    userId = userId,
                    productId = productId,
                    purchaseToken = purchaseToken,
                    tier = tier,
                    now = now,
                )
                pendingVerificationResponse(userId)
            }
            is PlayStorePurchaseVerificationResult.Verified -> {
                // SEC-4 (#10): a purchase carrying another account's obfuscatedAccountId is refused; one
                // with none (promo code, Play Store-initiated) falls back to first claim wins.
                val presentedAccountId = verification.purchase.obfuscatedExternalAccountId
                val reportsIds = playStorePurchaseVerifier.reportsAccountIdentifiers
                if (!accountBinding.accepts(userId, presentedAccountId, reportsIds, context = "subscription")) {
                    throw SubscriptionException("PURCHASE_ACCOUNT_MISMATCH")
                }
                // The buyer proved it is theirs: a never-verified pending claim someone else parked on
                // the token while Google was unavailable gives way (it granted nothing).
                if (playStorePurchaseVerifier.reportsAccountIdentifiers && !presentedAccountId.isNullOrBlank()) {
                    repository.releaseUnverifiedPlayStoreSubscriptionClaim(purchaseToken)
                }
                val subscription =
                    purchaseApplier.applyVerifiedPurchase(
                        userId = userId,
                        // SEC-4 (#17): the tier comes from the product Google verified.
                        tier = playStoreTierForProduct(verification.purchase.productId) ?: tier,
                        purchase = verification.purchase,
                        verifiedAt = now,
                    )

                if (subscription.status in ACTIVE_PLAY_STORE_SUBSCRIPTION_STATUSES) {
                    // Authoritative monetization KPI: a user-initiated purchase was verified and
                    // granted an active entitlement. Recorded only on the submit path (not the
                    // periodic re-sync/RTDN appliers) so it counts purchases, not re-verifications.
                    productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.PURCHASE_VERIFIED)
                    SubscriptionPurchaseSyncResponseDto(
                        status = SubscriptionPurchaseSyncStatus.ACTIVE,
                        entitlement = getEntitlement(userId),
                    )
                } else {
                    pendingVerificationResponse(userId)
                }
            }
        }
    }

    private suspend fun pendingVerificationResponse(userId: UUID): SubscriptionPurchaseSyncResponseDto =
        SubscriptionPurchaseSyncResponseDto(
            status = SubscriptionPurchaseSyncStatus.PENDING_VERIFICATION,
            entitlement = getEntitlement(userId),
        )
}
