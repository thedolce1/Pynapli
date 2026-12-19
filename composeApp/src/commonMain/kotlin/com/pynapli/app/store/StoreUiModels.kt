package com.pynapli.app.store

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.PremiumInventoryBalanceDto
import com.pynapli.shared.network.dto.PremiumProductDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SubscriptionTierDto

@Immutable
data class StoreUiState(
    val tiers: List<SubscriptionTierDto> = emptyList(),
    val premiumProducts: List<PremiumProductDto> = emptyList(),
    val balances: List<PremiumInventoryBalanceDto> = emptyList(),
    val entitlement: SubscriptionEntitlementDto? = null,
    val isLoading: Boolean = false,
    val pendingPurchaseTier: String? = null,
    val pendingPurchaseProductId: String? = null,
    val isRestoringPurchases: Boolean = false,
    val purchaseMessage: String? = null,
    val errorMessage: String? = null,
    // The code behind [errorMessage]; written and cleared with it.
    val errorCode: String? = null,
    // When the running Boost ends (ISO-8601); null when none is on.
    val activeBoostEndsAt: String? = null,
    val isActivatingBoost: Boolean = false,
    // Play's localized subscription prices by store product id (falls back to the USD catalog price).
    val localizedPrices: Map<String, String> = emptyMap(),
    // D3 (RT-5): covered by a partner's plan whose included units haven't started yet (server flag).
    val includedAllowancePending: Boolean = false,
    // SUB-0: the viewer's own store subscription that hasn't ended (server), even one that grants
    // nothing right now (on hold, paused, pending) or that a partner's plan overshadows.
    val ownSubscription: OwnSubscriptionDto? = null,
    // SUB-0: a subscription checkout came back paid or pending, and no load has shown the plan yet
    // (pending payment, verification pending, or the reload failed). Tier checkout stays closed until
    // a successful load shows a paid plan or an own subscription, the device's store shows no bought or
    // pending subscription, or the hold times out (StoreStateHolder).
    val subscriptionPurchasePending: Boolean = false,
) {
    val currentTier: String get() = entitlement?.tier ?: SubscriptionTier.FREE

    // SUB-0: any paid plan (own, a linked partner's, promo, admin).
    val hasPaidPlan: Boolean get() = currentTier != SubscriptionTier.FREE

    // The viewer pays for a subscription themselves (the plan they're on, or one on hold, paused or
    // pending, or one a partner's plan overshadows), so the platform's subscription page manages it.
    val hasOwnSubscription: Boolean
        get() = ownSubscription != null || (hasPaidPlan && entitlement?.source == EntitlementSource.OWN_SUBSCRIPTION)

    // SUB-0: the plan the viewer is on is their own subscription: they get the switch-plans note.
    val isOnOwnPaidPlan: Boolean get() = hasPaidPlan && entitlement?.source == EntitlementSource.OWN_SUBSCRIPTION

    // SUB-0: a new tier checkout would start a second, parallel subscription (charged twice), so it is
    // refused from every surface; changing plan is the platform's job.
    val tierPurchaseBlocked: Boolean get() = hasPaidPlan || ownSubscription != null || subscriptionPurchasePending

    // SUB-0: the error is a refused subscription checkout the platform's subscription page resolves.
    val errorOffersManageSubscriptions: Boolean
        get() = errorMessage != null && errorCode != null && errorCode in StoreSubscriptionErrorCodes.offerManageSubscriptions

    fun balanceFor(inventoryType: String): Int = balances.firstOrNull { it.inventoryType == inventoryType }?.quantity ?: 0
}

@Immutable
data class StorePurchaseResult(
    val message: String,
    val refreshEntitlement: Boolean = true,
)

@Immutable
data class StoreUi(
    val tiers: List<SubscriptionTierDto>,
    val premiumProducts: List<PremiumProductDto>,
    val balances: List<PremiumInventoryBalanceDto>,
    val entitlement: SubscriptionEntitlementDto,
    val activeBoostEndsAt: String? = null,
    val includedAllowancePending: Boolean = false,
    val ownSubscription: OwnSubscriptionDto? = null,
)

internal fun String.sortOrder(): Int =
    when (this) {
        SubscriptionTier.FREE -> 0
        SubscriptionTier.SOCIAL -> 1
        SubscriptionTier.SELECT -> 2
        else -> 99
    }
