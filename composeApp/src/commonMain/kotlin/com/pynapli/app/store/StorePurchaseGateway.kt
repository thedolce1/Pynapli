package com.pynapli.app.store

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.PremiumProductDto
import com.pynapli.shared.network.dto.SubscriptionTierDto

interface StorePurchaseGateway {
    suspend fun purchase(tier: SubscriptionTierDto): AppResult<StorePurchaseResult>

    suspend fun purchaseProduct(product: PremiumProductDto): AppResult<StorePurchaseResult>

    suspend fun restorePurchases(): AppResult<StorePurchaseResult>

    /** Store-formatted prices ("CA$12.99") keyed by store product id; empty where unavailable. */
    suspend fun localizedPrices(productIds: List<String>): Map<String, String> = emptyMap()

    /**
     * Quietly sends the server any purchase the store completed but the app never confirmed (the app
     * was closed mid-checkout, or a pending payment cleared later). Returns true when something was
     * synced, so the caller can refresh the entitlement.
     */
    suspend fun syncUnfinishedPurchases(): Boolean = false

    /**
     * SUB-0: whether this device's store account holds a subscription that is bought or waiting for
     * payment. True or false only when the store answered; null when it can't say (no store on this
     * platform, store unavailable, a checkout in progress). The Store drops its "confirming your
     * purchase" hold on a definite false (a pending payment that was cancelled leaves nothing behind).
     */
    suspend fun subscriptionOnDevice(): Boolean? = null
}

/** SUB-0: error codes a refused subscription checkout returns; the Store offers the platform's subscription page next to them. */
object StoreSubscriptionErrorCodes {
    // This store account already holds this member's own subscription: Restore links it.
    const val SUBSCRIPTION_EXISTS = "BILLING_SUBSCRIPTION_EXISTS"

    // It holds one bought by another Pynapli account (Restore would be refused by the server).
    const val SUBSCRIPTION_OTHER_ACCOUNT = "BILLING_SUBSCRIPTION_OTHER_ACCOUNT"

    // It holds only a purchase still waiting for payment.
    const val SUBSCRIPTION_PAYMENT_PENDING = "BILLING_SUBSCRIPTION_PAYMENT_PENDING"

    internal val offerManageSubscriptions = setOf(SUBSCRIPTION_EXISTS, SUBSCRIPTION_OTHER_ACCOUNT, SUBSCRIPTION_PAYMENT_PENDING)
}

internal const val SUBSCRIPTION_EXISTS_MESSAGE = "This Google Play account already has a Pynapli subscription. Tap Restore, or manage it in Google Play."
internal const val SUBSCRIPTION_OTHER_ACCOUNT_MESSAGE =
    "This Google Play account's Pynapli subscription belongs to another Pynapli account. Cancel it in Google Play or use a different Google account."
internal const val SUBSCRIPTION_PAYMENT_PENDING_MESSAGE = "A purchase is waiting for payment in Google Play."

/** One subscription the device's store account holds: bought ([purchased]) or waiting for payment. */
data class DeviceStoreSubscription(
    val purchased: Boolean,
    // The opaque account id the purchase was made with (SEC-4); null or blank when the store has none.
    val obfuscatedAccountId: String?,
)

/**
 * SUB-0: why a new subscription checkout is refused, given what the device's store account already
 * holds, or null when it may open. A bought subscription with no account id counts as this member's
 * own (the server lets id-less purchases through on Restore). Bought beats pending, own beats another
 * account's.
 */
fun existingStoreSubscriptionRefusal(
    onDevice: List<DeviceStoreSubscription>,
    memberAccountId: String,
): AppResult.Failure? {
    val purchased = onDevice.filter { it.purchased }
    return when {
        purchased.any { it.obfuscatedAccountId.isNullOrBlank() || it.obfuscatedAccountId == memberAccountId } ->
            storeFailure(StoreSubscriptionErrorCodes.SUBSCRIPTION_EXISTS, SUBSCRIPTION_EXISTS_MESSAGE)
        purchased.isNotEmpty() ->
            storeFailure(StoreSubscriptionErrorCodes.SUBSCRIPTION_OTHER_ACCOUNT, SUBSCRIPTION_OTHER_ACCOUNT_MESSAGE)
        onDevice.isNotEmpty() ->
            storeFailure(StoreSubscriptionErrorCodes.SUBSCRIPTION_PAYMENT_PENDING, SUBSCRIPTION_PAYMENT_PENDING_MESSAGE)
        else -> null
    }
}

class UnavailableStorePurchaseGateway : StorePurchaseGateway {
    override suspend fun purchase(tier: SubscriptionTierDto): AppResult<StorePurchaseResult> = storeFailure("BILLING_UNAVAILABLE", "Purchases are not available in this build.")

    override suspend fun purchaseProduct(product: PremiumProductDto): AppResult<StorePurchaseResult> = storeFailure("BILLING_UNAVAILABLE", "Purchases are not available in this build.")

    override suspend fun restorePurchases(): AppResult<StorePurchaseResult> = storeFailure("BILLING_UNAVAILABLE", "Restore is not available in this build.")
}

internal fun storeFailure(
    code: String,
    message: String,
): AppResult.Failure = AppResult.Failure(AppError(code = code, message = message))
