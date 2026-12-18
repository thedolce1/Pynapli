package com.pynapli.server.subscriptions

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.SubscriptionProductId
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * SUB-0: the Store's `ownSubscription` is the caller's own store subscription that hasn't ended,
 * including one that grants nothing right now (on hold, paused, pending) or that a partner's plan
 * overshadows, so the Store never sells a second, parallel subscription.
 */
class OwnSubscriptionInventoryIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val repository = JdbcSubscriptionRepository(dataSource)

    // Wall clock: the pending-row staleness bound compares against `updated_at = now()`.
    private val clock = Clock.systemUTC()
    private val service = SubscriptionService(repository = repository, clock = clock, entitlementCacheTtl = Duration.ZERO)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun anActiveOwnPlaySubscriptionIsReturnedAsActive() =
        runBlocking<Unit> {
            val member = user()
            insertSubscription(member, SubscriptionTier.SOCIAL, status = "active")

            assertEquals(OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE), service.getInventory(member).ownSubscription)
        }

    @Test
    fun aGracePeriodSubscriptionIsAPaymentIssue() =
        runBlocking<Unit> {
            val member = user()
            insertSubscription(member, SubscriptionTier.SELECT, status = "grace")

            assertEquals(OwnSubscriptionState.PAYMENT_ISSUE, service.getInventory(member).ownSubscription?.state)
        }

    @Test
    fun aHeldPlaySubscriptionGrantsNothingButIsStillReturnedAsAPaymentIssue() =
        runBlocking<Unit> {
            val member = user()
            val now = clock.instant()
            // Google puts a held plan's expiry in the past.
            applyPlayState(member, "SUBSCRIPTION_STATE_ON_HOLD", periodEnd = now.minus(Duration.ofDays(5)))

            assertEquals(SubscriptionTier.FREE, service.getEntitlement(member).tier)
            assertEquals(OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PAYMENT_ISSUE), service.getInventory(member).ownSubscription)
        }

    @Test
    fun aPausedPlaySubscriptionPastItsExpiryIsStillPending() =
        runBlocking<Unit> {
            val member = user()
            applyPlayState(member, "SUBSCRIPTION_STATE_PAUSED", periodEnd = clock.instant().minus(Duration.ofDays(5)))

            assertEquals(SubscriptionTier.FREE, service.getEntitlement(member).tier)
            assertEquals(OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PENDING), service.getInventory(member).ownSubscription)
        }

    @Test
    fun aCancelledPendingPurchaseIsOverWhateverItsDates() =
        runBlocking<Unit> {
            val member = user()
            applyPlayState(member, "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED", periodEnd = clock.instant().plus(Duration.ofDays(25)))

            assertNull(service.getInventory(member).ownSubscription)
        }

    @Test
    fun aPausedOrUnverifiedPendingSubscriptionIsPending() =
        runBlocking<Unit> {
            val paused = user()
            insertSubscription(
                paused,
                SubscriptionTier.SELECT,
                status = "pending",
                externalStatus = "SUBSCRIPTION_STATE_PAUSED",
                endsAt = clock.instant().minus(Duration.ofDays(3)),
            )
            val unverified = user()
            insertSubscription(unverified, SubscriptionTier.SOCIAL, status = "pending", externalStatus = null)

            assertEquals(OwnSubscriptionDto(SubscriptionTier.SELECT, OwnSubscriptionState.PENDING), service.getInventory(paused).ownSubscription)
            assertEquals(OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PENDING), service.getInventory(unverified).ownSubscription)
        }

    @Test
    fun endedSubscriptionsAreNeverReturned() =
        runBlocking<Unit> {
            val member = user()
            insertSubscription(member, SubscriptionTier.SELECT, status = "expired", endsAt = clock.instant().minus(Duration.ofDays(1)))
            insertSubscription(member, SubscriptionTier.SOCIAL, status = "revoked")
            insertSubscription(member, SubscriptionTier.SOCIAL, status = "pending", externalStatus = "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED")
            // An active row past its period is lapsed (the sync hasn't caught up yet): Choose comes back.
            insertSubscription(member, SubscriptionTier.SOCIAL, status = "active", endsAt = clock.instant().minus(Duration.ofHours(1)))

            assertNull(service.getInventory(member).ownSubscription)
        }

    @Test
    fun aStalePendingRowStopsBlockingAfterAHundredDays() =
        runBlocking<Unit> {
            val member = user()
            val id = insertSubscription(member, SubscriptionTier.SOCIAL, status = "pending", externalStatus = null)
            update("UPDATE subscriptions SET updated_at = now() - INTERVAL '101 days' WHERE id = ?", id)

            assertNull(service.getInventory(member).ownSubscription)
        }

    @Test
    fun aPartnerCoveredMemberWhoAlsoPaysSeesTheirOwnSubscription() =
        runBlocking<Unit> {
            val subscriber = user()
            val member = user()
            insertSubscription(subscriber, SubscriptionTier.SELECT, status = "active")
            insertSubscription(member, SubscriptionTier.SOCIAL, status = "active")
            link(beneficiary = member, subscriber = subscriber)

            val entitlement = service.getEntitlement(member)
            assertEquals(EntitlementSource.LINKED_PARTNER_BENEFIT, entitlement.source)
            assertEquals(SubscriptionTier.SELECT, entitlement.tier)
            assertEquals(OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE), service.getInventory(member).ownSubscription)
            // The subscriber's own plan is theirs alone: the partner never sees it as their own.
            assertEquals(SubscriptionTier.SELECT, service.getInventory(subscriber).ownSubscription?.tier)
        }

    @Test
    fun aMemberWithoutAStoreSubscriptionGetsNone() =
        runBlocking<Unit> {
            val subscriber = user()
            val member = user()
            insertSubscription(subscriber, SubscriptionTier.SELECT, status = "active")
            link(beneficiary = member, subscriber = subscriber)
            val devOnly = user()
            insertSubscription(devOnly, SubscriptionTier.SOCIAL, status = "active", platform = "dev")

            assertNull(service.getInventory(member).ownSubscription)
            assertNull(service.getInventory(devOnly).ownSubscription)
        }

    private suspend fun applyPlayState(
        userId: UUID,
        subscriptionState: String,
        periodEnd: Instant,
    ) {
        val now = clock.instant()
        PlayStoreSubscriptionPurchaseApplier(repository = repository, invalidateEntitlement = {}).applyVerifiedPurchase(
            userId = userId,
            tier = SubscriptionTier.SOCIAL,
            purchase =
                VerifiedPlayStoreSubscriptionPurchase(
                    productId = SubscriptionProductId.PLAY_SOCIAL_MONTHLY,
                    purchaseToken = "play-${UUID.randomUUID()}",
                    latestOrderId = "GPA.test",
                    subscriptionState = subscriptionState,
                    acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                    currentPeriodStart = periodEnd.minus(Duration.ofDays(30)),
                    currentPeriodEnd = periodEnd,
                ),
            verifiedAt = now,
        )
    }

    private fun user(): UUID {
        val id = UUID.randomUUID()
        update("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        return id
    }

    private fun insertSubscription(
        userId: UUID,
        tier: String,
        status: String,
        externalStatus: String? = null,
        platform: String = "play_store",
        startsAt: Instant = clock.instant().minus(Duration.ofDays(10)),
        endsAt: Instant = clock.instant().plus(Duration.ofDays(20)),
    ): UUID {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO subscriptions (
                        id, user_id, platform, external_subscription_id, external_status, tier, status,
                        current_period_start, current_period_end
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, id)
                    statement.setObject(2, userId)
                    statement.setString(3, platform)
                    statement.setString(4, "own-$id")
                    statement.setString(5, externalStatus)
                    statement.setString(6, tier)
                    statement.setString(7, status)
                    statement.setTimestamp(8, Timestamp.from(startsAt))
                    statement.setTimestamp(9, Timestamp.from(endsAt))
                    statement.executeUpdate()
                }
        }
        return id
    }

    private fun link(
        beneficiary: UUID,
        subscriber: UUID,
    ) {
        update(
            "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
            UUID.randomUUID(),
            beneficiary,
            subscriber,
        )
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
}
