package com.pynapli.app.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StoreSubscriptionRefusalTest {
    private val member = "member-account-id"

    @Test
    fun nothingOnTheDeviceLetsCheckoutOpen() {
        assertNull(existingStoreSubscriptionRefusal(emptyList(), member))
    }

    @Test
    fun theMembersOwnSubscriptionPointsAtRestore() {
        val refusal = existingStoreSubscriptionRefusal(listOf(DeviceStoreSubscription(purchased = true, obfuscatedAccountId = member)), member)

        assertEquals(StoreSubscriptionErrorCodes.SUBSCRIPTION_EXISTS, refusal?.error?.code)
        assertEquals(SUBSCRIPTION_EXISTS_MESSAGE, refusal?.error?.message)
    }

    @Test
    fun aPurchaseWithNoAccountIdCountsAsTheMembersOwn() {
        val refusal =
            existingStoreSubscriptionRefusal(
                listOf(
                    DeviceStoreSubscription(purchased = true, obfuscatedAccountId = null),
                    DeviceStoreSubscription(purchased = true, obfuscatedAccountId = " "),
                ),
                member,
            )

        assertEquals(StoreSubscriptionErrorCodes.SUBSCRIPTION_EXISTS, refusal?.error?.code)
    }

    @Test
    fun anotherAccountsSubscriptionNeverPointsAtRestore() {
        val refusal = existingStoreSubscriptionRefusal(listOf(DeviceStoreSubscription(purchased = true, obfuscatedAccountId = "someone-else")), member)

        assertEquals(StoreSubscriptionErrorCodes.SUBSCRIPTION_OTHER_ACCOUNT, refusal?.error?.code)
        assertEquals(SUBSCRIPTION_OTHER_ACCOUNT_MESSAGE, refusal?.error?.message)
    }

    @Test
    fun theMembersOwnBeatsAnotherAccountsAndBoughtBeatsPending() {
        val refusal =
            existingStoreSubscriptionRefusal(
                listOf(
                    DeviceStoreSubscription(purchased = false, obfuscatedAccountId = member),
                    DeviceStoreSubscription(purchased = true, obfuscatedAccountId = "someone-else"),
                    DeviceStoreSubscription(purchased = true, obfuscatedAccountId = member),
                ),
                member,
            )

        assertEquals(StoreSubscriptionErrorCodes.SUBSCRIPTION_EXISTS, refusal?.error?.code)
    }

    @Test
    fun onlyAPendingPaymentSaysItIsWaitingForPayment() {
        val refusal = existingStoreSubscriptionRefusal(listOf(DeviceStoreSubscription(purchased = false, obfuscatedAccountId = "someone-else")), member)

        assertEquals(StoreSubscriptionErrorCodes.SUBSCRIPTION_PAYMENT_PENDING, refusal?.error?.code)
        assertEquals(SUBSCRIPTION_PAYMENT_PENDING_MESSAGE, refusal?.error?.message)
    }
}
