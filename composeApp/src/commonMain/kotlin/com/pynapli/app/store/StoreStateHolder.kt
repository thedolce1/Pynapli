package com.pynapli.app.store

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.PremiumProductDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SubscriptionTierDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class StoreStateHolder(
    private val repository: StoreRepository,
    private val purchaseGateway: StorePurchaseGateway = UnavailableStorePurchaseGateway(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    // SUB-0: how long a checkout not yet shown by a load may keep tier checkout closed.
    private val purchasePendingTimeout: Duration = SUBSCRIPTION_PURCHASE_PENDING_TIMEOUT,
) {
    private val _state = MutableStateFlow(StoreUiState(isLoading = true))
    val state: StateFlow<StoreUiState> = _state.asStateFlow()

    // When subscriptionPurchasePending was last set; null while it is off.
    private var purchasePendingSince: TimeMark? = null

    // Bumped on sign-out: a load or checkout still in flight for the previous account drops its result.
    private var accountGeneration = 0

    /** Signed out: forget the previous account's plan, balances, messages and any checkout hold. */
    fun clearForSignOut() {
        accountGeneration += 1
        purchasePendingSince = null
        _state.value = StoreUiState(isLoading = true)
    }

    suspend fun load() {
        val generation = accountGeneration
        _state.update { it.copy(isLoading = true, errorMessage = null, errorCode = null) }
        when (val result = repository.loadStore()) {
            is AppResult.Success -> {
                if (generation != accountGeneration) return
                val purchasePending = purchasePendingAfterLoad(result.value)
                if (generation != accountGeneration) return
                _state.update {
                    it.copy(
                        tiers = result.value.tiers.sortedBy { tier -> tier.tier.sortOrder() },
                        premiumProducts = result.value.premiumProducts,
                        balances = result.value.balances,
                        entitlement = result.value.entitlement,
                        activeBoostEndsAt = result.value.activeBoostEndsAt,
                        includedAllowancePending = result.value.includedAllowancePending,
                        ownSubscription = result.value.ownSubscription,
                        subscriptionPurchasePending = purchasePending,
                        isLoading = false,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
                val productIds = result.value.tiers.mapNotNull { it.playStoreProductId }
                if (productIds.isNotEmpty()) {
                    val prices = purchaseGateway.localizedPrices(productIds)
                    if (prices.isNotEmpty() && generation == accountGeneration) _state.update { it.copy(localizedPrices = prices) }
                }
                // A purchase finished while the app was away shows up as soon as the Store opens.
                if (generation == accountGeneration && purchaseGateway.syncUnfinishedPurchases()) refreshAfterSync(generation)
            }

            is AppResult.Failure -> {
                if (generation != accountGeneration) return
                // A failed reload keeps the hold, but never past its time box.
                val purchasePending = _state.value.subscriptionPurchasePending && !purchasePendingExpired()
                setPurchasePending(purchasePending)
                _state.update {
                    it.copy(
                        isLoading = false,
                        subscriptionPurchasePending = purchasePending,
                        errorMessage = result.error.message,
                        errorCode = result.error.code,
                    )
                }
            }
        }
    }

    private suspend fun refreshAfterSync(generation: Int) {
        when (val result = repository.loadStore()) {
            is AppResult.Success -> {
                if (generation != accountGeneration) return
                val purchasePending = purchasePendingAfterLoad(result.value)
                if (generation != accountGeneration) return
                _state.update {
                    it.copy(
                        balances = result.value.balances,
                        entitlement = result.value.entitlement,
                        activeBoostEndsAt = result.value.activeBoostEndsAt,
                        includedAllowancePending = result.value.includedAllowancePending,
                        ownSubscription = result.value.ownSubscription,
                        subscriptionPurchasePending = purchasePending,
                        purchaseMessage = "Your purchase is active.",
                    )
                }
            }
            is AppResult.Failure -> Unit
        }
    }

    /**
     * SUB-0: whether the "confirming your purchase" hold survives a successful load. It ends when the
     * load shows the plan, when it has run past its time box (so it can never block checkout for good),
     * or when the device's store says it holds no bought or pending subscription (a pending payment the
     * buyer cancelled never reaches the server, so no load would ever show it).
     */
    private suspend fun purchasePendingAfterLoad(store: StoreUi): Boolean {
        val keep =
            _state.value.subscriptionPurchasePending &&
                !store.showsSubscription() &&
                !purchasePendingExpired() &&
                purchaseGateway.subscriptionOnDevice() != false
        setPurchasePending(keep)
        return keep
    }

    private fun purchasePendingExpired(): Boolean = purchasePendingSince?.let { it.elapsedNow() >= purchasePendingTimeout } ?: false

    private fun setPurchasePending(pending: Boolean) {
        purchasePendingSince = if (pending) purchasePendingSince ?: timeSource.markNow() else null
    }

    suspend fun purchase(tier: SubscriptionTierDto) {
        if (tier.tier == SubscriptionTier.FREE) return
        // SUB-0: a member who already has a paid plan, an own subscription (even on hold or pending), or
        // a checkout not yet confirmed never starts a second subscription from any surface (that would
        // charge twice); plan changes go through the platform's subscription page.
        if (_state.value.tierPurchaseBlocked) return
        if (_state.value.pendingPurchaseTier != null) return
        if (_state.value.pendingPurchaseProductId != null) return
        if (_state.value.isRestoringPurchases) return

        val generation = accountGeneration
        _state.update {
            it.copy(
                pendingPurchaseTier = tier.tier,
                purchaseMessage = null,
                errorMessage = null,
                errorCode = null,
            )
        }

        val result = purchaseGateway.purchase(tier)
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success -> {
                // SUB-0: paid or pending at the store: no second checkout until a successful load shows
                // the plan (a pending payment, pending verification, a failed reload), the store shows
                // nothing bought or pending, or the hold times out.
                purchasePendingSince = timeSource.markNow()
                _state.update {
                    it.copy(
                        pendingPurchaseTier = null,
                        pendingPurchaseProductId = null,
                        subscriptionPurchasePending = true,
                        purchaseMessage = result.value.message,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
                if (result.value.refreshEntitlement) {
                    load()
                }
            }

            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        pendingPurchaseTier = null,
                        pendingPurchaseProductId = null,
                        errorMessage = result.error.message,
                        errorCode = result.error.code,
                        purchaseMessage = null,
                    )
                }
        }
    }

    suspend fun purchaseProduct(product: PremiumProductDto) {
        if (_state.value.pendingPurchaseTier != null) return
        if (_state.value.pendingPurchaseProductId != null) return
        if (_state.value.isRestoringPurchases) return

        val generation = accountGeneration
        _state.update {
            it.copy(
                pendingPurchaseProductId = product.productId,
                purchaseMessage = null,
                errorMessage = null,
                errorCode = null,
            )
        }

        val result = purchaseGateway.purchaseProduct(product)
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(
                        pendingPurchaseProductId = null,
                        purchaseMessage = result.value.message,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
                if (result.value.refreshEntitlement) {
                    load()
                }
            }

            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        pendingPurchaseProductId = null,
                        errorMessage = result.error.message,
                        errorCode = result.error.code,
                        purchaseMessage = null,
                    )
                }
        }
    }

    /** Turns on a Boost from the balance: shown first to people nearby for the Boost's own length (server). */
    suspend fun useBoost() {
        if (_state.value.isActivatingBoost) return
        val generation = accountGeneration
        _state.update { it.copy(isActivatingBoost = true, purchaseMessage = null, errorMessage = null, errorCode = null) }
        val result = repository.activateBoost()
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success -> {
                val minutes =
                    com.pynapli.app.boost
                        .boostDurationMinutes(result.value.startsAt, result.value.endsAt)
                _state.update {
                    it.copy(
                        isActivatingBoost = false,
                        activeBoostEndsAt = result.value.endsAt,
                        purchaseMessage =
                            when {
                                result.value.alreadyActive -> "Your Boost is already on."
                                minutes != null -> "Boost on: you're shown first to people nearby for the next $minutes minutes."
                                else -> "Boost on: you're shown first to people nearby."
                            },
                    )
                }
                load()
            }

            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        isActivatingBoost = false,
                        errorMessage = if (result.error.code == "BOOST_INVENTORY_REQUIRED") "You don't have a Boost to use. Get one below." else result.error.message,
                        errorCode = result.error.code,
                    )
                }
        }
    }

    suspend fun restorePurchases() {
        if (_state.value.pendingPurchaseTier != null) return
        if (_state.value.pendingPurchaseProductId != null) return
        if (_state.value.isRestoringPurchases) return

        val generation = accountGeneration
        _state.update {
            it.copy(
                isRestoringPurchases = true,
                purchaseMessage = null,
                errorMessage = null,
                errorCode = null,
            )
        }

        val result = purchaseGateway.restorePurchases()
        if (generation != accountGeneration) return
        when (result) {
            is AppResult.Success -> {
                _state.update {
                    it.copy(
                        isRestoringPurchases = false,
                        purchaseMessage = result.value.message,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
                // The reload re-checks the "confirming your purchase" hold against the store: a restore
                // that found nothing bought or pending ends it.
                if (result.value.refreshEntitlement) {
                    load()
                }
            }

            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        isRestoringPurchases = false,
                        errorMessage = result.error.message,
                        errorCode = result.error.code,
                        purchaseMessage = null,
                    )
                }
        }
    }
}

// SUB-0: a store confirms a paid checkout within seconds and verification within minutes; past this a
// hold that no load, restore or store query has ended is dropped so checkout can't stay closed for good.
internal val SUBSCRIPTION_PURCHASE_PENDING_TIMEOUT: Duration = 10.minutes

// SUB-0: the load shows the subscription a checkout just bought (or any plan that blocks another).
private fun StoreUi.showsSubscription(): Boolean = entitlement.tier != SubscriptionTier.FREE || ownSubscription != null
