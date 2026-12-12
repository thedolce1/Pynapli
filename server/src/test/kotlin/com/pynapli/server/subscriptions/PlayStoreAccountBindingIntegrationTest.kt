package com.pynapli.server.subscriptions

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.SubmitPlayStoreProductPurchaseRequestDto
import com.pynapli.shared.network.dto.SubmitPlayStoreSubscriptionPurchaseRequestDto
import com.pynapli.shared.network.dto.SubscriptionProductId
import com.pynapli.shared.network.dto.SubscriptionPurchaseSyncStatus
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * SEC-4 (#10): a Play purchase that carries a server-issued obfuscatedAccountId is credited or activated
 * only for that account, never for whoever submits the token first. One with no id (bought outside the
 * app's billing flow) falls back to first claim wins.
 */
class PlayStoreAccountBindingIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val binding = PlayStoreAccountBinding("binding-test-key-abcdefghijklmnopqrstuvwxyz")
    private val verifier = AccountScriptedVerifier()

    private fun service() =
        SubscriptionService(
            repository = JdbcSubscriptionRepository(dataSource),
            playStorePurchaseVerifier = verifier,
            entitlementCacheTtl = Duration.ZERO,
            playStoreAccountBinding = binding,
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        verifier.subscription = PlayStorePurchaseVerificationResult.VerificationUnavailable
        verifier.product = PlayStoreProductVerificationResult.VerificationUnavailable
    }

    private suspend fun user(email: String) = UUID.fromString(auth.signUpVerified(email, "store-password-1", platform = "android", appVersion = "1.0").user.userId)

    private fun productRequest(token: String) = SubmitPlayStoreProductPurchaseRequestDto(productId = SubscriptionProductId.BOOST_SINGLE, purchaseToken = token, packageName = "com.pynapli.app")

    private fun subscriptionRequest(token: String) = SubmitPlayStoreSubscriptionPurchaseRequestDto(productId = SubscriptionProductId.PLAY_SELECT_MONTHLY, purchaseToken = token, packageName = "com.pynapli.app")

    private fun verifiedSubscription(
        token: String,
        accountId: String?,
    ) = PlayStorePurchaseVerificationResult.Verified(
        VerifiedPlayStoreSubscriptionPurchase(
            productId = SubscriptionProductId.PLAY_SELECT_MONTHLY,
            purchaseToken = token,
            latestOrderId = "GPA.binding-1",
            subscriptionState = "SUBSCRIPTION_STATE_ACTIVE",
            acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
            currentPeriodStart = Instant.now().minus(Duration.ofMinutes(5)),
            currentPeriodEnd = Instant.now().plus(Duration.ofDays(30)),
            obfuscatedExternalAccountId = accountId,
        ),
    )

    private suspend fun boosts(
        service: SubscriptionService,
        userId: UUID,
    ) = service
        .getInventory(userId)
        .balances
        .firstOrNull { it.inventoryType == PremiumInventoryType.BOOST }
        ?.quantity ?: 0

    @Test
    fun theInventoryCarriesTheCallersOwnStableOpaqueId() =
        runBlocking<Unit> {
            val service = service()
            val a = user("a@example.com")
            val b = user("b@example.com")

            val idA = service.getInventory(a).playStoreObfuscatedAccountId
            assertEquals(binding.obfuscatedAccountIdFor(a), idA)
            assertEquals(idA, service.getInventory(a).playStoreObfuscatedAccountId)
            assertNotEquals(idA, service.getInventory(b).playStoreObfuscatedAccountId)
            assertTrue(idA!!.length <= 64, "Play's limit")
            assertTrue(!idA.contains(a.toString()), "opaque, not the user id")
        }

    @Test
    fun aOneTimePurchaseMadeByAnotherAccountIsRefusedAndCreditsNothing() =
        runBlocking<Unit> {
            val service = service()
            val buyer = user("buyer@example.com")
            val thief = user("thief@example.com")
            verifier.product = PlayStoreProductVerificationResult.Verified(orderId = "GPA.p1", obfuscatedExternalAccountId = binding.obfuscatedAccountIdFor(buyer))

            val error = assertFailsWith<SubscriptionException> { service.recordPlayStoreProductPurchase(thief, productRequest("binding-product-token-1")) }
            assertEquals("PURCHASE_ACCOUNT_MISMATCH", error.code)
            assertEquals(0, boosts(service, thief))

            // The real buyer is not locked out by the refused attempt.
            assertEquals("inventory_granted", service.recordPlayStoreProductPurchase(buyer, productRequest("binding-product-token-1")).status)
            assertEquals(1, boosts(service, buyer))
        }

    @Test
    fun aOneTimePurchaseWithoutAnAccountIdFallsBackToFirstClaimWins() =
        runBlocking<Unit> {
            // A purchase started outside the app's billing flow (Play Store, promo) carries no id: it
            // is credited to the first account that submits it, never to a second one.
            val service = service()
            val buyer = user("buyer@example.com")
            val other = user("other@example.com")
            verifier.product = PlayStoreProductVerificationResult.Verified(orderId = "GPA.p2", obfuscatedExternalAccountId = null)

            assertEquals("inventory_granted", service.recordPlayStoreProductPurchase(buyer, productRequest("binding-product-token-2")).status)
            assertEquals(1, boosts(service, buyer))
            assertEquals(
                "INVALID_PURCHASE_TOKEN",
                assertFailsWith<SubscriptionException> { service.recordPlayStoreProductPurchase(other, productRequest("binding-product-token-2")) }.code,
            )
            assertEquals(0, boosts(service, other))
        }

    @Test
    fun aSubscriptionWithoutAnAccountIdFallsBackToFirstClaimWins() =
        runBlocking<Unit> {
            // A promo code redeemed in the Play Store, or a resubscribe from Play's subscription center.
            val service = service()
            val buyer = user("buyer@example.com")
            val other = user("other@example.com")
            verifier.subscription = verifiedSubscription("binding-sub-token-0004", accountId = null)

            assertEquals(SubscriptionPurchaseSyncStatus.ACTIVE, service.recordPlayStoreSubscriptionPurchase(buyer, subscriptionRequest("binding-sub-token-0004")).status)
            assertEquals(SubscriptionTier.SELECT, service.getEntitlement(buyer).tier)
            assertEquals(
                "PURCHASE_ALREADY_LINKED",
                assertFailsWith<SubscriptionException> { service.recordPlayStoreSubscriptionPurchase(other, subscriptionRequest("binding-sub-token-0004")) }.code,
            )
            assertEquals(SubscriptionTier.FREE, service.getEntitlement(other).tier)
        }

    @Test
    fun theSyncActivatesTheBuyersOwnParkedClaimThatCarriesNoAccountId() =
        runBlocking<Unit> {
            val service = service()
            val buyer = user("buyer@example.com")
            // Google unavailable at submit: the buyer's own claim is parked as pending.
            assertEquals(
                SubscriptionPurchaseSyncStatus.PENDING_VERIFICATION,
                service.recordPlayStoreSubscriptionPurchase(buyer, subscriptionRequest("binding-sub-token-0005")).status,
            )

            // The sync verifies it without an id (promo code): it is activated, not released.
            verifier.subscription = verifiedSubscription("binding-sub-token-0005", accountId = null)
            val summary = service.syncDuePlayStoreSubscriptions()
            assertEquals(0, summary.invalid)
            assertEquals(SubscriptionTier.SELECT, service.getEntitlement(buyer).tier)
        }

    @Test
    fun aSubscriptionMadeByAnotherAccountIsRefused() =
        runBlocking<Unit> {
            val service = service()
            val buyer = user("buyer@example.com")
            val thief = user("thief@example.com")
            verifier.subscription = verifiedSubscription("binding-sub-token-0001", binding.obfuscatedAccountIdFor(buyer))

            assertEquals(
                "PURCHASE_ACCOUNT_MISMATCH",
                assertFailsWith<SubscriptionException> { service.recordPlayStoreSubscriptionPurchase(thief, subscriptionRequest("binding-sub-token-0001")) }.code,
            )
            assertEquals(SubscriptionTier.FREE, service.getEntitlement(thief).tier)
            assertEquals(SubscriptionPurchaseSyncStatus.ACTIVE, service.recordPlayStoreSubscriptionPurchase(buyer, subscriptionRequest("binding-sub-token-0001")).status)
            assertEquals(SubscriptionTier.SELECT, service.getEntitlement(buyer).tier)
        }

    @Test
    fun aClaimParkedWhileGoogleWasDownIsReleasedWhenTheSyncFindsAnotherAccountsId() =
        runBlocking<Unit> {
            val service = service()
            val buyer = user("buyer@example.com")
            val thief = user("thief@example.com")
            // Google unavailable: the thief's submission parks a pending, never-verified row.
            assertEquals(
                SubscriptionPurchaseSyncStatus.PENDING_VERIFICATION,
                service.recordPlayStoreSubscriptionPurchase(thief, subscriptionRequest("binding-sub-token-0002")).status,
            )

            // The sync verifies it: the buyer's id, so the thief's claim is released, never activated.
            verifier.subscription = verifiedSubscription("binding-sub-token-0002", binding.obfuscatedAccountIdFor(buyer))
            val summary = service.syncDuePlayStoreSubscriptions()
            assertEquals(1, summary.invalid)
            assertEquals(SubscriptionTier.FREE, service.getEntitlement(thief).tier)

            // The real buyer can now claim it.
            assertEquals(SubscriptionPurchaseSyncStatus.ACTIVE, service.recordPlayStoreSubscriptionPurchase(buyer, subscriptionRequest("binding-sub-token-0002")).status)
            assertEquals(SubscriptionTier.SELECT, service.getEntitlement(buyer).tier)
        }

    @Test
    fun theBuyerTakesOverAClaimParkedBySomeoneElseWithoutWaitingForTheSync() =
        runBlocking<Unit> {
            val service = service()
            val buyer = user("buyer@example.com")
            val thief = user("thief@example.com")
            service.recordPlayStoreSubscriptionPurchase(thief, subscriptionRequest("binding-sub-token-0003"))

            verifier.subscription = verifiedSubscription("binding-sub-token-0003", binding.obfuscatedAccountIdFor(buyer))
            assertEquals(SubscriptionPurchaseSyncStatus.ACTIVE, service.recordPlayStoreSubscriptionPurchase(buyer, subscriptionRequest("binding-sub-token-0003")).status)
            assertEquals(SubscriptionTier.SELECT, service.getEntitlement(buyer).tier)
            assertEquals(SubscriptionTier.FREE, service.getEntitlement(thief).tier)
        }
}

/** A Play verifier whose answers the test sets; it reports account ids like the real one. */
private class AccountScriptedVerifier : PlayStorePurchaseVerifier {
    @Volatile
    var subscription: PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable

    @Volatile
    var product: PlayStoreProductVerificationResult = PlayStoreProductVerificationResult.VerificationUnavailable

    override suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = subscription

    override suspend fun verifySubscriptionPurchaseByToken(
        packageName: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = subscription

    override suspend fun verifyProductPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStoreProductVerificationResult = product
}
