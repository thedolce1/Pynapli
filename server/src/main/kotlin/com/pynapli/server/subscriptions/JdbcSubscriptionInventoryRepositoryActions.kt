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
                // M2 (RT-2): the row that paid is kept on the Boost, so a refunded plan's Boost can be
                // told from one the member bought separately.
                val consumedInventoryId =
                    consumePremiumInventoryRecordReturningId(userId, "boost", now)
                        ?: return@inTransaction null
                BoostActivationResult(
                    activation = insertBoostActivation(userId, now, duration, consumedInventoryId),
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
                val inventoryId =
                    grantPremiumInventoryRecord(
                        userId = userId,
                        inventoryType = inventoryType,
                        quantity = quantity,
                        source = "purchase",
                        expiresAt = null,
                        now = now,
                    )
                // SEC-4 (#16): the row this purchase credited, so a refund can find and take it back.
                prepareStatement("UPDATE play_store_product_purchases SET inventory_id = ? WHERE purchase_token = ?").use { statement ->
                    statement.setObject(1, inventoryId)
                    statement.setString(2, purchaseToken)
                    statement.executeUpdate()
                }
                ProductPurchaseCredit.Credited
            }
        }

    suspend fun hasCreditedPlayStoreProductPurchase(purchaseToken: String): Boolean =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM play_store_product_purchases WHERE purchase_token = ?)").use { statement ->
                statement.setString(1, purchaseToken)
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }

    /**
     * SEC-4 (#16): a one-time Play purchase was refunded or voided (confirmed with Google first). Takes
     * back the units it credited, once per purchase token:
     *  1. the unspent units of the row it credited (that row is then marked voided, so a rewind or Psync
     *     refund can never put a unit back into it);
     *  2. for a Boost, a Boost still running that was paid from that row is canceled (it counts as one
     *     unit taken back);
     *  3. what is still owed (units already spent) comes out of the member's other purchased units of
     *     the type, newest first. Included plan units, promo, admin and dev grants are never touched;
     *  4. anything still owed is recorded as the deficit; no balance ever goes below zero.
     * A purchase credited before V182 has no row recorded: its row is found by the credit transaction
     * (same user, type, `source = 'purchase'`, created with the purchase row, not claimed by another
     * purchase) and handled as above. If none can be found, step 3 marks every row it drains to zero
     * voided too, so no rewind or Psync refund can put a clawed-back unit back.
     * A repeated notification changes nothing ([ProductPurchaseClawback.AlreadyVoided]).
     */
    suspend fun clawBackPlayStoreProductPurchase(
        purchaseToken: String,
        voidedOrderId: String?,
        now: Instant,
    ): ProductPurchaseClawback =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val purchase =
                    prepareStatement(
                        """
                        SELECT user_id, inventory_type, quantity, inventory_id, voided_at, credited_at
                        FROM play_store_product_purchases
                        WHERE purchase_token = ?
                        FOR UPDATE
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, purchaseToken)
                        statement.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                VoidedProductPurchaseRow(
                                    userId = rs.getObject("user_id", UUID::class.java),
                                    // V92 turned Intro Note units into Pineapple Likes one for one.
                                    inventoryType = rs.getString("inventory_type").let { if (it == "intro_note") "pineapple_like" else it },
                                    quantity = rs.getInt("quantity"),
                                    inventoryId = rs.getObject("inventory_id", UUID::class.java),
                                    alreadyVoided = rs.getTimestamp("voided_at") != null,
                                    creditedAt = rs.getTimestamp("credited_at").toInstant(),
                                )
                            }
                        }
                    } ?: return@inTransaction ProductPurchaseClawback.NotLinked
                if (purchase.alreadyVoided) return@inTransaction ProductPurchaseClawback.AlreadyVoided(purchase.userId)
                // Same lock as Boost activation, so a Boost can't start from these units mid-clawback.
                lockForTransaction(BOOST_ACTIVATION_LOCK_NAMESPACE, purchase.userId.toString())

                var owed = purchase.quantity
                var boostsEnded = 0
                val grantId =
                    purchase.inventoryId
                        ?: findLegacyProductPurchaseGrant(purchase.userId, purchase.inventoryType, purchase.creditedAt)
                grantId?.let { inventoryId ->
                    owed -= takeFromVoidedGrant(inventoryId, owed, now)
                    if (owed > 0 && purchase.inventoryType == com.pynapli.shared.network.dto.PremiumInventoryType.BOOST) {
                        boostsEnded = cancelBoostsPaidFrom(purchase.userId, inventoryId, now)
                        owed -= minOf(owed, boostsEnded)
                    }
                }
                if (owed > 0) {
                    owed -=
                        takeFromOtherPurchasedUnits(
                            userId = purchase.userId,
                            inventoryType = purchase.inventoryType,
                            owed = owed,
                            now = now,
                            voidDrainedRows = grantId == null,
                        )
                }

                prepareStatement(
                    """
                    UPDATE play_store_product_purchases
                    SET voided_at = ?,
                        voided_order_id = ?,
                        clawed_back_units = ?,
                        clawback_deficit = ?,
                        inventory_id = COALESCE(inventory_id, ?)
                    WHERE purchase_token = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, java.sql.Timestamp.from(now))
                    statement.setString(2, voidedOrderId)
                    statement.setInt(3, purchase.quantity - owed)
                    statement.setInt(4, owed)
                    if (grantId == null) statement.setNull(5, java.sql.Types.OTHER) else statement.setObject(5, grantId)
                    statement.setString(6, purchaseToken)
                    statement.executeUpdate()
                }
                ProductPurchaseClawback.ClawedBack(
                    userId = purchase.userId,
                    clawedBackUnits = purchase.quantity - owed,
                    deficit = owed,
                    boostsEnded = boostsEnded,
                )
            }
        }

    /**
     * M2 (RT-2): a store refund or revocation of a subscription. Brings [userId]'s included units up to
     * date for the plan they hold now ([allowances], read after the revocation). For each type the plan
     * no longer includes at all, the period's withheld units are forfeited (counted as spent instead of
     * waiting to come back) and, for Boosts, a running Boost paid from the included allowance ends now. A
     * type the member still holds in part (a refunded Select partner of someone with their own Social)
     * keeps what the remaining plan gives: forfeiting it would take units that plan still pays for.
     * Purchased units and Boosts paid with them are never touched (no `allowance_period_start`).
     * D3 (RT-5): [lostTypes] comes from the plan the member still holds, the linked benefit included,
     * not from [allowances]: a partner still in the 7-day wait keeps the withheld units of a type the
     * pending linked plan includes, so they come back on day 7.
     * Idempotent. Returns how many Boosts were ended.
     */
    suspend fun forfeitIncludedAllowances(
        userId: UUID,
        allowances: List<IncludedAllowance>,
        lostTypes: Set<String>,
        now: Instant,
    ): Int =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                lockForTransaction(BOOST_ACTIVATION_LOCK_NAMESPACE, userId.toString())
                connection.reconcileIncludedAllowances(userId, allowances, now)
                lostTypes.forEach { type -> connection.forfeitWithheldIncludedAllowances(userId, type, now) }
                if (com.pynapli.shared.network.dto.PremiumInventoryType.BOOST in lostTypes) {
                    connection.endIncludedAllowanceBoosts(userId, now)
                } else {
                    0
                }
            }
        }

    /** The members [subscriberUserId]'s subscription covers as their linked partner (2-for-1). */
    suspend fun listLinkedPartnerUserIds(subscriberUserId: UUID): List<UUID> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT upl.user_id
                    FROM user_profile_links upl
                    WHERE upl.linked_user_id = ?
                      AND upl.status = 'active'
                      AND upl.unlinked_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, subscriberUserId)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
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
