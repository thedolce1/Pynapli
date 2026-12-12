package com.pynapli.server.subscriptions

import com.pynapli.server.safety.RateLimitService
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.StorePurchaseResponseDto
import com.pynapli.shared.network.dto.SubmitDevStorePurchaseRequestDto
import com.pynapli.shared.network.dto.SubmitPlayStoreSubscriptionPurchaseRequestDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionInventoryResponseDto
import com.pynapli.shared.network.dto.SubscriptionPurchaseSyncResponseDto
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

class SubscriptionService(
    private val repository: SubscriptionRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val playStorePackageName: String = "com.pynapli.app",
    private val playStorePurchaseVerifier: PlayStorePurchaseVerifier = DisabledPlayStorePurchaseVerifier,
    private val playStoreSyncStaleAfter: Duration = Duration.ofHours(6),
    private val playStoreSyncRenewalLookahead: Duration = Duration.ofHours(24),
    entitlementCacheTtl: Duration = Duration.ofSeconds(5),
    entitlementCacheMaxSize: Int = 10_000,
    private val rateLimitService: RateLimitService? = null,
    private val productMetrics: com.pynapli.server.metrics.ProductMetrics? = null,
    // Quarantined/terminated accounts can't start a Boost (TRUST_AND_SAFETY_SPEC social-action rule).
    private val riskPolicyService: com.pynapli.server.safety.RiskPolicyService? = null,
    // R2 (RT-2): told who may have just lost their plan (a store revocation: the subscriber and the
    // partners it covered; an admin revoke: that member), so their Travel rows are ended. Wired to
    // TravelPlanEnforcement.endUnheldFor; readers already ignore such rows (V166).
    private val onPlanLost: suspend (Collection<UUID>) -> Unit = {},
    // SEC-4 (#10): issues each member's Play obfuscatedAccountId and checks verified purchases carry it.
    private val playStoreAccountBinding: PlayStoreAccountBinding = PlayStoreAccountBinding(PlayStoreAccountBinding.LOCAL_DEFAULT_KEY),
) {
    private val logger = LoggerFactory.getLogger(SubscriptionService::class.java)
    private val entitlementCache =
        SubscriptionEntitlementCache(
            ttl = entitlementCacheTtl,
            maxSize = entitlementCacheMaxSize,
        )
    private val playStorePurchaseApplier =
        PlayStoreSubscriptionPurchaseApplier(
            repository = repository,
            invalidateEntitlement = entitlementCache::invalidate,
            onRevoked = { userId, clawBack -> afterSubscriptionRevoked(userId, clawBack) },
            accountBinding = playStoreAccountBinding,
            verifierReportsAccountIds = playStorePurchaseVerifier.reportsAccountIdentifiers,
        )
    private val playStoreRtdnProcessor =
        PlayStoreRtdnProcessor(
            repository = repository,
            clock = clock,
            playStorePackageName = playStorePackageName,
            playStorePurchaseVerifier = playStorePurchaseVerifier,
            purchaseApplier = playStorePurchaseApplier,
        )
    private val entitlementActions =
        SubscriptionEntitlementActions(
            repository = repository,
            clock = clock,
            entitlementCache = entitlementCache,
        )
    private val inventoryActions =
        SubscriptionInventoryActions(
            repository = repository,
            clock = clock,
            rateLimitService = rateLimitService,
            getEntitlement = entitlementActions::getEntitlement,
            riskPolicyService = riskPolicyService,
            getAllowanceEntitlement = entitlementActions::getAllowanceEntitlement,
        )
    private val devStorePurchaseActions =
        SubscriptionDevStorePurchaseActions(
            repository = repository,
            clock = clock,
            rateLimitService = rateLimitService,
            invalidateEntitlement = entitlementActions::invalidateEntitlement,
            getEntitlement = ::getEntitlement,
            getInventory = ::getInventory,
        )
    private val playStorePurchaseActions =
        SubscriptionPlayStorePurchaseActions(
            repository = repository,
            clock = clock,
            playStorePackageName = playStorePackageName,
            playStorePurchaseVerifier = playStorePurchaseVerifier,
            purchaseApplier = playStorePurchaseApplier,
            accountBinding = playStoreAccountBinding,
            rateLimitService = rateLimitService,
            productMetrics = productMetrics,
            getEntitlement = ::getEntitlement,
        )
    private val playStoreProductPurchaseActions =
        SubscriptionPlayStoreProductPurchaseActions(
            repository = repository,
            clock = clock,
            playStorePackageName = playStorePackageName,
            playStorePurchaseVerifier = playStorePurchaseVerifier,
            accountBinding = playStoreAccountBinding,
            rateLimitService = rateLimitService,
            getEntitlement = ::getEntitlement,
            getInventory = ::getInventory,
        )
    private val playStoreSyncActions =
        SubscriptionPlayStoreSyncActions(
            repository = repository,
            clock = clock,
            playStorePackageName = playStorePackageName,
            playStorePurchaseVerifier = playStorePurchaseVerifier,
            purchaseApplier = playStorePurchaseApplier,
            playStoreSyncStaleAfter = playStoreSyncStaleAfter,
            playStoreSyncRenewalLookahead = playStoreSyncRenewalLookahead,
        )

    suspend fun getEntitlement(userId: UUID): SubscriptionEntitlementDto = entitlementActions.getEntitlement(userId)

    suspend fun listStoredEntitlementsForUser(
        userIdText: String,
        limitText: String?,
        actorId: String,
        reason: String,
    ): List<StoredEntitlementRecord> =
        entitlementActions.listStoredEntitlementsForUser(
            userIdText = userIdText,
            limitText = limitText,
            actorId = actorId,
            reason = reason,
        )

    /** SEC-2: the admin entitlement routes' input checks, run before the route spends the MFA code. */
    fun validateEntitlementListing(
        userIdText: String,
        actorId: String,
        reason: String,
    ) = entitlementActions.validateEntitlementListing(userIdText, actorId, reason)

    fun validateStoredEntitlementGrant(
        userIdText: String,
        tierText: String?,
        sourceText: String?,
        startsAtText: String?,
        endsAtText: String?,
        actorId: String,
        reason: String,
    ) = entitlementActions.validateStoredEntitlementGrant(userIdText, tierText, sourceText, startsAtText, endsAtText, actorId, reason)

    fun validateStoredEntitlementRevoke(
        entitlementIdText: String,
        actorId: String,
        reason: String,
    ) = entitlementActions.validateStoredEntitlementRevoke(entitlementIdText, actorId, reason)

    suspend fun grantStoredEntitlement(
        userIdText: String,
        tierText: String?,
        sourceText: String?,
        startsAtText: String?,
        endsAtText: String?,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord =
        entitlementActions.grantStoredEntitlement(
            userIdText = userIdText,
            tierText = tierText,
            sourceText = sourceText,
            startsAtText = startsAtText,
            endsAtText = endsAtText,
            actorId = actorId,
            reason = reason,
        )

    suspend fun revokeStoredEntitlement(
        entitlementIdText: String,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord {
        val record =
            entitlementActions.revokeStoredEntitlement(
                entitlementIdText = entitlementIdText,
                actorId = actorId,
                reason = reason,
            )
        runCatching { onPlanLost(listOf(record.userId)) }
        return record
    }

    /**
     * M2 + R2 (RT-2): a subscription was just stored as revoked. For the subscriber and every partner it
     * covered: when [clawBack] (a real refund of the current period: Google's REVOKED state, or a voided
     * purchase of the latest order), re-read the plan and claw back the unspent included units it granted
     * (and a running Boost they paid for) where the plan no longer includes them; then, always, end Travel
     * the plan no longer holds. Purchased units and Boosts stand. Idempotent, so a repeated notification
     * changes nothing.
     *
     * Never throws: it runs inside an RTDN (before the event is marked processed) and inside the sync
     * worker's batch loop, and a failure here must neither abort the batch nor fail the notification
     * after the revoke itself was stored. A failed clawback is logged at error level (no identifiers)
     * for ops to reconcile; it is not retried.
     */
    private suspend fun afterSubscriptionRevoked(
        subscriberUserId: UUID,
        clawBack: Boolean,
    ) {
        val affected =
            runCatching { (listOf(subscriberUserId) + repository.listLinkedPartnerUserIds(subscriberUserId)).distinct() }
                .onFailure { error -> logger.error("Revocation follow-up could not list covered partners", error) }
                .getOrDefault(listOf(subscriberUserId))
        affected.forEach { entitlementActions.invalidateEntitlement(it) }
        if (clawBack) {
            val now = clock.instant()
            for (userId in affected) {
                runCatching {
                    // D3 (RT-5): what is lost is decided by the plan the member still holds (a pending
                    // linked benefit included); the reconcile amounts by the allowance entitlement.
                    val held = entitlementActions.getEntitlement(userId)
                    val allowanceEntitlement = entitlementActions.getAllowanceEntitlement(userId)
                    repository.forfeitIncludedAllowances(
                        userId = userId,
                        allowances = IncludedAllowancePlan.INCLUDED_TYPES.map { type -> IncludedAllowancePlan.forEntitlement(allowanceEntitlement, type) },
                        lostTypes = IncludedAllowancePlan.INCLUDED_TYPES.filter { type -> IncludedAllowancePlan.quantityFor(held.tier, type) <= 0 }.toSet(),
                        now = now,
                    )
                }.onFailure { error -> logger.error("Refund clawback of included units failed; needs manual reconcile", error) }
            }
        }
        runCatching { onPlanLost(affected) }
            .onFailure { error -> logger.warn("Ending Travel after a revocation failed; the sweep will retry", error) }
    }

    fun getInventory(): SubscriptionInventoryResponseDto = SubscriptionCatalog.inventory()

    suspend fun getInventory(userId: UUID): SubscriptionInventoryResponseDto =
        inventoryActions
            .getInventory(userId)
            // SEC-4 (#10): the caller's own id (never the 2-for-1 subscriber's), for the Play checkout.
            .copy(playStoreObfuscatedAccountId = playStoreAccountBinding.obfuscatedAccountIdFor(userId))

    suspend fun recordDevStorePurchase(
        userId: UUID,
        request: SubmitDevStorePurchaseRequestDto,
    ): StorePurchaseResponseDto =
        devStorePurchaseActions.recordDevStorePurchase(
            userId = userId,
            request = request,
        )

    suspend fun recordPlayStoreSubscriptionPurchase(
        userId: UUID,
        request: SubmitPlayStoreSubscriptionPurchaseRequestDto,
    ): SubscriptionPurchaseSyncResponseDto =
        playStorePurchaseActions.recordPlayStoreSubscriptionPurchase(
            userId = userId,
            request = request,
        )

    suspend fun syncDuePlayStoreSubscriptions(limit: Int = PLAY_STORE_SYNC_DEFAULT_LIMIT): PlayStoreSubscriptionSyncSummary = playStoreSyncActions.syncDuePlayStoreSubscriptions(limit)

    /** SEC-2: the manual admin sync's input checks, run by the route before it spends the MFA code. */
    fun validateAdminPlayStoreSync(
        actorId: String,
        reason: String,
    ) {
        actorId.validatedAdminActor()
        reason.validatedAdminReason()
    }

    /**
     * SEC-2: an admin-triggered Play sync. Every call costs Google Play Developer API quota, so it is
     * audited (who, why, how many) before it runs; the background worker calls
     * [syncDuePlayStoreSubscriptions] directly.
     */
    suspend fun syncDuePlayStoreSubscriptionsForAdmin(
        limit: Int,
        actorId: String,
        reason: String,
    ): PlayStoreSubscriptionSyncSummary {
        repository.recordPlayStoreSyncAudit(
            actorId = actorId.validatedAdminActor(),
            reason = reason.validatedAdminReason(),
            limit = limit,
        )
        return syncDuePlayStoreSubscriptions(limit)
    }

    suspend fun handlePlayStoreRealTimeDeveloperNotification(
        envelope: PlayStoreRtdnEnvelope,
    ): PlayStoreRtdnProcessingResult = playStoreRtdnProcessor.handle(envelope)

    suspend fun getPolicy(userId: UUID): EntitlementPolicy = entitlementActions.getPolicy(userId)

    /**
     * R12 (RT-2): the couple's policy for something they do together (Psync): the best of each
     * member's policy ([EntitlementPolicy.coupleBest]), so it is the same whichever partner asks.
     */
    suspend fun getCouplePolicy(
        userId: UUID,
        partnerUserIds: Collection<UUID>,
    ): EntitlementPolicy = (partnerUserIds - userId).distinct().fold(getPolicy(userId)) { best, partner -> best.coupleBest(getPolicy(partner)) }

    suspend fun consumePineappleLikeInventory(userId: UUID): Boolean = inventoryActions.consumePineappleLikeInventory(userId)

    /**
     * Variant of `consumePineappleLikeInventory` that returns the consumed
     * `premium_inventory.id`, so the caller (Swipe action recorder) can persist it
     * on the action row and the rewind path can refund the exact row via
     * `refundPineappleLikeInventory`.
     */
    suspend fun consumePineappleLikeInventoryReturningId(userId: UUID): UUID? = inventoryActions.consumePineappleLikeInventoryReturningId(userId)

    suspend fun refundPineappleLikeInventory(inventoryId: UUID): Boolean = inventoryActions.refundPineappleLikeInventory(inventoryId)

    suspend fun activateBoost(userId: UUID): BoostActivationDto = inventoryActions.activateBoost(userId)

    /** A Boost reveals the booster's full Viewed Me from its start until 24 hours after it ends. */
    suspend fun boostUnlocksViewedMe(userId: UUID): Boolean = inventoryActions.boostUnlocksViewedMe(userId)

    /**
     * What [userId]'s current plan includes of [inventoryType] per period (MONETIZATION_SPEC
     * "Included allowances"), for a caller that spends inside its own transaction (the Swipe deck).
     */
    suspend fun includedAllowance(
        userId: UUID,
        inventoryType: String,
    ): IncludedAllowance = inventoryActions.includedAllowance(userId, inventoryType)

    suspend fun recordPlayStoreProductPurchase(
        userId: UUID,
        request: com.pynapli.shared.network.dto.SubmitPlayStoreProductPurchaseRequestDto,
    ): com.pynapli.shared.network.dto.StorePurchaseResponseDto = playStoreProductPurchaseActions.recordProductPurchase(userId, request)

    private companion object {
        private const val PLAY_STORE_SYNC_DEFAULT_LIMIT = 100
    }
}
