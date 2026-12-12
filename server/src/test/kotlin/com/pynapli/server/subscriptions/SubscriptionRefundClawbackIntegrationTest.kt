package com.pynapli.server.subscriptions

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.SubscriptionProductId
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RT-2 (red team M2): a store refund of the current period (a voided purchase of the latest order, or
 * Google's REVOKED state) takes back what it granted and was not yet spent. Other revocations (an
 * Invalid verification, a voided old renewal order) revoke as before without forfeiting. On a refund
 * the subscriber's and the covered partner's unspent included units are forfeited for the period, a
 * running Boost paid from the included allowance ends, purchased units and a Boost bought separately
 * stand, Travel is re-checked (onPlanLost), and a repeated notification changes nothing.
 */
class SubscriptionRefundClawbackIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val clock = RefundTestClock(Instant.parse("2026-11-02T10:00:00Z"))
    private val planLost = mutableListOf<UUID>()
    private val verifier = ScriptedPlayStoreVerifier()
    private val service =
        SubscriptionService(
            repository = JdbcSubscriptionRepository(dataSource),
            clock = clock,
            playStorePurchaseVerifier = verifier,
            entitlementCacheTtl = Duration.ZERO,
            onPlanLost = { userIds -> planLost.addAll(userIds) },
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        planLost.clear()
        verifier.result = PlayStorePurchaseVerificationResult.VerificationUnavailable
        verifier.voided = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)
    }

    @Test
    fun aRefundZeroesUnspentIncludedUnitsAndEndsIncludedBoostsForTheCoupleButKeepsPurchases() =
        runBlocking<Unit> {
            val subscriber = user()
            val partner = user()
            link(partner, subscriber)
            link(subscriber, partner)
            val token = playSubscription(subscriber, SubscriptionTier.SELECT)
            buy(subscriber, PremiumInventoryType.PINEAPPLE_LIKE, 3)
            buy(subscriber, PremiumInventoryType.BOOST, 1)

            // Select: 5 included Pineapple Likes and 1 included Boost each (2-for-1). Spend some.
            assertEquals(8, balance(subscriber, PremiumInventoryType.PINEAPPLE_LIKE))
            assertTrue(service.consumePineappleLikeInventory(subscriber))
            assertTrue(service.consumePineappleLikeInventory(subscriber))
            service.activateBoost(subscriber)
            assertEquals(5, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE))
            service.activateBoost(partner)
            assertEquals(1, activeBoostCount(subscriber))
            assertEquals(1, activeBoostCount(partner))

            refund(token, "refund-1")

            // Included units gone for both; the purchased Pineapple Likes and Boost stand.
            assertEquals(3, balance(subscriber, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(1, balance(subscriber, PremiumInventoryType.BOOST))
            assertEquals(0, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(0, includedLeft(subscriber, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(0, includedWithheld(subscriber), "forfeited, not waiting to come back")
            // The Boosts the plan paid for end now, on both sides of the couple.
            assertEquals(0, activeBoostCount(subscriber))
            assertEquals(0, activeBoostCount(partner))
            assertTrue(planLost.containsAll(listOf(subscriber, partner)), "Travel is re-checked for both")

            // A repeated notification (a new message about the same purchase) changes nothing.
            refund(token, "refund-2")
            assertEquals(3, balance(subscriber, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(1, balance(subscriber, PremiumInventoryType.BOOST))
            assertEquals(3, purchasedLeft(subscriber, PremiumInventoryType.PINEAPPLE_LIKE))
        }

    @Test
    fun aVoidedPurchaseNotificationGoogleDoesNotConfirmRevokesNothing() =
        runBlocking<Unit> {
            // SEC-4 (#14, #18): a forged (or mistaken) voided-purchase RTDN is checked against Google's
            // Voided Purchases API first; without a matching void nothing is revoked or clawed back.
            val member = user()
            val token = playSubscription(member, SubscriptionTier.SELECT)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            verifier.voided = PlayStoreVoidedPurchaseLookup.NotVoided

            // No event time, so no retry window: ignored at once (the window is covered in
            // PlayStoreProductRefundClawbackIntegrationTest).
            refund(token, "forged-void")

            assertEquals("active", subscriptionStatus(token))
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertTrue(planLost.isEmpty())
        }

    @Test
    fun aPartnerWhoStillHoldsTheirOwnPlanKeepsWhatThatPlanGives() =
        runBlocking<Unit> {
            val subscriber = user()
            val partner = user()
            link(partner, subscriber)
            link(subscriber, partner)
            val token = playSubscription(subscriber, SubscriptionTier.SELECT)
            playSubscription(partner, SubscriptionTier.SOCIAL)
            // Covered by the Select subscription: 5 Pineapple Likes and a Boost this period.
            assertEquals(5, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE))

            refund(token, "refund-partner-social")

            // Their own Social still gives 1 Pineapple Like this period; only the Select extra is gone.
            assertEquals(1, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(0, balance(partner, PremiumInventoryType.BOOST))
        }

    @Test
    fun aSubscriberRefundedWhileThePartnerWaitsLeavesThePartnerNothingAfterDaySeven() =
        runBlocking<Unit> {
            val subscriber = user()
            val partner = user()
            // D3 (RT-5): linked 6 days ago, so the partner is still in the 7-day wait for included units.
            val acceptedAt = clock.instant().minus(Duration.ofDays(6))
            link(partner, subscriber, acceptedAt)
            link(subscriber, partner, acceptedAt)
            val token = playSubscription(subscriber, SubscriptionTier.SELECT)
            assertEquals(0, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE), "nothing included during the wait")

            refund(token, "refund-during-wait")
            clock.advance(Duration.ofDays(1).plusMinutes(1))

            assertEquals(0, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE), "nothing comes back after day 7")
            assertEquals(0, includedLeft(partner, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(0, balance(partner, PremiumInventoryType.BOOST))
        }

    @Test
    fun aWaitingPartnersOwnPlanRefundedStillGetsTheFullLinkedAmountOnDaySeven() =
        runBlocking<Unit> {
            val subscriber = user()
            val partner = user()
            // D3 (RT-5): linked 6 days ago; until day 7 the partner's allowance is their own Social.
            val acceptedAt = clock.instant().minus(Duration.ofDays(6))
            link(partner, subscriber, acceptedAt)
            link(subscriber, partner, acceptedAt)
            playSubscription(subscriber, SubscriptionTier.SELECT)
            val partnerToken = playSubscription(partner, SubscriptionTier.SOCIAL)
            assertEquals(1, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE), "their own Social's unit")

            refund(partnerToken, "refund-partner-own-social")
            assertEquals(0, balance(partner, PremiumInventoryType.PINEAPPLE_LIKE), "withheld for the rest of the wait")

            // Day 7, still inside the same weekly allowance period: the Select amount in full.
            clock.advance(Duration.ofDays(1).plusMinutes(1))
            assertEquals(
                IncludedAllowancePlan.SELECT_WEEKLY_PINEAPPLE_LIKES,
                balance(partner, PremiumInventoryType.PINEAPPLE_LIKE),
                "the withheld Social unit is not counted as spent",
            )
        }

    @Test
    fun aBoostBoughtSeparatelyKeepsRunningAfterARefund() =
        runBlocking<Unit> {
            val member = user()
            val token = playSubscription(member, SubscriptionTier.SELECT)
            buy(member, PremiumInventoryType.BOOST, 1)
            // The month's included Boost runs first and ends; the next one is the purchased one.
            service.activateBoost(member)
            clock.advance(BoostPolicy.DURATION.plusMinutes(1))
            service.activateBoost(member)
            assertEquals(0, purchasedLeft(member, PremiumInventoryType.BOOST))

            refund(token, "refund-purchased-boost")

            assertEquals(1, activeBoostCount(member), "a Boost the member paid for separately stands")
        }

    @Test
    fun aVoidedOldRenewalOrderRevokesButDoesNotClawBack() =
        runBlocking<Unit> {
            val member = user()
            val token = playSubscription(member, SubscriptionTier.SELECT)
            service.activateBoost(member)
            assertEquals(1, activeBoostCount(member))
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE), "the period's units exist first")

            // A refund of last month's order, not the current period's; Google may send it twice.
            refund(token, "refund-old-order", orderId = OLD_ORDER)
            refund(token, "refund-old-order-again", orderId = OLD_ORDER)

            assertEquals("revoked", subscriptionStatus(token), "the revoke itself is unchanged")
            assertEquals(1, activeBoostCount(member), "the included Boost is not ended")
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertTrue(includedWithheld(member) > 0, "withheld, not forfeited: they return with a plan")
            assertTrue(planLost.contains(member), "Travel is still re-checked")
        }

    @Test
    fun anInvalidSyncResultRevokesButDoesNotClawBack() =
        runBlocking<Unit> {
            val member = user()
            val token = playSubscription(member, SubscriptionTier.SELECT)
            service.activateBoost(member)
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE), "the period's units exist first")
            verifier.result = PlayStorePurchaseVerificationResult.Invalid("PURCHASE_NOT_FOUND")

            service.syncDuePlayStoreSubscriptions()

            assertEquals("revoked", subscriptionStatus(token))
            assertEquals(1, activeBoostCount(member), "the included Boost is not ended")
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertTrue(includedWithheld(member) > 0, "withheld, not forfeited")
            assertTrue(planLost.contains(member))
        }

    @Test
    fun aRevokedStateFromGoogleClawsBack() =
        runBlocking<Unit> {
            val member = user()
            val token = playSubscription(member, SubscriptionTier.SELECT)
            service.activateBoost(member)
            assertEquals(1, activeBoostCount(member))
            assertEquals(5, balance(member, PremiumInventoryType.PINEAPPLE_LIKE), "the period's units exist first")
            verifier.result =
                PlayStorePurchaseVerificationResult.Verified(
                    VerifiedPlayStoreSubscriptionPurchase(
                        productId = SubscriptionProductId.PLAY_SELECT_MONTHLY,
                        purchaseToken = token,
                        latestOrderId = LATEST_ORDER,
                        subscriptionState = "SUBSCRIPTION_STATE_REVOKED",
                        acknowledgementState = null,
                        currentPeriodStart = clock.instant().minus(Duration.ofHours(1)),
                        // Google sets a revoked line item's expiry to the revoke time, so it is already past.
                        currentPeriodEnd = clock.instant().minus(Duration.ofMinutes(1)),
                    ),
                )

            service.handlePlayStoreRealTimeDeveloperNotification(
                PlayStoreRtdnEnvelope(
                    messageId = "revoked-state",
                    rawPayload = "{}",
                    notification =
                        PlayStoreDeveloperNotificationDto(
                            packageName = "com.pynapli.app",
                            subscriptionNotification =
                                PlayStoreSubscriptionNotificationDto(
                                    notificationType = 12,
                                    purchaseToken = token,
                                    subscriptionId = SubscriptionProductId.PLAY_SELECT_MONTHLY,
                                ),
                        ),
                ),
            )

            assertEquals("revoked", subscriptionStatus(token))
            assertEquals(0, activeBoostCount(member), "the included Boost ends")
            assertEquals(0, balance(member, PremiumInventoryType.PINEAPPLE_LIKE))
            assertEquals(0, includedWithheld(member), "forfeited")
        }

    // ---- Helpers --------------------------------------------------------------------------------

    private suspend fun refund(
        purchaseToken: String,
        messageId: String,
        orderId: String = LATEST_ORDER,
    ) {
        service.handlePlayStoreRealTimeDeveloperNotification(
            PlayStoreRtdnEnvelope(
                messageId = messageId,
                rawPayload = "{}",
                notification =
                    PlayStoreDeveloperNotificationDto(
                        packageName = "com.pynapli.app",
                        voidedPurchaseNotification =
                            PlayStoreVoidedPurchaseNotificationDto(
                                purchaseToken = purchaseToken,
                                orderId = orderId,
                                productType = 1,
                                refundType = 1,
                            ),
                    ),
            ),
        )
    }

    private suspend fun balance(
        userId: UUID,
        type: String,
    ): Int =
        service
            .getInventory(userId)
            .balances
            .firstOrNull { it.inventoryType == type }
            ?.quantity ?: 0

    private fun user(): UUID {
        val id = UUID.randomUUID()
        update("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        return id
    }

    private fun link(
        userId: UUID,
        linkedUserId: UUID,
        // D3 (RT-5): by default linked longer than the 7-day wait for the partner's included units.
        acceptedAt: Instant = clock.instant().minus(Duration.ofDays(8)),
    ) {
        update(
            "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', ?)",
            UUID.randomUUID(),
            userId,
            linkedUserId,
            Timestamp.from(acceptedAt),
        )
    }

    private fun playSubscription(
        userId: UUID,
        tier: String,
    ): String {
        val token = "refund-token-${UUID.randomUUID()}"
        update(
            """
            INSERT INTO subscriptions (
                id, user_id, platform, external_subscription_id, external_product_id, external_order_id, tier, status,
                current_period_start, current_period_end
            )
            VALUES (?, ?, 'play_store', ?, ?, ?, ?, 'active', ?, ?)
            """.trimIndent(),
            UUID.randomUUID(),
            userId,
            token,
            SubscriptionProductId.PLAY_SELECT_MONTHLY,
            LATEST_ORDER,
            tier,
            Timestamp.from(clock.instant().minus(Duration.ofHours(1))),
            Timestamp.from(clock.instant().plus(Duration.ofDays(30))),
        )
        return token
    }

    private fun buy(
        userId: UUID,
        type: String,
        quantity: Int,
    ) {
        update(
            "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, ?, ?, 'purchase')",
            UUID.randomUUID(),
            userId,
            type,
            quantity,
        )
    }

    private fun purchasedLeft(
        userId: UUID,
        type: String,
    ): Int =
        intQuery(
            "SELECT COALESCE(sum(quantity), 0)::integer FROM premium_inventory WHERE user_id = ? AND inventory_type = ? AND source = 'purchase'",
            userId,
            type,
        )

    private fun includedLeft(
        userId: UUID,
        type: String,
    ): Int =
        intQuery(
            """
            SELECT COALESCE(sum(quantity), 0)::integer FROM premium_inventory
            WHERE user_id = ? AND inventory_type = ? AND allowance_period_start IS NOT NULL AND expires_at > ?
            """.trimIndent(),
            userId,
            type,
            Timestamp.from(clock.instant()),
        )

    private fun includedWithheld(userId: UUID): Int =
        intQuery(
            "SELECT COALESCE(sum(allowance_withheld), 0)::integer FROM premium_inventory WHERE user_id = ? AND allowance_period_start IS NOT NULL",
            userId,
        )

    private fun activeBoostCount(userId: UUID): Int =
        intQuery(
            "SELECT COUNT(*)::integer FROM boost_activations WHERE user_id = ? AND status = 'active' AND ends_at > ?",
            userId,
            Timestamp.from(clock.instant()),
        )

    private fun subscriptionStatus(purchaseToken: String): String =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT status FROM subscriptions WHERE external_subscription_id = ?").use { statement ->
                statement.setString(1, purchaseToken)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    private fun update(
        sql: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private fun intQuery(
        sql: String,
        vararg params: Any,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
}

private const val LATEST_ORDER = "GPA.0000-0000-0000-0002..1"
private const val OLD_ORDER = "GPA.0000-0000-0000-0002..0"

/** A Play verifier whose answer the test sets. */
private class ScriptedPlayStoreVerifier : PlayStorePurchaseVerifier {
    @Volatile
    var result: PlayStorePurchaseVerificationResult = PlayStorePurchaseVerificationResult.VerificationUnavailable

    // SEC-4: Google confirms the void (the voided-purchase RTDN is re-verified before anything is revoked).
    @Volatile
    var voided: PlayStoreVoidedPurchaseLookup = PlayStoreVoidedPurchaseLookup.Voided(orderId = null)

    // Not about the SEC-4 account binding (PlayStoreAccountBindingIntegrationTest).
    override val reportsAccountIdentifiers: Boolean = false

    override suspend fun findVoidedPurchase(
        packageName: String,
        purchaseToken: String,
        orderId: String?,
        voidedSince: Instant,
    ): PlayStoreVoidedPurchaseLookup = voided

    override suspend fun verifySubscriptionPurchase(
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): PlayStorePurchaseVerificationResult = result
}

/** A clock the test moves by hand. */
private class RefundTestClock(
    @Volatile private var now: Instant,
) : Clock() {
    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}
