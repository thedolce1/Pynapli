package com.pynapli.server.subscriptions

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.db.withConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSubscriptionInventoryRepositoryActions(
    private val dataSource: DataSource,
) {
    suspend fun consumePineappleLikeInventory(
        userId: UUID,
        now: Instant,
    ): Boolean = consumePineappleLikeInventoryReturningId(userId, now) != null

    suspend fun consumePineappleLikeInventoryReturningId(
        userId: UUID,
        now: Instant,
    ): UUID? =
        dataSource.withConnection { connection ->
            connection.consumePremiumInventoryRecordReturningId(userId, "pineapple_like", now)
        }

    /** Grants (or withholds) the plan's included units, then spends one, in one transaction. */
    suspend fun consumePineappleLikeInventoryReturningId(
        userId: UUID,
        now: Instant,
        includedAllowance: IncludedAllowance,
    ): UUID? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                connection.reconcileIncludedAllowances(userId, listOf(includedAllowance), now)
                connection.consumePremiumInventoryRecordReturningId(userId, "pineapple_like", now)
            }
        }

    suspend fun reconcileIncludedAllowances(
        userId: UUID,
        allowances: List<IncludedAllowance>,
        now: Instant,
    ) {
        if (allowances.isEmpty()) return
        dataSource.withConnection { connection ->
            connection.inTransaction { connection.reconcileIncludedAllowances(userId, allowances, now) }
        }
    }

    suspend fun refundInventoryById(
        inventoryId: UUID,
        now: Instant,
    ): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.refundPremiumInventoryRecord(inventoryId, now) }
        }

    suspend fun listPremiumInventoryBalances(
        userId: UUID,
        now: Instant,
    ): List<PremiumInventoryBalanceRecord> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.listPremiumInventoryBalances(userId, now) }
        }

    suspend fun grantPremiumInventory(
        userId: UUID,
        inventoryType: String,
        quantity: Int,
        source: String,
        expiresAt: Instant?,
        now: Instant,
    ): PremiumInventoryBalanceRecord? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                grantPremiumInventoryRecord(
                    userId = userId,
                    inventoryType = inventoryType,
                    quantity = quantity,
                    source = source,
                    expiresAt = expiresAt,
                    now = now,
                )
                listPremiumInventoryBalanceRecord(userId, inventoryType, now)
            }
        }

    suspend fun activateBoost(
        userId: UUID,
        now: Instant,
        duration: Duration,
        includedAllowance: IncludedAllowance? = null,
    ): BoostActivationResult? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // With no Boost running, the FOR UPDATE below has no row to lock, so a double tap
                // would let both requests spend and start one. Serialise activations per user.
                lockForTransaction(BOOST_ACTIVATION_LOCK_NAMESPACE, userId.toString())
                // A Boost that ran out still says 'active' until something moves it; move it now so
                // the one-active-Boost index (V101) admits the next one.
                expireLapsedBoostActivations(userId, now)
                findActiveBoostActivation(userId, now)?.let { active ->
                    return@inTransaction BoostActivationResult(
                        activation = active,
                        consumedInventory = false,
                    )
                }
                // The plan's monthly Boost, granted (once per period) or withheld before the spend,
                // under the same lock, so it is spent ahead of purchased Boosts.
                includedAllowance?.let { connection.reconcileIncludedAllowances(userId, listOf(it), now) }
                if (!consumePremiumInventoryRecord(userId, "boost", now)) {
                    return@inTransaction null
                }
                BoostActivationResult(
                    activation = insertBoostActivation(userId, now, duration),
                    consumedInventory = true,
                )
            }
        }

    suspend fun creditPlayStoreProductPurchase(
        purchaseToken: String,
        userId: UUID,
        productId: String,
        orderId: String?,
        inventoryType: String,
        quantity: Int,
        now: Instant,
    ): ProductPurchaseCredit =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val inserted =
                    prepareStatement(
                        """
                        INSERT INTO play_store_product_purchases (purchase_token, user_id, product_id, order_id, inventory_type, quantity)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (purchase_token) DO NOTHING
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, purchaseToken)
                        statement.setObject(2, userId)
                        statement.setString(3, productId)
                        statement.setString(4, orderId)
                        statement.setString(5, inventoryType)
                        statement.setInt(6, quantity)
                        statement.executeUpdate() > 0
                    }
                if (!inserted) {
                    val owner =
                        prepareStatement("SELECT user_id FROM play_store_product_purchases WHERE purchase_token = ?").use { statement ->
                            statement.setString(1, purchaseToken)
                            statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
                        }
                    return@inTransaction if (owner == userId) ProductPurchaseCredit.AlreadyCredited else ProductPurchaseCredit.OwnedByAnotherAccount
                }
                grantPremiumInventoryRecord(
                    userId = userId,
                    inventoryType = inventoryType,
                    quantity = quantity,
                    source = "purchase",
                    expiresAt = null,
                    now = now,
                )
                ProductPurchaseCredit.Credited
            }
        }

    suspend fun findActiveBoost(
        userId: UUID,
        now: Instant,
    ): BoostActivationRecord? = dataSource.withConnection { connection -> connection.findActiveBoostActivation(userId, now) }

    // Lapsed Boosts stay 'active' until the next activation expires them, so any non-canceled row
    // counts; canceled rows are V101's duplicates. Indexed by idx_boost_activations_user_ends (V132).
    // A quarantined or terminated booster never gets the unlock (RiskPolicyService's
    // SOCIAL_ACTION_RESTRICTED_TIERS), even for a Boost started before the restriction.
    suspend fun hasBoostUnlockingViewedMe(
        userId: UUID,
        now: Instant,
        afterEnd: Duration,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM boost_activations boost
                        LEFT JOIN account_risk_states risk
                          ON risk.user_id = boost.user_id
                        WHERE boost.user_id = ?
                          AND boost.status <> 'canceled'
                          AND boost.starts_at <= ?
                          AND boost.ends_at > ?
                          AND COALESCE(risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, java.sql.Timestamp.from(now))
                    statement.setTimestamp(3, java.sql.Timestamp.from(now.minus(afterEnd)))
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }

    private suspend fun consumePremiumInventory(
        userId: UUID,
        inventoryType: String,
        now: Instant,
    ): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.consumePremiumInventoryRecord(userId, inventoryType, now) }
        }
}

private const val BOOST_ACTIVATION_LOCK_NAMESPACE = "boost-activation"
