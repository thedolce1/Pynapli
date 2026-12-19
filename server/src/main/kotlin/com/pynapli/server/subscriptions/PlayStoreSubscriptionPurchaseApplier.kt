package com.pynapli.server.subscriptions

import java.time.Instant
import java.util.UUID

internal class PlayStoreSubscriptionPurchaseApplier(
    private val repository: SubscriptionRepository,
    private val invalidateEntitlement: (UUID) -> Unit,
    // M2/R2 (RT-2): runs after a subscription is stored as revoked; ends the Travel the plan no longer
    // holds. `clawBack` is true only for a real refund of the current period (Google reports
    // SUBSCRIPTION_STATE_REVOKED, or a voided purchase of the subscription's latest order): only then are
    // the period's unspent included units forfeited (irreversible). An Invalid verification (HTTP
    // 400/404, product mismatch) or a voided old renewal order revokes as before, without forfeiting.
    private val onRevoked: suspend (userId: UUID, clawBack: Boolean) -> Unit = { _, _ -> },
    private val accountBinding: PlayStoreAccountBinding? = null,
    private val verifierReportsAccountIds: Boolean = true,
) {
    /**
     * SEC-4 (#10): the sync worker and RTDNs re-verify stored purchases by token and activate them for the
     * stored user. A purchase verified with another account's obfuscatedAccountId is not theirs: a
     * never-verified pending claim (parked while Google was unavailable, so never bound) is released so
     * the real buyer can claim it, anything else is revoked. A purchase with no id passes (first claim
     * wins, as before): it is the buyer's own row as often as not (a promo code, a Play Store-initiated
     * purchase), and deleting it would cost them the plan. Returns true when it was rejected.
     */
    suspend fun rejectIfBoundToAnotherAccount(
        stored: PlayStoreSubscriptionVerificationCandidate,
        purchase: VerifiedPlayStoreSubscriptionPurchase,
        verifiedAt: Instant,
    ): Boolean {
        val binding = accountBinding ?: return false
        val neverBound = stored.status == "pending"
        if (
            binding.accepts(
                userId = stored.userId,
                presentedAccountId = purchase.obfuscatedExternalAccountId,
                verifierReportsAccountIds = verifierReportsAccountIds,
                context = "sync",
                countAbsent = false,
            )
        ) {
            return false
        }
        if (neverBound && repository.releaseUnverifiedPlayStoreSubscriptionClaim(stored.purchaseToken)) {
            invalidateEntitlement(stored.userId)
            return true
        }
        revokeStoredPurchase(stored = stored, externalStatus = "PURCHASE_ACCOUNT_MISMATCH", verifiedAt = verifiedAt)
        return true
    }

    suspend fun applyVerifiedPurchase(
        userId: UUID,
        tier: String,
        purchase: VerifiedPlayStoreSubscriptionPurchase,
        verifiedAt: Instant,
    ): SubscriptionRecord {
        val subscriptionStatus = purchase.toSubscriptionStatus(verifiedAt)
        val subscription =
            repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                userId = userId,
                productId = purchase.productId,
                purchaseToken = purchase.purchaseToken,
                orderId = purchase.latestOrderId,
                tier = tier,
                status = subscriptionStatus,
                externalStatus = purchase.subscriptionState,
                acknowledgementState = purchase.acknowledgementState,
                acknowledgedAt = if (purchase.isAcknowledged()) verifiedAt else null,
                currentPeriodStart = purchase.currentPeriodStart,
                currentPeriodEnd = purchase.currentPeriodEnd,
                verifiedAt = verifiedAt,
            )
        invalidateEntitlement(userId)
        if (subscription.status == "revoked") onRevoked(userId, true)
        return subscription
    }

    suspend fun revokeStoredPurchase(
        stored: PlayStoreSubscriptionVerificationCandidate,
        purchaseToken: String = stored.purchaseToken,
        orderId: String? = null,
        externalStatus: String,
        verifiedAt: Instant,
        clawBack: Boolean = false,
    ): SubscriptionRecord {
        val subscription =
            repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                userId = stored.userId,
                productId = stored.productId,
                purchaseToken = purchaseToken,
                orderId = orderId,
                tier = stored.tier,
                status = "revoked",
                externalStatus = externalStatus,
                acknowledgementState = null,
                acknowledgedAt = null,
                currentPeriodStart = stored.currentPeriodStart,
                currentPeriodEnd = stored.currentPeriodEnd,
                verifiedAt = verifiedAt,
            )
        invalidateEntitlement(stored.userId)
        onRevoked(stored.userId, clawBack)
        return subscription
    }
}

internal val ACTIVE_PLAY_STORE_SUBSCRIPTION_STATUSES = setOf("active", "grace")

internal const val PLAY_STATE_ON_HOLD = "SUBSCRIPTION_STATE_ON_HOLD"

// Also read by the sync query (JdbcSubscriptionPurchaseSql), which re-checks these on the stale cadence.
internal val UNENDED_INACTIVE_PLAY_STATES = setOf(PLAY_STATE_ON_HOLD, "SUBSCRIPTION_STATE_PAUSED")

private fun VerifiedPlayStoreSubscriptionPurchase.toSubscriptionStatus(now: Instant): String {
    // RT-2 (M2): a revoke wins over the date. Google sets a revoked line item's expiry to the revoke time,
    // so checking the date first stored a refund as "expired" and the clawback never ran.
    if (subscriptionState == "SUBSCRIPTION_STATE_REVOKED") return "revoked"
    // SUB-0: on hold and paused plans aren't over (they come back once paid or resumed), but Google
    // puts their expiry in the past. Stored as 'pending', which grants nothing, keeps the sync
    // re-checking them, and still blocks the Store from selling a second subscription.
    if (subscriptionState in UNENDED_INACTIVE_PLAY_STATES) return "pending"
    // A pending purchase the buyer abandoned is over.
    if (subscriptionState == "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED") return "expired"
    if (currentPeriodEnd <= now) return "expired"
    return when (subscriptionState) {
        "SUBSCRIPTION_STATE_ACTIVE",
        "SUBSCRIPTION_STATE_CANCELED",
        -> "active"
        "SUBSCRIPTION_STATE_IN_GRACE_PERIOD" -> "grace"
        "SUBSCRIPTION_STATE_EXPIRED" -> "expired"
        "SUBSCRIPTION_STATE_REVOKED" -> "revoked"
        else -> "pending"
    }
}

private fun VerifiedPlayStoreSubscriptionPurchase.isAcknowledged(): Boolean = acknowledgementState == "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED"
