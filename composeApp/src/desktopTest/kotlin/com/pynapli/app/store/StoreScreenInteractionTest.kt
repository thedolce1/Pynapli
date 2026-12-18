package com.pynapli.app.store

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.PremiumInventoryBalanceDto
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.PremiumProductDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionProductId
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SubscriptionTierDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StoreScreenInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun storeShowsPlansProductsAndRefreshesInventoryAfterPurchase() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository()
            val gateway = RecordingStorePurchaseGateway()
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = gateway)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        StoreScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            // The linked-partner benefit leads the plans.
            onNodeWithText(ONE_SUBSCRIPTION_HEADLINE).assertIsDisplayed()
            onNodeWithText("Plans").assertExists()
            onNodeWithText("Pynapli Select").assertExists()
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Boosts & extras"))
            onNodeWithText("Boosts & extras").assertExists()
            onNodeWithText("Boost").assertExists()
            onNodeWithText("Balance: 0").assertExists()

            onNodeWithText("\$2.99").performClick()
            waitUntil(timeoutMillis = 5_000) { gateway.productPurchaseCount == 1 }
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.balanceFor(PremiumInventoryType.BOOST) == 1 }

            assertEquals(2, repository.loadCount)
            onNodeWithText("Boost added.").assertExists()
            onNodeWithText("Balance: 1").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun paywallSheetOpensOnWhatItSellsAndCloses() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(products = listOf(boostProduct(), pineappleProduct()))
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())
            var dismissed = false

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        StorePaywallSheet(
                            stateHolder = stateHolder,
                            focus = StorePaywallFocus.PineappleLikes,
                            onDismiss = { dismissed = true },
                        )
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            waitForIdle()
            onNodeWithTag(StoreTestTags.PAYWALL_SHEET).assertExists()
            // Out of Pineapple Likes lands on the Pineapple Likes pack, past the plans.
            onNodeWithText("Pineapple Likes").assertIsDisplayed()

            onNodeWithTag(StoreTestTags.CLOSE).performClick()
            waitForIdle()
            assertEquals(true, dismissed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aFreeMemberCanChooseAPaidPlan() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository()
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())

            setStoreContent(stateHolder)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Saved filters"))
            onNodeWithText("Pynapli Social", useUnmergedTree = true).assertExists()
            assertTrue(onAllNodesWithText("Choose", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertCountEquals(0)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPaidMemberManagesThePlanInThePlatformPageNeverAtCheckout() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(entitlement = paidEntitlement(EntitlementSource.OWN_SUBSCRIPTION))
            val gateway = RecordingStorePurchaseGateway()
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = gateway)
            val openedUris = mutableListOf<String>()

            setStoreContent(stateHolder, openedUris)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Swipe matching"))
            onAllNodesWithText("Included", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onNodeWithText(YOUR_PLAN_LABEL, useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Saved filters"))
            onNodeWithText("Pynapli Social", useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)

            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText(MANAGE_IN_PLAY_LABEL))
            onNodeWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(MANAGE_SUBSCRIPTIONS_URL), openedUris)
            assertEquals(0, gateway.tierPurchaseCount)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText(SWITCH_PLANS_LINE))
            onNodeWithText(SWITCH_PLANS_LINE, useUnmergedTree = true).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSocialSubscriberSeesSelectRecommendedWithAManageAction() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(entitlement = paidEntitlement(EntitlementSource.OWN_SUBSCRIPTION, SubscriptionTier.SOCIAL))
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())

            setStoreContent(stateHolder)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onNodeWithText(RECOMMENDED_LABEL, useUnmergedTree = true).assertExists()
            onNodeWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSocialPartnerCoveredMemberSeesNoRecommendedBadge() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(entitlement = paidEntitlement(EntitlementSource.LINKED_PARTNER_BENEFIT, SubscriptionTier.SOCIAL))
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())

            setStoreContent(stateHolder)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onNodeWithText("Pynapli Select", useUnmergedTree = true).assertExists()
            onAllNodesWithText(RECOMMENDED_LABEL, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPromoMemberIsPromisedNothingToTap() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(entitlement = paidEntitlement(EntitlementSource.PROMO, SubscriptionTier.SOCIAL))
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())

            setStoreContent(stateHolder)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithText("Your plan is included with your account.", useUnmergedTree = true).assertExists()
            onNodeWithText(INCLUDED_PLAN_HEADLINE, useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose Social or Select", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText("Manage or cancel subscription", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText(RECOMMENDED_LABEL, useUnmergedTree = true).assertCountEquals(0)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aHeldSubscriptionShowsThePaymentProblemAndNoCheckout() =
        runComposeUiTest {
            val repository =
                RefreshingStoreRepository(
                    ownSubscription = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PAYMENT_ISSUE),
                )
            val gateway = RecordingStorePurchaseGateway()
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = gateway)
            val openedUris = mutableListOf<String>()

            setStoreContent(stateHolder, openedUris)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithText(PAYMENT_ISSUE_LINE, useUnmergedTree = true).assertExists()
            onNodeWithText("Manage or cancel subscription", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(MANAGE_SUBSCRIPTIONS_URL), openedUris)
            onAllNodesWithText("Choose Social or Select", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
            assertTrue(onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertEquals(0, gateway.tierPurchaseCount)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPartnerCoveredMemberWhoAlsoPaysIsToldTheyCanCancel() =
        runComposeUiTest {
            val repository =
                RefreshingStoreRepository(
                    entitlement = paidEntitlement(EntitlementSource.LINKED_PARTNER_BENEFIT),
                    ownSubscription = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE),
                )
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())
            val openedUris = mutableListOf<String>()

            setStoreContent(stateHolder, openedUris)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithText(PARTNER_COVERS_OWN_SUBSCRIPTION_LINE, useUnmergedTree = true).assertExists()
            onAllNodesWithText(PARTNER_MANAGES_PLAN_LINE, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Manage or cancel subscription", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(MANAGE_SUBSCRIPTIONS_URL), openedUris)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPartnerCoveredMemberSeesNoPurchaseAction() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository(entitlement = paidEntitlement(EntitlementSource.LINKED_PARTNER_BENEFIT))
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = RecordingStorePurchaseGateway())

            setStoreContent(stateHolder)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onNodeWithText(PARTNER_MANAGES_PLAN_LINE, useUnmergedTree = true).assertExists()
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Weekly Pineapple Likes"))
            onNodeWithText(YOUR_PLAN_LABEL, useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Saved filters"))
            onNodeWithText("Pynapli Social", useUnmergedTree = true).assertExists()
            onAllNodesWithText("Choose", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText(MANAGE_IN_PLAY_LABEL, useUnmergedTree = true).assertCountEquals(0)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aCheckoutBeingConfirmedAlwaysHasSomethingToTap() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository()
            val gateway =
                RecordingStorePurchaseGateway().apply {
                    tierResult = AppResult.Success(StorePurchaseResult(message = "Purchase is pending in Google Play.", refreshEntitlement = false))
                }
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = gateway)
            val openedUris = mutableListOf<String>()

            setStoreContent(stateHolder, openedUris)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onAllNodesWithTag(StoreTestTags.CONFIRMING_PURCHASE_MANAGE, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Choose"))
            onAllNodesWithText("Choose", useUnmergedTree = true).onFirst().assertIsDisplayed()
            onAllNodesWithText("Choose", useUnmergedTree = true).onFirst().performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.subscriptionPurchasePending }

            onNodeWithTag(StoreTestTags.LIST).performScrollToIndex(0)
            onNodeWithText(PURCHASE_CONFIRMING_LINE, useUnmergedTree = true).assertExists()
            onNodeWithTag(StoreTestTags.CONFIRMING_PURCHASE_MANAGE, useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(MANAGE_SUBSCRIPTIONS_URL), openedUris)
            assertEquals(1, gateway.tierPurchaseCount)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anotherAccountsSubscriptionErrorShowsTheManageLink() =
        runComposeUiTest {
            val repository = RefreshingStoreRepository()
            val gateway =
                RecordingStorePurchaseGateway().apply {
                    tierResult =
                        AppResult.Failure(
                            AppError(code = StoreSubscriptionErrorCodes.SUBSCRIPTION_OTHER_ACCOUNT, message = SUBSCRIPTION_OTHER_ACCOUNT_MESSAGE),
                        )
                }
            val stateHolder = StoreStateHolder(repository = repository, purchaseGateway = gateway)
            val openedUris = mutableListOf<String>()

            setStoreContent(stateHolder, openedUris)

            waitUntil(timeoutMillis = 5_000) { repository.loadCount == 1 }
            onAllNodesWithTag(StoreTestTags.ERROR_MANAGE_SUBSCRIPTIONS, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(StoreTestTags.LIST).performScrollToNode(hasText("Choose"))
            onAllNodesWithText("Choose", useUnmergedTree = true).onFirst().assertIsDisplayed()
            onAllNodesWithText("Choose", useUnmergedTree = true).onFirst().performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.errorMessage != null }

            onNodeWithText(SUBSCRIPTION_OTHER_ACCOUNT_MESSAGE, useUnmergedTree = true).assertExists()
            onNodeWithTag(StoreTestTags.ERROR_MANAGE_SUBSCRIPTIONS, useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(MANAGE_SUBSCRIPTIONS_URL), openedUris)
        }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.setStoreContent(
    stateHolder: StoreStateHolder,
    openedUris: MutableList<String> = mutableListOf(),
) {
    val recordingUriHandler =
        object : UriHandler {
            override fun openUri(uri: String) {
                openedUris += uri
            }
        }
    setContent {
        PynapliTheme(themeMode = "dark") {
            CompositionLocalProvider(LocalUriHandler provides recordingUriHandler) {
                Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                    StoreScreen(stateHolder = stateHolder)
                }
            }
        }
    }
}

private class RefreshingStoreRepository(
    private val products: List<PremiumProductDto> = listOf(boostProduct()),
    private val entitlement: SubscriptionEntitlementDto = entitlement(),
    private val ownSubscription: OwnSubscriptionDto? = null,
) : StoreRepository {
    var loadCount = 0
        private set

    override suspend fun loadStore(): AppResult<StoreUi> {
        loadCount += 1
        return AppResult.Success(
            StoreUi(
                tiers = listOf(freeTier(), socialTier(), selectTier()),
                premiumProducts = products,
                balances =
                    if (loadCount > 1) {
                        listOf(PremiumInventoryBalanceDto(PremiumInventoryType.BOOST, quantity = 1))
                    } else {
                        emptyList()
                    },
                entitlement = entitlement,
                ownSubscription = ownSubscription,
            ),
        )
    }
}

private class RecordingStorePurchaseGateway : StorePurchaseGateway {
    var productPurchaseCount = 0
        private set
    var tierPurchaseCount = 0
        private set

    // Overrides the tier checkout's answer (default: the plan is active).
    var tierResult: AppResult<StorePurchaseResult>? = null

    override suspend fun purchase(tier: SubscriptionTierDto): AppResult<StorePurchaseResult> {
        tierPurchaseCount += 1
        return tierResult ?: AppResult.Success(StorePurchaseResult(message = "${tier.displayName} active."))
    }

    override suspend fun purchaseProduct(product: PremiumProductDto): AppResult<StorePurchaseResult> {
        productPurchaseCount += 1
        return AppResult.Success(StorePurchaseResult(message = "${product.displayName} added."))
    }

    override suspend fun restorePurchases(): AppResult<StorePurchaseResult> = AppResult.Success(StorePurchaseResult(message = "Store refreshed."))
}

private fun freeTier(): SubscriptionTierDto =
    SubscriptionTierDto(
        tier = SubscriptionTier.FREE,
        displayName = "Pynapli Free",
        monthlyPriceUsdCents = 0,
        linkedPartnerIncluded = false,
        features = listOf("Grid browsing", "Swipe matching"),
    )

private fun socialTier(): SubscriptionTierDto =
    SubscriptionTierDto(
        tier = SubscriptionTier.SOCIAL,
        displayName = "Pynapli Social",
        monthlyPriceUsdCents = 499,
        linkedPartnerIncluded = true,
        features = listOf("Expanded grid", "Saved filters"),
        playStoreProductId = SubscriptionProductId.PLAY_SOCIAL_MONTHLY,
    )

private fun selectTier(): SubscriptionTierDto =
    SubscriptionTierDto(
        tier = SubscriptionTier.SELECT,
        displayName = "Pynapli Select",
        monthlyPriceUsdCents = 999,
        linkedPartnerIncluded = true,
        features = listOf("Full Activity reveal", "Weekly Pineapple Likes"),
        playStoreProductId = SubscriptionProductId.PLAY_SELECT_MONTHLY,
    )

private fun boostProduct(): PremiumProductDto =
    PremiumProductDto(
        productId = SubscriptionProductId.BOOST_SINGLE,
        inventoryType = PremiumInventoryType.BOOST,
        displayName = "Boost",
        description = "Increase visibility for 60 minutes.",
        priceUsdCents = 299,
        quantity = 1,
        features = listOf("60-minute visibility lift"),
    )

private fun pineappleProduct(): PremiumProductDto =
    PremiumProductDto(
        productId = SubscriptionProductId.PINEAPPLE_LIKES_FIVE,
        inventoryType = PremiumInventoryType.PINEAPPLE_LIKE,
        displayName = "Pineapple Likes",
        description = "Stand out, with an optional note.",
        priceUsdCents = 399,
        quantity = 5,
        features = listOf("Add a note up to 140 characters"),
    )

private fun entitlement(): SubscriptionEntitlementDto =
    SubscriptionEntitlementDto(
        tier = SubscriptionTier.FREE,
        source = EntitlementSource.FREE,
        displayName = "Pynapli Free",
        linkedPartnerIncluded = false,
    )

private fun paidEntitlement(
    source: String,
    tier: String = SubscriptionTier.SELECT,
): SubscriptionEntitlementDto =
    SubscriptionEntitlementDto(
        tier = tier,
        source = source,
        displayName = if (tier == SubscriptionTier.SOCIAL) "Pynapli Social" else "Pynapli Select",
        linkedPartnerIncluded = true,
    )
