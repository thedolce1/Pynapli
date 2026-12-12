package com.pynapli.server.subscriptions

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.SubmitPlayStoreProductPurchaseRequestDto
import com.pynapli.shared.network.dto.SubscriptionProductId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * SEC-4 (#16): a refunded or voided one-time Play purchase (Boost, Pineapple Likes) takes back what it
 * credited, once per purchase token, after Google confirms the void. Unspent units go; units already
 * spent come out of the member's other purchased units, and what can't is recorded as a deficit; no
 * balance goes below zero; a running Boost paid from it ends; a rewind or Psync refund can't put a unit
 * back into the voided row.
 */
class PlayStoreProductRefundClawbackIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val verifier = ProductRefundScriptedVerifier()
    private val service =
        SubscriptionService(
            repository = JdbcSubscriptionRepository(dataSource),
            playStorePurchaseVerifier = verifier,
            entitlementCacheTtl = Duration.ZERO,
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        verifier.voided = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)
    }

    private suspend fun user(email: String = "member-${UUID.randomUUID()}@example.com") = UUID.fromString(auth.signUpVerified(email, "store-password-1", platform = "android", appVersion = "1.0").user.userId)

    private suspend fun buy(
        userId: UUID,
        token: String,
        productId: String = SubscriptionProductId.PINEAPPLE_LIKES_FIVE,
    ) {
        assertEquals(
            "inventory_granted",
            service
                .recordPlayStoreProductPurchase(
                    userId,
                    SubmitPlayStoreProductPurchaseRequestDto(productId = productId, purchaseToken = token, packageName = "com.pynapli.app"),
                ).status,
        )
    }

    private suspend fun void(
        token: String,
        messageId: String = "void-${UUID.randomUUID()}",
        eventTime: Instant? = null,
    ): PlayStoreRtdnProcessingResult =
        service.handlePlayStoreRealTimeDeveloperNotification(
            PlayStoreRtdnEnvelope(
                messageId = messageId,
                rawPayload = "{}",
                notification =
                    PlayStoreDeveloperNotificationDto(
                        packageName = "com.pynapli.app",
                        eventTimeMillis = eventTime?.let { JsonPrimitive(it.toEpochMilli().toString()) },
                        voidedPurchaseNotification =
                            PlayStoreVoidedPurchaseNotificationDto(
                                purchaseToken = token,
                                orderId = "GPA.1111-2222-3333-44444",
                                productType = 2,
                                refundType = 1,
                            ),
                    ),
            ),
        )

    private suspend fun balance(
        userId: UUID,
        type: String,
    ) = service
        .getInventory(userId)
        .balances
        .firstOrNull { it.inventoryType == type }
        ?.quantity ?: 0

    @Test
    fun aVoidTakesBackUnspentUnitsOnceHoweverManyNotificationsArrive() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0001")
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            assertEquals("processed", void("refund-likes-token-0001").status)
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(5 to 0, clawback("refund-likes-token-0001"))

            // A second notification (another message id) about the same purchase changes nothing,
            // even after the member buys again.
            buy(member, "refund-likes-token-0002")
            val again = void("refund-likes-token-0001")
            assertEquals("PURCHASE_ALREADY_VOIDED", again.errorCode)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(5 to 0, clawback("refund-likes-token-0001"))
        }

    @Test
    fun spentUnitsComeOutOfOtherPurchasedUnitsAndTheRestIsADeficitNeverANegativeBalance() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0003")
            // Spend 4 of the 5.
            repeat(4) { assertNotNull(service.consumePineappleLikeInventoryReturningId(member)) }
            assertEquals(1, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            void("refund-likes-token-0003")

            // The 1 unspent unit goes; the 4 spent can't be taken back from anything: a deficit.
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(1 to 4, clawback("refund-likes-token-0003"))
            assertEquals(0, minQuantity(member), "no row below zero")
        }

    @Test
    fun spentUnitsOfARefundedPackAreTakenFromAnotherPurchasedPack() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0004")
            // The first pack's units are spent first (oldest purchased row first), then a second pack.
            repeat(3) { service.consumePineappleLikeInventoryReturningId(member) }
            buy(member, "refund-likes-token-0005")
            assertEquals(7, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            void("refund-likes-token-0004")

            // 2 unspent from the refunded pack, 3 owed from the other pack: 5 - 3 = 2 left.
            assertEquals(2, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(5 to 0, clawback("refund-likes-token-0004"))
        }

    @Test
    fun aRunningBoostPaidFromTheRefundedPurchaseEnds() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-boost-token-00001", SubscriptionProductId.BOOST_SINGLE)
            service.activateBoost(member)
            assertEquals(1, activeBoosts(member))

            void("refund-boost-token-00001")

            assertEquals(0, activeBoosts(member))
            assertEquals(0, balance(member, PremiumInventoryType.BOOST))
            assertEquals(1 to 0, clawback("refund-boost-token-00001"))
        }

    @Test
    fun aRefundCanNotComeBackThroughARewindOrPsyncRefund() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0006")
            val spentFrom = assertNotNull(service.consumePineappleLikeInventoryReturningId(member))

            void("refund-likes-token-0006")
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            // The Psync refund path (quantity + 1 by row id) skips the voided row.
            assertFalse(service.refundPineappleLikeInventory(spentFrom))
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aVoidGoogleDoesNotConfirmChangesNothing() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0007")
            verifier.voided = PlayStoreVoidedPurchaseLookup.NotVoided

            // Older than the retry window: given up, never acted on.
            val result = void("refund-likes-token-0007", eventTime = Instant.now().minus(Duration.ofDays(4)))

            assertEquals("ignored", result.status)
            assertEquals("VOIDED_PURCHASE_NOT_CONFIRMED", result.errorCode)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            // No event time, or one far in the future, can't bound a retry: also given up.
            assertEquals("VOIDED_PURCHASE_NOT_CONFIRMED", void("refund-likes-token-0007").errorCode)
            val future = Instant.now().plus(Duration.ofDays(1))
            assertEquals("VOIDED_PURCHASE_NOT_CONFIRMED", void("refund-likes-token-0007", eventTime = future).errorCode)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aRecentVoidGoogleDoesNotListYetIsRetriedAndAppliedOnceListed() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0009")
            verifier.voided = PlayStoreVoidedPurchaseLookup.NotVoided
            val reportedAt = Instant.now().minus(Duration.ofHours(1))

            // Not acked: Pub/Sub redelivers it with backoff.
            val error =
                assertFailsWith<SubscriptionException> {
                    void("refund-likes-token-0009", messageId = "void-not-listed-1", eventTime = reportedAt)
                }
            assertEquals("RTDN_VERIFICATION_UNAVAILABLE", error.code)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            // Google lists it by the redelivery: the clawback runs.
            verifier.voided = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)
            assertEquals("processed", void("refund-likes-token-0009", messageId = "void-not-listed-1", eventTime = reportedAt).status)
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aVoidThatCanNotBeConfirmedYetIsRetriedNotTrusted() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "refund-likes-token-0008")
            verifier.voided = PlayStoreVoidedPurchaseLookup.Unavailable

            val error = assertFailsWith<SubscriptionException> { void("refund-likes-token-0008", messageId = "void-retry-1") }
            assertEquals("RTDN_VERIFICATION_UNAVAILABLE", error.code)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            // Pub/Sub redelivers the same message once Google answers.
            verifier.voided = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)
            assertEquals("processed", void("refund-likes-token-0008", messageId = "void-retry-1").status)
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aVoidOfATokenNeverCreditedIsIgnoredWithoutAskingGoogle() =
        runBlocking<Unit> {
            verifier.voided = PlayStoreVoidedPurchaseLookup.Unavailable // would throw if asked
            val result = void("refund-unknown-token-0001")
            assertEquals("PURCHASE_NOT_LINKED", result.errorCode)
        }

    @Test
    fun aPurchaseCreditedBeforeV182IsTiedToItsOwnRowSoAPsyncRefundCanNotRestoreAUnit() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "legacy-likes-token-0001")
            val spentFrom = assertNotNull(service.consumePineappleLikeInventoryReturningId(member))
            buy(member, "legacy-likes-token-0002")
            // Credited before V182: no row recorded on the purchase.
            forgetCreditedRow("legacy-likes-token-0001")
            assertEquals(9, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))

            void("legacy-likes-token-0001")

            // Its own row (4 left) is found and emptied, the spent unit comes out of the other pack.
            assertEquals(4, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(5 to 0, clawback("legacy-likes-token-0001"))
            assertEquals(spentFrom, creditedRow("legacy-likes-token-0001"))
            assertFalse(service.refundPineappleLikeInventory(spentFrom), "the voided row takes no refund")
            assertEquals(4, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aBoostCreditedBeforeV182StillEndsWhenRefunded() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "legacy-boost-token-00001", SubscriptionProductId.BOOST_SINGLE)
            service.activateBoost(member)
            forgetCreditedRow("legacy-boost-token-00001")

            void("legacy-boost-token-00001")

            assertEquals(0, activeBoosts(member))
            assertEquals(1 to 0, clawback("legacy-boost-token-00001"))
        }

    @Test
    fun aPreV182PurchaseWhoseRowCanNotBeFoundVoidsEveryRowTheClawbackDrains() =
        runBlocking<Unit> {
            val member = user()
            buy(member, "legacy-likes-token-0003")
            buy(member, "legacy-likes-token-0004")
            val ownRow = assertNotNull(creditedRow("legacy-likes-token-0003"))
            val otherRow = assertNotNull(creditedRow("legacy-likes-token-0004"))
            forgetCreditedRow("legacy-likes-token-0003")
            // Its row no longer lines up with the purchase (it can't be identified).
            execute("UPDATE premium_inventory SET created_at = created_at - interval '1 hour' WHERE id = '$ownRow'")

            void("legacy-likes-token-0003")

            // Newest first: the other pack is drained and voided, so no refund can refill it.
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(5 to 0, clawback("legacy-likes-token-0003"))
            assertFalse(service.refundPineappleLikeInventory(otherRow))
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    private fun forgetCreditedRow(token: String) =
        execute("UPDATE play_store_product_purchases SET inventory_id = NULL WHERE purchase_token = '$token'")

    private fun execute(sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun creditedRow(token: String): UUID? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT inventory_id FROM play_store_product_purchases WHERE purchase_token = ?").use { statement ->
                statement.setString(1, token)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
            }
        }

    private fun clawback(token: String): Pair<Int, Int> =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement("SELECT clawed_back_units, clawback_deficit FROM play_store_product_purchases WHERE purchase_token = ?")
                .use { statement ->
                    statement.setString(1, token)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1) to rs.getInt(2)
                    }
                }
        }

    private fun minQuantity(userId: UUID): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT COALESCE(min(quantity), 0) FROM premium_inventory WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun activeBoosts(userId: UUID): Int =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement("SELECT COUNT(*) FROM boost_activations WHERE user_id = ? AND status = 'active' AND ends_at > ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, java.sql.Timestamp.from(Instant.now()))
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
}

/** Verifies every one-time purchase and answers the voided lookup as the test says. */
private class ProductRefundScriptedVerifier : PlayStorePurchaseVerifier {
    @Volatile
    var voided: PlayStoreVoidedPurchaseLookup = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)

    // Not about the account binding (PlayStoreAccountBindingIntegrationTest).
    override val reportsAccountIdentifiers: Boolean = false

    override suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable

    override suspend fun verifyProductPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStoreProductVerificationResult = PlayStoreProductVerificationResult.Verified(orderId = "GPA.1111-2222-3333-44444")

    override suspend fun findVoidedPurchase(
        packageName: String,
        purchaseToken: String,
        orderId: String?,
        voidedSince: Instant,
    ): PlayStoreVoidedPurchaseLookup = voided
}
