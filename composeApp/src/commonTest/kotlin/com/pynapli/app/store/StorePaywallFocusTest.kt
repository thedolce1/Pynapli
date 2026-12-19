package com.pynapli.app.store

import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.PremiumProductDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SubscriptionTierDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StorePaywallFocusTest {
    private val state =
        StoreUiState(
            tiers =
                listOf(SubscriptionTier.FREE, SubscriptionTier.SOCIAL, SubscriptionTier.SELECT).map { tier ->
                    SubscriptionTierDto(tier = tier, displayName = tier, monthlyPriceUsdCents = 0, linkedPartnerIncluded = false, features = emptyList())
                },
            premiumProducts =
                listOf(PremiumInventoryType.BOOST, PremiumInventoryType.PINEAPPLE_LIKE).map { type ->
                    PremiumProductDto(
                        productId = "product-$type",
                        inventoryType = type,
                        displayName = type,
                        description = "",
                        priceUsdCents = 299,
                        quantity = 1,
                        features = emptyList(),
                    )
                },
        )

    // List order: current plan, partner benefit, plans title, Free, Social, Select, extras title,
    // Boost, Pineapple Likes. Web adds a "manage on mobile" row after the current plan. The Plans
    // focus lands on the partner benefit, so every plans paywall opens on it.
    @Test
    fun eachPaywallLandsOnItsSectionOfTheStoreList() {
        assertEquals(1, storeListIndexFor(StorePaywallFocus.Plans, state, purchasesAvailable = true))
        assertEquals(2, storeListIndexFor(StorePaywallFocus.Plans, state, purchasesAvailable = false))
        assertEquals(4, storeListIndexFor(StorePaywallFocus.Social, state, purchasesAvailable = true))
        assertEquals(5, storeListIndexFor(StorePaywallFocus.Select, state, purchasesAvailable = true))
        assertEquals(8, storeListIndexFor(StorePaywallFocus.PineappleLikes, state, purchasesAvailable = true))
        assertEquals(9, storeListIndexFor(StorePaywallFocus.PineappleLikes, state, purchasesAvailable = false))
        assertEquals(7, storeListIndexFor(StorePaywallFocus.Boosts, state, purchasesAvailable = true))
    }

    @Test
    fun theSwitchPlansNoteShiftsTheExtrasForAnOwnSubscriberOnMobile() {
        val subscriber =
            state.copy(
                entitlement =
                    SubscriptionEntitlementDto(
                        tier = SubscriptionTier.SOCIAL,
                        source = EntitlementSource.OWN_SUBSCRIPTION,
                        displayName = "Pynapli Social",
                        linkedPartnerIncluded = true,
                    ),
                ownSubscription = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE),
            )

        assertEquals(9, storeListIndexFor(StorePaywallFocus.PineappleLikes, subscriber, purchasesAvailable = true))
        assertEquals(8, storeListIndexFor(StorePaywallFocus.Boosts, subscriber, purchasesAvailable = true))
        // Web shows no note.
        assertEquals(9, storeListIndexFor(StorePaywallFocus.PineappleLikes, subscriber, purchasesAvailable = false))
        // A held subscription (Free plan) gets no note: nothing has to end before choosing.
        val held = state.copy(ownSubscription = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PAYMENT_ISSUE))
        assertEquals(8, storeListIndexFor(StorePaywallFocus.PineappleLikes, held, purchasesAvailable = true))
    }

    @Test
    fun aFocusWithNothingToShowStaysAtTheTop() {
        assertNull(storeListIndexFor(StorePaywallFocus.PineappleLikes, state.copy(premiumProducts = emptyList()), purchasesAvailable = true))
        assertNull(storeListIndexFor(StorePaywallFocus.Plans, StoreUiState(), purchasesAvailable = true))
    }
}
