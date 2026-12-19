package com.pynapli.server.subscriptions

import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.PremiumInventoryBalanceDto
import com.pynapli.shared.network.dto.PremiumInventoryType
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionInventoryResponseDto
import java.time.Clock
import java.util.UUID

internal class SubscriptionInventoryActions(
    private val repository: SubscriptionRepository,
    private val clock: Clock,
    private val rateLimitService: RateLimitService?,
    // The cached entitlement (SubscriptionEntitlementCache, 5 s): decides what the plan includes.
    private val getEntitlement: suspend (UUID) -> SubscriptionEntitlementDto,
    private val riskPolicyService: RiskPolicyService? = null,
    // D3 (RT-5): the entitlement that decides the included units (a young partner link doesn't count
    // yet). Defaults to [getEntitlement] for callers that never cover a partner.
    private val getAllowanceEntitlement: suspend (UUID) -> SubscriptionEntitlementDto = getEntitlement,
) {
    /** What [userId]'s current plan includes of [inventoryType] (0 on Free). */
    suspend fun includedAllowance(
        userId: UUID,
        inventoryType: String,
    ): IncludedAllowance = IncludedAllowancePlan.forEntitlement(getAllowanceEntitlement(userId), inventoryType)

    suspend fun getInventory(userId: UUID): SubscriptionInventoryResponseDto {
        val entitlement = getAllowanceEntitlement(userId)
        val now = clock.instant()
        // Balances include the plan's included units: grant this period's (once) before reading.
        repository.reconcileIncludedAllowances(
            userId = userId,
            allowances =
                IncludedAllowancePlan.INCLUDED_TYPES.map { type ->
                    IncludedAllowancePlan.forEntitlement(entitlement, type)
                },
            now = now,
        )
        return SubscriptionCatalog.inventory().copy(
            balances = repository.listPremiumInventoryBalances(userId, now).map { it.toDto() },
            activeBoostEndsAt = repository.findActiveBoost(userId, now)?.endsAt?.toString(),
            // Covered by a partner's plan, but the link is too young for its included units yet.
            includedAllowancePending =
                entitlement.source != EntitlementSource.LINKED_PARTNER_BENEFIT &&
                    getEntitlement(userId).source == EntitlementSource.LINKED_PARTNER_BENEFIT,
            // SUB-0: the caller's own unended store subscription, even when it grants nothing now (on
            // hold) or a partner's plan covers them: the Store then offers manage, never a 2nd checkout.
            ownSubscription = repository.findOwnUnendedStoreSubscription(userId, now)?.toDto(),
        )
    }

    private fun OwnStoreSubscriptionRecord.toDto(): OwnSubscriptionDto =
        OwnSubscriptionDto(
            tier = tier,
            state =
                when {
                    status == "active" -> OwnSubscriptionState.ACTIVE
                    status == "grace" -> OwnSubscriptionState.PAYMENT_ISSUE
                    externalStatus == PLAY_STATE_ON_HOLD -> OwnSubscriptionState.PAYMENT_ISSUE
                    else -> OwnSubscriptionState.PENDING
                },
        )

    suspend fun consumePineappleLikeInventory(userId: UUID): Boolean = consumePineappleLikeInventoryReturningId(userId) != null

    // Psync spends here: included Pineapple Likes first, as in the Swipe deck.
    suspend fun consumePineappleLikeInventoryReturningId(userId: UUID): UUID? {
        val allowance = includedAllowance(userId, PremiumInventoryType.PINEAPPLE_LIKE)
        return repository.consumePineappleLikeInventoryReturningId(userId, clock.instant(), allowance)
    }

    suspend fun refundPineappleLikeInventory(inventoryId: UUID): Boolean = repository.refundInventoryById(inventoryId, clock.instant())

    suspend fun activateBoost(userId: UUID): BoostActivationDto {
        rateLimitService.enforceSubscriptionRateLimit(userId, RateLimitedAction.BOOST_ACTIVATE)
        // Same rule as flirts, likes and messages: quarantine/terminate can't act socially, and a Boost
        // pushes the person in front of others. Checked before anything is spent.
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) throw SubscriptionException("RISK_RESTRICTED")
        val allowance = includedAllowance(userId, PremiumInventoryType.BOOST)
        val result =
            repository.activateBoost(
                userId = userId,
                now = clock.instant(),
                duration = BoostPolicy.DURATION,
                includedAllowance = allowance,
            ) ?: throw SubscriptionException("BOOST_INVENTORY_REQUIRED")
        val activation = result.activation
        return BoostActivationDto(
            activationId = activation.activationId.toString(),
            boostType = activation.boostType,
            startsAt = activation.startsAt.toString(),
            endsAt = activation.endsAt.toString(),
            alreadyActive = !result.consumedInventory,
        )
    }

    private fun PremiumInventoryBalanceRecord.toDto(): PremiumInventoryBalanceDto =
        PremiumInventoryBalanceDto(
            inventoryType = inventoryType,
            quantity = quantity,
            nextExpiresAt = nextExpiresAt?.toString(),
        )

    /**
     * True while [userId]'s Viewed Me is unlocked by a Boost: from the Boost's start until
     * [BoostPolicy.VIEWED_ME_UNLOCK_AFTER_END] after it ends (MONETIZATION_SPEC "Boost"). Never for a
     * quarantined or terminated account (the repository query checks the stored risk tier).
     */
    suspend fun boostUnlocksViewedMe(userId: UUID): Boolean =
        repository.hasBoostUnlockingViewedMe(
            userId = userId,
            now = clock.instant(),
            afterEnd = BoostPolicy.VIEWED_ME_UNLOCK_AFTER_END,
        )
}
