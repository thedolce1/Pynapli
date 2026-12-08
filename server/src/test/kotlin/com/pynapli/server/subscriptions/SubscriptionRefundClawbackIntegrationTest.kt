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
 * RT-2 (red team M2): a store refund or revocation of a subscription takes back what it granted and
 * was not yet spent. The subscriber's and the covered partner's unspent included units are forfeited
 * for the period, a running Boost paid from the included allowance ends, purchased units and a Boost
 * bought separately stand, Travel is ended (onPlanLost), and a repeated notification changes nothing.
 */
class SubscriptionRefundClawbackIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val clock = RefundTestClock(Instant.parse("2026-11-02T10:00:00Z"))
    private val planLost = mutableListOf<UUID>()
    private val service =
        SubscriptionService(
            repository = JdbcSubscriptionRepository(dataSource),
            clock = clock,
            entitlementCacheTtl = Duration.ZERO,
            onPlanLost = { userIds -> planLost.addAll(userIds) },
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        planLost.clear()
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

    // ---- Helpers --------------------------------------------------------------------------------

    private suspend fun refund(
        purchaseToken: String,
        messageId: String,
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
                                orderId = "GPA.0000-0000-0000-0002",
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
    ) {
        update(
            "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
            UUID.randomUUID(),
            userId,
            linkedUserId,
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
                id, user_id, platform, external_subscription_id, external_product_id, tier, status,
                current_period_start, current_period_end
            )
            VALUES (?, ?, 'play_store', ?, ?, ?, 'active', ?, ?)
            """.trimIndent(),
            UUID.randomUUID(),
            userId,
            token,
            SubscriptionProductId.PLAY_SELECT_MONTHLY,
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
