package com.pynapli.server.subscriptions

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionRepositoryIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun migrationsCreateSubscriptionFoundationTables() {
        assertTrue(dataSource.tableExists("subscriptions"))
        assertTrue(dataSource.tableExists("entitlements"))
        assertTrue(dataSource.tableExists("linked_partner_benefits"))
        assertTrue(dataSource.tableExists("premium_inventory"))
        assertTrue(dataSource.tableExists("boost_activations"))
        assertTrue(dataSource.tableExists("play_store_rtdn_events"))
        assertTrue(dataSource.columnExists("subscriptions", "external_product_id"))
        assertTrue(dataSource.columnExists("subscriptions", "last_verified_at"))
        assertTrue(dataSource.indexExists("idx_subscriptions_user_active"))
        assertTrue(dataSource.indexExists("idx_subscriptions_play_store_product"))
        assertTrue(dataSource.indexExists("idx_play_store_rtdn_events_purchase_token"))
        assertTrue(dataSource.indexExists("idx_linked_partner_benefits_beneficiary_active"))
        assertTrue(dataSource.indexExists("idx_premium_inventory_user_available"))
        assertTrue(dataSource.indexExists("idx_boost_activations_active_discovery"))
    }

    @Test
    fun ownActiveSubscriptionReturnsHighestPaidTier() =
        runBlocking {
            val user = uuid(101)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            dataSource.insertSubscription(
                userId = user,
                tier = SubscriptionTier.SOCIAL,
                externalId = "social-active",
                startsAt = Instant.parse("2026-05-01T00:00:00Z"),
                endsAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            dataSource.insertSubscription(
                userId = user,
                tier = SubscriptionTier.SELECT,
                externalId = "select-active",
                startsAt = Instant.parse("2026-05-01T00:00:00Z"),
                endsAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            dataSource.insertSubscription(
                userId = user,
                tier = SubscriptionTier.SELECT,
                externalId = "select-expired",
                status = "expired",
                startsAt = Instant.parse("2026-04-01T00:00:00Z"),
                endsAt = Instant.parse("2026-05-01T00:00:00Z"),
            )

            val subscription = JdbcSubscriptionRepository(dataSource).findBestActiveOwnSubscription(user, now)

            assertNotNull(subscription)
            assertEquals(SubscriptionTier.SELECT, subscription.tier)
            assertEquals("active", subscription.status)
        }

    @Test
    fun linkedPartnerSubscriptionRequiresActiveLinkAndActiveSubscription() =
        runBlocking {
            val viewer = uuid(201)
            val partner = uuid(202)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(viewer)
            dataSource.insertUser(partner)
            dataSource.insertSubscription(
                userId = partner,
                tier = SubscriptionTier.SELECT,
                externalId = "partner-select",
                startsAt = Instant.parse("2026-05-01T00:00:00Z"),
                endsAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            val repository = JdbcSubscriptionRepository(dataSource)

            assertNull(repository.findBestActiveLinkedPartnerSubscription(viewer, now))

            dataSource.insertActiveProfileLink(viewer, partner)
            val benefit = repository.findBestActiveLinkedPartnerSubscription(viewer, now)

            assertNotNull(benefit)
            assertEquals(partner, benefit.linkedPartnerUserId)
            assertEquals(SubscriptionTier.SELECT, benefit.subscription.tier)
        }

    @Test
    fun storedEntitlementsReturnBestActiveRecord() =
        runBlocking {
            val user = uuid(301)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            dataSource.insertEntitlement(
                userId = user,
                tier = SubscriptionTier.SOCIAL,
                source = EntitlementSource.PROMO,
                startsAt = Instant.parse("2026-05-01T00:00:00Z"),
                endsAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            dataSource.insertEntitlement(
                userId = user,
                tier = SubscriptionTier.SELECT,
                source = EntitlementSource.ADMIN,
                startsAt = Instant.parse("2026-05-01T00:00:00Z"),
                endsAt = null,
            )
            dataSource.insertEntitlement(
                userId = user,
                tier = SubscriptionTier.SELECT,
                source = EntitlementSource.PROMO,
                status = "expired",
                startsAt = Instant.parse("2026-04-01T00:00:00Z"),
                endsAt = Instant.parse("2026-05-01T00:00:00Z"),
            )

            val entitlement = JdbcSubscriptionRepository(dataSource).findBestActiveStoredEntitlement(user, now)

            assertNotNull(entitlement)
            assertEquals(SubscriptionTier.SELECT, entitlement.tier)
            assertEquals(EntitlementSource.ADMIN, entitlement.source)
        }

    @Test
    fun consumePineappleLikeInventoryDecrementsOneAvailableUnit() =
        runBlocking {
            val user = uuid(402)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            dataSource.insertPremiumInventory(
                userId = user,
                inventoryType = "pineapple_like",
                quantity = 1,
                expiresAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            val repository = JdbcSubscriptionRepository(dataSource)

            assertEquals(true, repository.consumePineappleLikeInventory(user, now))
            assertEquals(false, repository.consumePineappleLikeInventory(user, now))
            assertEquals(0, dataSource.inventoryQuantity(user, "pineapple_like"))
        }

    @Test
    fun premiumInventoryBalancesAggregateAvailableRowsOnly() =
        runBlocking {
            val user = uuid(404)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            dataSource.insertPremiumInventory(
                userId = user,
                inventoryType = "boost",
                quantity = 2,
                expiresAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            dataSource.insertPremiumInventory(
                userId = user,
                inventoryType = "boost",
                quantity = 3,
                expiresAt = null,
            )
            dataSource.insertPremiumInventory(
                userId = user,
                inventoryType = "boost",
                quantity = 7,
                expiresAt = Instant.parse("2026-05-01T00:00:00Z"),
            )
            val repository = JdbcSubscriptionRepository(dataSource)

            val granted =
                repository.grantPremiumInventory(
                    userId = user,
                    inventoryType = "pineapple_like",
                    quantity = 3,
                    source = "dev",
                    expiresAt = Instant.parse("2026-07-01T00:00:00Z"),
                    now = now,
                )
            val balances = repository.listPremiumInventoryBalances(user, now)

            assertNotNull(granted)
            assertEquals("pineapple_like", granted.inventoryType)
            assertEquals(3, granted.quantity)
            assertEquals(listOf("boost", "pineapple_like"), balances.map { it.inventoryType })
            assertEquals(5, balances.first { it.inventoryType == "boost" }.quantity)
            assertEquals(3, balances.first { it.inventoryType == "pineapple_like" }.quantity)
            assertEquals(
                Instant.parse("2026-06-01T00:00:00Z"),
                balances.first { it.inventoryType == "boost" }.nextExpiresAt,
            )
        }

    @Test
    fun activateBoostConsumesInventoryAndKeepsExistingActiveBoost() =
        runBlocking {
            val user = uuid(403)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            dataSource.insertPremiumInventory(
                userId = user,
                inventoryType = "boost",
                quantity = 1,
                expiresAt = Instant.parse("2026-06-01T00:00:00Z"),
            )
            val repository = JdbcSubscriptionRepository(dataSource)

            val first = repository.activateBoost(user, now, java.time.Duration.ofMinutes(30))
            val second = repository.activateBoost(user, now.plusSeconds(60), java.time.Duration.ofMinutes(30))

            assertNotNull(first)
            assertEquals(true, first.consumedInventory)
            assertEquals("boost", first.activation.boostType)
            assertEquals(now.plusSeconds(1_800), first.activation.endsAt)
            assertNotNull(second)
            assertEquals(false, second.consumedInventory)
            assertEquals(first.activation.activationId, second.activation.activationId)
            assertEquals(0, dataSource.inventoryQuantity(user, "boost"))
            // The running Boost is visible (for the app's countdown) until it ends.
            assertEquals(first.activation.activationId, repository.findActiveBoost(user, now.plusSeconds(600))?.activationId)
            assertEquals(null, repository.findActiveBoost(user, now.plusSeconds(1_801)))
        }

    @Test
    fun devSubscriptionPurchaseUpsertActivatesAndRefreshesExistingDevRecord() =
        runBlocking {
            val user = uuid(405)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            dataSource.insertUser(user)
            val repository = JdbcSubscriptionRepository(dataSource)

            val first =
                repository.upsertDevSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_select_monthly",
                    tier = SubscriptionTier.SELECT,
                    startsAt = now,
                    endsAt = Instant.parse("2026-06-06T12:00:00Z"),
                )
            val refreshed =
                repository.upsertDevSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_select_monthly",
                    tier = SubscriptionTier.SELECT,
                    startsAt = now.plusSeconds(60),
                    endsAt = Instant.parse("2026-07-06T12:00:00Z"),
                )
            val active = repository.findBestActiveOwnSubscription(user, now.plusSeconds(90))

            assertEquals(first.subscriptionId, refreshed.subscriptionId)
            assertEquals(SubscriptionTier.SELECT, refreshed.tier)
            assertEquals("active", refreshed.status)
            assertEquals(Instant.parse("2026-07-06T12:00:00Z"), refreshed.currentPeriodEnd)
            assertNotNull(active)
            assertEquals(refreshed.subscriptionId, active.subscriptionId)
        }

    @Test
    fun verifiedPlayStorePurchasePersistsMetadataAndActivatesSubscription() =
        runBlocking {
            val user = uuid(501)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            val purchaseToken = "play-store-token-501"
            dataSource.insertUser(user)
            val repository = JdbcSubscriptionRepository(dataSource)

            val record =
                repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_select_monthly",
                    purchaseToken = purchaseToken,
                    orderId = "GPA.501",
                    tier = SubscriptionTier.SELECT,
                    status = "active",
                    externalStatus = "SUBSCRIPTION_STATE_ACTIVE",
                    acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                    acknowledgedAt = now,
                    currentPeriodStart = now,
                    currentPeriodEnd = Instant.parse("2026-06-06T12:00:00Z"),
                    verifiedAt = now,
                )
            val active = repository.findBestActiveOwnSubscription(user, now.plusSeconds(1))

            assertEquals("active", record.status)
            assertNotNull(active)
            assertEquals(SubscriptionTier.SELECT, active.tier)
            val metadata = dataSource.subscriptionMetadata(purchaseToken)
            assertEquals("pynapli_select_monthly", metadata["external_product_id"])
            assertEquals("GPA.501", metadata["external_order_id"])
            assertEquals("SUBSCRIPTION_STATE_ACTIVE", metadata["external_status"])
            assertEquals("ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED", metadata["acknowledgement_state"])

            val due =
                repository.listPlayStoreSubscriptionsDueForVerification(
                    staleBefore = now.minusSeconds(60),
                    renewalWindowEnd = Instant.parse("2026-06-07T00:00:00Z"),
                    limit = 10,
                )
            assertEquals(1, due.size)
            assertEquals(user, due.single().userId)
            assertEquals("pynapli_select_monthly", due.single().productId)
            assertEquals(SubscriptionTier.SELECT, due.single().tier)
            assertEquals(purchaseToken, due.single().purchaseToken)
        }

    @Test
    fun suspendedPlansFollowTheStaleCadenceAndNeverStarveARenewal() =
        runBlocking {
            // SUB-0: on hold / paused plans are stored 'pending' with an expiry in the past. More of them
            // than the batch size must not crowd out an active plan inside the renewal lookahead, and a
            // freshly verified one is not due again until it goes stale.
            val now = Instant.parse("2026-05-06T12:00:00Z")
            val repository = JdbcSubscriptionRepository(dataSource)
            val suspendedStates =
                listOf(
                    "SUBSCRIPTION_STATE_ON_HOLD",
                    "SUBSCRIPTION_STATE_PAUSED",
                    "SUBSCRIPTION_STATE_ON_HOLD",
                    "SUBSCRIPTION_STATE_PAUSED",
                )
            suspendedStates.forEachIndexed { index, state ->
                val user = uuid(510 + index)
                dataSource.insertUser(user)
                repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_social_monthly",
                    purchaseToken = "play-store-token-suspended-$index",
                    orderId = "GPA.51$index",
                    tier = SubscriptionTier.SOCIAL,
                    status = "pending",
                    externalStatus = state,
                    acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                    acknowledgedAt = now.minusSeconds(86_400),
                    currentPeriodStart = now.minusSeconds(40L * 86_400),
                    currentPeriodEnd = now.minusSeconds(86_400),
                    // Verified long ago: stale, so they are due, but they must rank after the renewal.
                    verifiedAt = now.minusSeconds(86_400),
                )
            }
            val activeUser = uuid(520)
            dataSource.insertUser(activeUser)
            repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                userId = activeUser,
                productId = "pynapli_select_monthly",
                purchaseToken = "play-store-token-renewing",
                orderId = "GPA.520",
                tier = SubscriptionTier.SELECT,
                status = "active",
                externalStatus = "SUBSCRIPTION_STATE_ACTIVE",
                acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                acknowledgedAt = now,
                currentPeriodStart = now.minusSeconds(29L * 86_400),
                currentPeriodEnd = now.plusSeconds(3_600),
                // Verified just now: due only because it renews inside the lookahead.
                verifiedAt = now,
            )

            val firstBatch =
                repository.listPlayStoreSubscriptionsDueForVerification(
                    staleBefore = now.minusSeconds(3_600),
                    renewalWindowEnd = now.plusSeconds(2L * 3_600),
                    limit = 3,
                )
            assertEquals(3, firstBatch.size)
            assertEquals("play-store-token-renewing", firstBatch.first().purchaseToken)

            // Once re-verified (still suspended), they are not due again until they go stale.
            suspendedStates.forEachIndexed { index, state ->
                repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                    userId = uuid(510 + index),
                    productId = "pynapli_social_monthly",
                    purchaseToken = "play-store-token-suspended-$index",
                    orderId = "GPA.51$index",
                    tier = SubscriptionTier.SOCIAL,
                    status = "pending",
                    externalStatus = state,
                    acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                    acknowledgedAt = now.minusSeconds(86_400),
                    currentPeriodStart = now.minusSeconds(40L * 86_400),
                    currentPeriodEnd = now.minusSeconds(86_400),
                    verifiedAt = now,
                )
            }
            val nextTick =
                repository.listPlayStoreSubscriptionsDueForVerification(
                    staleBefore = now.minusSeconds(3_600),
                    renewalWindowEnd = now.plusSeconds(2L * 3_600),
                    limit = 10,
                )
            assertEquals(listOf("play-store-token-renewing"), nextTick.map { it.purchaseToken })

            // An unverified claim (parked while Google was unavailable) is still due every tick, first.
            val claimant = uuid(521)
            dataSource.insertUser(claimant)
            repository.upsertPendingPlayStoreSubscriptionPurchase(
                userId = claimant,
                productId = "pynapli_social_monthly",
                purchaseToken = "play-store-token-unverified",
                tier = SubscriptionTier.SOCIAL,
                now = now,
            )
            val withClaim =
                repository.listPlayStoreSubscriptionsDueForVerification(
                    staleBefore = now.minusSeconds(3_600),
                    renewalWindowEnd = now.plusSeconds(2L * 3_600),
                    limit = 10,
                )
            assertEquals(
                listOf("play-store-token-unverified", "play-store-token-renewing"),
                withClaim.map { it.purchaseToken },
            )
        }

    @Test
    fun anUnverifiedResubmissionNeverRelabelsAVerifiedActivePurchase() =
        runBlocking {
            // SEC-4 (#17): a Social subscriber resubmits their token as Select while Google is
            // unavailable. The pending upsert must not move the verified row's tier or product.
            val user = uuid(502)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            val purchaseToken = "play-store-token-502"
            dataSource.insertUser(user)
            val repository = JdbcSubscriptionRepository(dataSource)
            repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                userId = user,
                productId = "pynapli_social_monthly",
                purchaseToken = purchaseToken,
                orderId = "GPA.502",
                tier = SubscriptionTier.SOCIAL,
                status = "active",
                externalStatus = "SUBSCRIPTION_STATE_ACTIVE",
                acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                acknowledgedAt = now,
                currentPeriodStart = now,
                currentPeriodEnd = Instant.parse("2026-06-06T12:00:00Z"),
                verifiedAt = now,
            )

            val pending =
                repository.upsertPendingPlayStoreSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_select_monthly",
                    purchaseToken = purchaseToken,
                    tier = SubscriptionTier.SELECT,
                    now = now.plusSeconds(60),
                )

            assertEquals(SubscriptionTier.SOCIAL, pending.tier)
            assertEquals("active", pending.status)
            assertEquals("pynapli_social_monthly", dataSource.subscriptionMetadata(purchaseToken)["external_product_id"])
            assertEquals(SubscriptionTier.SOCIAL, repository.findBestActiveOwnSubscription(user, now.plusSeconds(120))?.tier)
        }

    @Test
    fun anUnverifiedResubmissionOfALapsedPurchaseParksItPendingWithoutEntitlement() =
        runBlocking {
            val user = uuid(503)
            val now = Instant.parse("2026-05-06T12:00:00Z")
            val purchaseToken = "play-store-token-503"
            dataSource.insertUser(user)
            val repository = JdbcSubscriptionRepository(dataSource)
            repository.upsertVerifiedPlayStoreSubscriptionPurchase(
                userId = user,
                productId = "pynapli_social_monthly",
                purchaseToken = purchaseToken,
                orderId = "GPA.503",
                tier = SubscriptionTier.SOCIAL,
                status = "expired",
                externalStatus = "SUBSCRIPTION_STATE_EXPIRED",
                acknowledgementState = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                acknowledgedAt = now,
                currentPeriodStart = now.minusSeconds(86_400),
                currentPeriodEnd = now.minusSeconds(60),
                verifiedAt = now,
            )

            val pending =
                repository.upsertPendingPlayStoreSubscriptionPurchase(
                    userId = user,
                    productId = "pynapli_select_monthly",
                    purchaseToken = purchaseToken,
                    tier = SubscriptionTier.SELECT,
                    now = now,
                )

            assertEquals("pending", pending.status)
            assertNull(repository.findBestActiveOwnSubscription(user, now.plusSeconds(1)))
        }

    @Test
    fun playStoreRtdnEventsAreDeduplicatedAndStatusTracked() =
        runBlocking {
            val repository = JdbcSubscriptionRepository(dataSource)
            val event =
                PlayStoreRtdnEventInsert(
                    messageId = "rtdn-message-501",
                    packageName = "com.pynapli.app",
                    eventType = "subscription",
                    notificationType = 2,
                    purchaseToken = "play-store-token-rtdn",
                    productId = "pynapli_select_monthly",
                    eventTime = Instant.parse("2026-05-06T12:00:00Z"),
                    rawPayload = """{"packageName":"com.pynapli.app"}""",
                )

            assertEquals(true, repository.insertPlayStoreRtdnEvent(event))
            assertEquals(false, repository.insertPlayStoreRtdnEvent(event))

            // A delivery whose verification was unavailable asked for a retry: the redelivery is
            // processed again (it used to be answered "duplicate" and lost for good).
            repository.updatePlayStoreRtdnEventStatus(event.messageId, "retry", "RTDN_VERIFICATION_UNAVAILABLE")
            assertEquals(true, repository.insertPlayStoreRtdnEvent(event))
            // ...and while that attempt runs, another redelivery is still a duplicate.
            assertEquals(false, repository.insertPlayStoreRtdnEvent(event))

            // An attempt that died mid-way (still 'received' minutes later) is picked up again.
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement("UPDATE play_store_rtdn_events SET updated_at = now() - INTERVAL '5 minutes' WHERE message_id = ?")
                    .use {
                        it.setString(1, event.messageId)
                        it.executeUpdate()
                    }
            }
            assertEquals(true, repository.insertPlayStoreRtdnEvent(event))

            // A processed event never runs twice.
            repository.updatePlayStoreRtdnEventStatus(event.messageId, "processed")
            assertEquals(false, repository.insertPlayStoreRtdnEvent(event))
            repository.updatePlayStoreRtdnEventStatus("rtdn-message-501", "processed", null)

            val status = dataSource.rtdnEventStatus("rtdn-message-501")
            assertEquals("processed", status)
        }

    @Test
    fun adminStoredEntitlementGrantAndRevokeAreAudited() =
        runBlocking {
            val user = uuid(601)
            val now = Instant.parse("2026-05-07T12:00:00Z")
            dataSource.insertUser(user)
            val repository = JdbcSubscriptionRepository(dataSource)

            val granted =
                repository.grantStoredEntitlement(
                    userId = user,
                    tier = SubscriptionTier.SELECT,
                    source = EntitlementSource.ADMIN,
                    startsAt = now,
                    endsAt = Instant.parse("2026-06-07T12:00:00Z"),
                    actorId = "billing-ops",
                    reason = "launch support",
                )

            assertNotNull(granted)
            assertEquals("active", granted.status)
            assertEquals(SubscriptionTier.SELECT, repository.findBestActiveStoredEntitlement(user, now.plusSeconds(1))?.tier)
            assertEquals(1, dataSource.adminAuditCount("subscription_entitlement.grant", granted.entitlementId))

            val revoked =
                repository.revokeStoredEntitlement(
                    entitlementId = granted.entitlementId,
                    actorId = "billing-ops",
                    reason = "support correction",
                )

            assertNotNull(revoked)
            assertEquals("revoked", revoked.status)
            assertNull(repository.findBestActiveStoredEntitlement(user, now.plusSeconds(1)))
            assertEquals(1, dataSource.adminAuditCount("subscription_entitlement.revoke", granted.entitlementId))
        }

    private fun DataSource.insertUser(userId: UUID) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO users (id, status)
                    VALUES (?, 'active')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.insertActiveProfileLink(
        userId: UUID,
        linkedUserId: UUID,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO user_profile_links (
                        id,
                        user_id,
                        linked_user_id,
                        status,
                        accepted_at
                    )
                    VALUES (?, ?, ?, 'active', now())
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, userId)
                    statement.setObject(3, linkedUserId)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.insertSubscription(
        userId: UUID,
        tier: String,
        externalId: String,
        status: String = "active",
        startsAt: Instant,
        endsAt: Instant,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO subscriptions (
                        id,
                        user_id,
                        platform,
                        external_subscription_id,
                        tier,
                        status,
                        current_period_start,
                        current_period_end
                    )
                    VALUES (?, ?, 'dev', ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, userId)
                    statement.setString(3, externalId)
                    statement.setString(4, tier)
                    statement.setString(5, status)
                    statement.setTimestamp(6, Timestamp.from(startsAt))
                    statement.setTimestamp(7, Timestamp.from(endsAt))
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.insertEntitlement(
        userId: UUID,
        tier: String,
        source: String,
        status: String = "active",
        sourceId: UUID? = null,
        startsAt: Instant,
        endsAt: Instant?,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO entitlements (
                        id,
                        user_id,
                        tier,
                        source,
                        source_id,
                        starts_at,
                        ends_at,
                        status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, userId)
                    statement.setString(3, tier)
                    statement.setString(4, source)
                    if (sourceId == null) {
                        statement.setNull(5, Types.OTHER)
                    } else {
                        statement.setObject(5, sourceId)
                    }
                    statement.setTimestamp(6, Timestamp.from(startsAt))
                    if (endsAt == null) {
                        statement.setNull(7, Types.TIMESTAMP_WITH_TIMEZONE)
                    } else {
                        statement.setTimestamp(7, Timestamp.from(endsAt))
                    }
                    statement.setString(8, status)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.insertPremiumInventory(
        userId: UUID,
        inventoryType: String,
        quantity: Int,
        expiresAt: Instant?,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO premium_inventory (
                        id,
                        user_id,
                        inventory_type,
                        quantity,
                        source,
                        expires_at
                    )
                    VALUES (?, ?, ?, ?, 'dev', ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, userId)
                    statement.setString(3, inventoryType)
                    statement.setInt(4, quantity)
                    if (expiresAt == null) {
                        statement.setNull(5, Types.TIMESTAMP_WITH_TIMEZONE)
                    } else {
                        statement.setTimestamp(5, Timestamp.from(expiresAt))
                    }
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.inventoryQuantity(
        userId: UUID,
        inventoryType: String,
    ): Int =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COALESCE(sum(quantity), 0)::integer
                    FROM premium_inventory
                    WHERE user_id = ?
                      AND inventory_type = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setString(2, inventoryType)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }

    private fun DataSource.tableExists(tableName: String): Boolean =
        connection.use { connection ->
            connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { statement ->
                statement.setString(1, tableName)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    private fun DataSource.indexExists(indexName: String): Boolean =
        connection.use { connection ->
            connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { statement ->
                statement.setString(1, indexName)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    private fun DataSource.columnExists(
        tableName: String,
        columnName: String,
    ): Boolean =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM information_schema.columns
                        WHERE table_name = ?
                          AND column_name = ?
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, tableName)
                    statement.setString(2, columnName)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getBoolean(1)
                    }
                }
        }

    private fun DataSource.subscriptionMetadata(purchaseToken: String): Map<String, String?> =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT external_product_id,
                           external_order_id,
                           external_status,
                           acknowledgement_state
                    FROM subscriptions
                    WHERE platform = 'play_store'
                      AND external_subscription_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, purchaseToken)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        mapOf(
                            "external_product_id" to rs.getString("external_product_id"),
                            "external_order_id" to rs.getString("external_order_id"),
                            "external_status" to rs.getString("external_status"),
                            "acknowledgement_state" to rs.getString("acknowledgement_state"),
                        )
                    }
                }
        }

    private fun DataSource.rtdnEventStatus(messageId: String): String? =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT processing_status
                    FROM play_store_rtdn_events
                    WHERE message_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, messageId)
                    statement.executeQuery().use { rs ->
                        if (rs.next()) rs.getString("processing_status") else null
                    }
                }
        }

    private fun DataSource.adminAuditCount(
        action: String,
        targetId: UUID,
    ): Int =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT count(*)::integer
                    FROM admin_audit_log
                    WHERE action = ?
                      AND target_type = 'entitlement'
                      AND target_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, action)
                    statement.setObject(2, targetId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
}

private fun uuid(value: Int): UUID = UUID.fromString("00000000-0000-0000-0000-${value.toString().padStart(12, '0')}")
