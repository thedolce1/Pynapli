package com.pynapli.server.subscriptions

import com.pynapli.shared.network.dto.EntitlementSource
import java.time.Duration
import java.time.Instant
import java.util.UUID

interface SubscriptionRepository {
    suspend fun findBestActiveEntitlement(
        userId: UUID,
        now: Instant,
    ): ActiveEntitlementRecord? =
        listOfNotNull(
            findBestActiveOwnSubscription(userId, now)?.toActiveEntitlementRecord(),
            findBestActiveStoredEntitlement(userId, now)?.toActiveEntitlementRecord(),
            findBestActiveLinkedPartnerSubscription(userId, now)?.toActiveEntitlementRecord(),
        ).maxWithOrNull(activeEntitlementComparator())

    /**
     * D3 (RT-5): the best entitlement from [userId]'s own subscription or a stored (admin/promo) grant,
     * leaving out the linked-partner benefit. The included allowance falls back to this while the
     * partner link is younger than [IncludedAllowancePlan.PARTNER_ALLOWANCE_DELAY].
     */
    suspend fun findBestOwnOrStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): ActiveEntitlementRecord? =
        listOfNotNull(
            findBestActiveOwnSubscription(userId, now)?.toActiveEntitlementRecord(),
            findBestActiveStoredEntitlement(userId, now)?.toActiveEntitlementRecord(),
        ).maxWithOrNull(activeEntitlementComparator())

    /**
     * D3 (RT-5): when [userId]'s active partner link last activated (`COALESCE(accepted_at, created_at)`
     * of their own directed row; every accept rewrites `accepted_at`). Null without an active link.
     * Default: null (test stubs without a database), which never delays anything.
     */
    suspend fun findActivePartnerLinkActivatedAt(userId: UUID): Instant? = null

    suspend fun findBestActiveOwnSubscription(
        userId: UUID,
        now: Instant,
    ): SubscriptionRecord?

    /**
     * SUB-0: [userId]'s own store subscription (Google Play or the App Store) that hasn't ended:
     * active or in grace within its period, or pending (a pending payment, on hold, paused, or not
     * verified yet). Expired, revoked and refunded rows never count. Unlike the entitlement this
     * includes plans that grant nothing right now, so the Store never sells a second subscription.
     * Default: null (test stubs without a database).
     */
    suspend fun findOwnUnendedStoreSubscription(
        userId: UUID,
        now: Instant,
    ): OwnStoreSubscriptionRecord? = null

    suspend fun findBestActiveLinkedPartnerSubscription(
        userId: UUID,
        now: Instant,
    ): LinkedPartnerSubscriptionRecord?

    suspend fun findBestActiveStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): StoredEntitlementRecord?

    suspend fun listStoredEntitlementsForUser(
        userId: UUID,
        limit: Int,
    ): List<StoredEntitlementRecord> = emptyList()

    /** SEC-2: audits an admin viewing [userId]'s entitlement history (who pays is sensitive). */
    suspend fun recordEntitlementListAudit(
        actorId: String,
        userId: UUID,
        reason: String,
    ) {}

    /** SEC-2: audits an admin starting a manual Play Store sync of up to [limit] subscriptions. */
    suspend fun recordPlayStoreSyncAudit(
        actorId: String,
        reason: String,
        limit: Int,
    ) {}

    suspend fun grantStoredEntitlement(
        userId: UUID,
        tier: String,
        source: String,
        startsAt: Instant,
        endsAt: Instant?,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? = null

    suspend fun revokeStoredEntitlement(
        entitlementId: UUID,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? = null

    suspend fun consumePineappleLikeInventory(
        userId: UUID,
        now: Instant,
    ): Boolean = false

    /**
     * Variant of `consumePineappleLikeInventory` that returns the `premium_inventory.id`
     * of the row decremented (or null if none was available). Lets the Pineapple Like
     * rewind path refund the exact row atomically (`refundInventoryById`). Default
     * impl falls back to the Boolean method so unrelated test stubs keep compiling.
     */
    suspend fun consumePineappleLikeInventoryReturningId(
        userId: UUID,
        now: Instant,
    ): UUID? = if (consumePineappleLikeInventory(userId, now)) UUID.randomUUID() else null

    /**
     * Increment a specific `premium_inventory` row's quantity by 1. Used by the
     * Pineapple Like rewind path to refund the exact row that was decremented when
     * the action was originally recorded. Returns true if the row was updated.
     */
    suspend fun refundInventoryById(
        inventoryId: UUID,
        now: Instant,
    ): Boolean = false

    suspend fun listPremiumInventoryBalances(
        userId: UUID,
        now: Instant,
    ): List<PremiumInventoryBalanceRecord> = emptyList()

    suspend fun grantPremiumInventory(
        userId: UUID,
        inventoryType: String,
        quantity: Int,
        source: String,
        expiresAt: Instant?,
        now: Instant,
    ): PremiumInventoryBalanceRecord? = null

    suspend fun activateBoost(
        userId: UUID,
        now: Instant,
        duration: Duration,
    ): BoostActivationResult? = null

    /**
     * Grants (once per period), tops up or withholds the plan's included units of each of
     * [allowances] (MONETIZATION_SPEC "Included allowances"). Runs before anything reads or spends
     * the balance. Default: nothing is included (test stubs without a database).
     */
    suspend fun reconcileIncludedAllowances(
        userId: UUID,
        allowances: List<IncludedAllowance>,
        now: Instant,
    ) = Unit

    /**
     * [consumePineappleLikeInventoryReturningId] after bringing the plan's included Pineapple Likes up
     * to date, so included units are spent before purchased ones. The JDBC repository does both in
     * one transaction.
     */
    suspend fun consumePineappleLikeInventoryReturningId(
        userId: UUID,
        now: Instant,
        includedAllowance: IncludedAllowance,
    ): UUID? {
        reconcileIncludedAllowances(userId, listOf(includedAllowance), now)
        return consumePineappleLikeInventoryReturningId(userId, now)
    }

    /** [activateBoost] that can spend the plan's included monthly Boost (granted under the activation lock). */
    suspend fun activateBoost(
        userId: UUID,
        now: Instant,
        duration: Duration,
        includedAllowance: IncludedAllowance,
    ): BoostActivationResult? {
        reconcileIncludedAllowances(userId, listOf(includedAllowance), now)
        return activateBoost(userId, now, duration)
    }

    /**
     * M2 (RT-2): after a store refund or revocation, reconciles [userId]'s included units to the plan
     * they hold now ([allowances]) and forfeits this period's withheld units of [lostTypes] (types the
     * plan they still hold no longer includes at all); ends a running Boost paid from the included
     * allowance when Boosts are lost. Purchased units stand. Returns how many Boosts were ended.
     * Default: nothing (test stubs without a database).
     */
    suspend fun forfeitIncludedAllowances(
        userId: UUID,
        allowances: List<IncludedAllowance>,
        lostTypes: Set<String>,
        now: Instant,
    ): Int = 0

    /** Members covered by [subscriberUserId]'s subscription as their linked partner. Default: none. */
    suspend fun listLinkedPartnerUserIds(subscriberUserId: UUID): List<UUID> = emptyList()

    /** Credits a one-time Play purchase once per purchase token (see V88). */
    suspend fun creditPlayStoreProductPurchase(
        purchaseToken: String,
        userId: UUID,
        productId: String,
        orderId: String?,
        inventoryType: String,
        quantity: Int,
        now: Instant,
    ): ProductPurchaseCredit = ProductPurchaseCredit.AlreadyCredited

    /** SEC-4 (#16): true when a one-time Play purchase with this token was credited. Default: false (stubs). */
    suspend fun hasCreditedPlayStoreProductPurchase(purchaseToken: String): Boolean = false

    /** SEC-4 (#16): takes back a voided one-time purchase's units, once per token. Default: not linked (stubs). */
    suspend fun clawBackPlayStoreProductPurchase(
        purchaseToken: String,
        voidedOrderId: String?,
        now: Instant,
    ): ProductPurchaseClawback = ProductPurchaseClawback.NotLinked

    /** The Boost running right now, if any (so the app can show its countdown after a restart). */
    suspend fun findActiveBoost(
        userId: UUID,
        now: Instant,
    ): BoostActivationRecord? = null

    /**
     * True when one of [userId]'s Boosts started at or before [now] and ended less than [afterEnd]
     * before it (a running Boost counts): the Boost's Viewed Me unlock. Default: never (stubs).
     */
    suspend fun hasBoostUnlockingViewedMe(
        userId: UUID,
        now: Instant,
        afterEnd: Duration,
    ): Boolean = false

    suspend fun upsertDevSubscriptionPurchase(
        userId: UUID,
        productId: String,
        tier: String,
        startsAt: Instant,
        endsAt: Instant,
    ): SubscriptionRecord = throw SubscriptionException("DEV_STORE_PURCHASE_UNAVAILABLE")

    suspend fun listPlayStoreSubscriptionsDueForVerification(
        staleBefore: Instant,
        renewalWindowEnd: Instant,
        limit: Int,
    ): List<PlayStoreSubscriptionVerificationCandidate> = emptyList()

    suspend fun findPlayStoreSubscriptionByPurchaseToken(
        purchaseToken: String,
    ): PlayStoreSubscriptionVerificationCandidate? = null

    suspend fun insertPlayStoreRtdnEvent(event: PlayStoreRtdnEventInsert): Boolean = true

    suspend fun updatePlayStoreRtdnEventStatus(
        messageId: String,
        processingStatus: String,
        errorCode: String? = null,
    ) = Unit

    /**
     * SEC-4 (#10): deletes a Play subscription row for [purchaseToken] that is still 'pending' and was
     * never verified with Google (`last_verified_at` null): an unbound claim parked while verification
     * was unavailable, which granted nothing. True when a row went. Default: nothing (stubs).
     */
    suspend fun releaseUnverifiedPlayStoreSubscriptionClaim(purchaseToken: String): Boolean = false

    suspend fun upsertPendingPlayStoreSubscriptionPurchase(
        userId: UUID,
        productId: String,
        purchaseToken: String,
        tier: String,
        now: Instant,
    ): SubscriptionRecord = throw SubscriptionException("SUBSCRIPTION_PURCHASE_SYNC_UNAVAILABLE")

    suspend fun upsertVerifiedPlayStoreSubscriptionPurchase(
        userId: UUID,
        productId: String,
        purchaseToken: String,
        orderId: String?,
        tier: String,
        status: String,
        externalStatus: String,
        acknowledgementState: String?,
        acknowledgedAt: Instant?,
        currentPeriodStart: Instant,
        currentPeriodEnd: Instant,
        verifiedAt: Instant,
    ): SubscriptionRecord = throw SubscriptionException("SUBSCRIPTION_PURCHASE_SYNC_UNAVAILABLE")
}

data class SubscriptionRecord(
    val subscriptionId: UUID,
    val userId: UUID,
    val tier: String,
    val status: String,
    val currentPeriodStart: Instant,
    val currentPeriodEnd: Instant,
)

/** SUB-0: see [SubscriptionRepository.findOwnUnendedStoreSubscription]. */
data class OwnStoreSubscriptionRecord(
    val tier: String,
    val status: String,
    // The store's own state (Play `subscriptionState`), null until verified.
    val externalStatus: String?,
)

data class PlayStoreSubscriptionVerificationCandidate(
    val userId: UUID,
    val productId: String,
    val purchaseToken: String,
    val tier: String,
    val status: String,
    val currentPeriodStart: Instant,
    val currentPeriodEnd: Instant,
    // The subscription's latest Play order id as last verified (subscriptions.external_order_id), so a
    // voided-purchase notification can tell a refund of the current period from one of an old renewal.
    val latestOrderId: String? = null,
)

data class PlayStoreRtdnEventInsert(
    val messageId: String,
    val packageName: String?,
    val eventType: String,
    val notificationType: Int?,
    val purchaseToken: String?,
    val productId: String?,
    val eventTime: Instant?,
    val rawPayload: String,
)

data class LinkedPartnerSubscriptionRecord(
    val subscription: SubscriptionRecord,
    val linkedPartnerUserId: UUID,
    val partnerLinkId: UUID,
)

data class ActiveEntitlementRecord(
    val tier: String,
    val source: String,
    val sourceSubscriptionId: UUID?,
    val sourceUserId: UUID,
    val linkedPartnerUserId: UUID?,
    val startsAt: Instant,
    val endsAt: Instant?,
)

data class StoredEntitlementRecord(
    val entitlementId: UUID,
    val userId: UUID,
    val tier: String,
    val source: String,
    val sourceId: UUID?,
    val startsAt: Instant,
    val endsAt: Instant?,
    val status: String = "active",
)

data class BoostActivationRecord(
    val activationId: UUID,
    val userId: UUID,
    val boostType: String,
    val source: String,
    val startsAt: Instant,
    val endsAt: Instant,
    val status: String,
)

data class BoostActivationResult(
    val activation: BoostActivationRecord,
    val consumedInventory: Boolean,
)

data class PremiumInventoryBalanceRecord(
    val inventoryType: String,
    val quantity: Int,
    val nextExpiresAt: Instant?,
)

private fun SubscriptionRecord.toActiveEntitlementRecord(): ActiveEntitlementRecord =
    ActiveEntitlementRecord(
        tier = tier,
        source = EntitlementSource.OWN_SUBSCRIPTION,
        sourceSubscriptionId = subscriptionId,
        sourceUserId = userId,
        linkedPartnerUserId = null,
        startsAt = currentPeriodStart,
        endsAt = currentPeriodEnd,
    )

private fun LinkedPartnerSubscriptionRecord.toActiveEntitlementRecord(): ActiveEntitlementRecord =
    ActiveEntitlementRecord(
        tier = subscription.tier,
        source = EntitlementSource.LINKED_PARTNER_BENEFIT,
        sourceSubscriptionId = subscription.subscriptionId,
        sourceUserId = linkedPartnerUserId,
        linkedPartnerUserId = linkedPartnerUserId,
        startsAt = subscription.currentPeriodStart,
        endsAt = subscription.currentPeriodEnd,
    )

private fun StoredEntitlementRecord.toActiveEntitlementRecord(): ActiveEntitlementRecord =
    ActiveEntitlementRecord(
        tier = tier,
        source = source,
        sourceSubscriptionId = sourceId,
        sourceUserId = userId,
        linkedPartnerUserId = null,
        startsAt = startsAt,
        endsAt = endsAt,
    )

private fun activeEntitlementComparator(): Comparator<ActiveEntitlementRecord> =
    compareBy<ActiveEntitlementRecord> { entitlementTierRank(it.tier) }
        .thenBy { entitlementSourcePriority(it.source) }
        .thenBy { it.endsAt ?: Instant.EPOCH }

private fun entitlementTierRank(tier: String): Int =
    when (tier) {
        "select" -> 2
        "social" -> 1
        else -> 0
    }

private fun entitlementSourcePriority(source: String): Int =
    when (source) {
        EntitlementSource.OWN_SUBSCRIPTION -> 3
        EntitlementSource.ADMIN -> 2
        EntitlementSource.PROMO -> 1
        EntitlementSource.LINKED_PARTNER_BENEFIT -> 0
        else -> -1
    }
