package com.pynapli.app.store

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.EntitlementSource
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
    // When the running Boost ends (ISO-8601); null when none is on.
    val activeBoostEndsAt: String? = null,
    val isActivatingBoost: Boolean = false,
    // Play's localized subscription prices by store product id (falls back to the USD catalog price).
    val localizedPrices: Map<String, String> = emptyMap(),
    // D3 (RT-5): covered by a partner's plan whose included units haven't started yet (server flag).
    val includedAllowancePending: Boolean = false,
) {
    val currentTier: String get() = entitlement?.tier ?: SubscriptionTier.FREE

    // SUB-0: any paid plan (own, a linked partner's, promo, admin). A new checkout then would start a
    // second, parallel subscription, so tier purchases are refused; changing plan is the platform's job.
    val hasPaidPlan: Boolean get() = currentTier != SubscriptionTier.FREE

    // The viewer pays for this plan themselves, so the platform's subscription page can change it.
    val hasOwnPaidSubscription: Boolean get() = hasPaidPlan && entitlement?.source == EntitlementSource.OWN_SUBSCRIPTION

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
)

internal fun String.sortOrder(): Int =
    when (this) {
        SubscriptionTier.FREE -> 0
        SubscriptionTier.SOCIAL -> 1
        SubscriptionTier.SELECT -> 2
        else -> 99
    }
