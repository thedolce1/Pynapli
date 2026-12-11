package com.pynapli.server.subscriptions

import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier
import java.time.Clock
import java.time.Instant
import java.util.UUID

internal class SubscriptionEntitlementActions(
    private val repository: SubscriptionRepository,
    private val clock: Clock,
    private val entitlementCache: SubscriptionEntitlementCache,
) {
    suspend fun getEntitlement(userId: UUID): SubscriptionEntitlementDto {
        val now = clock.instant()
        entitlementCache.get(userId, now)?.let { return it }

        val entitlement =
            repository
                .findBestActiveEntitlement(userId, now)
                ?.let { SubscriptionEntitlementMapper.activeToDto(it) }
                ?: SubscriptionEntitlementMapper.free()
        entitlementCache.put(userId, entitlement, now)
        return entitlement
    }

    /**
     * D3 (RT-5): the entitlement that decides the included allowance (Pineapple Likes, Boost). The
     * same as [getEntitlement], except that a linked-partner benefit only counts once the current link
     * is [IncludedAllowancePlan.PARTNER_ALLOWANCE_DELAY] old; before that it is the member's own or
     * stored plan (or Free). Tier features never come from here: [getPolicy] applies them at once.
     * Uncached: only covered partners pay the extra query.
     */
    suspend fun getAllowanceEntitlement(userId: UUID): SubscriptionEntitlementDto {
        val entitlement = getEntitlement(userId)
        if (entitlement.source != EntitlementSource.LINKED_PARTNER_BENEFIT) return entitlement
        val now = clock.instant()
        val linkedAt = repository.findActivePartnerLinkActivatedAt(userId) ?: return entitlement
        if (!linkedAt.plus(IncludedAllowancePlan.PARTNER_ALLOWANCE_DELAY).isAfter(now)) return entitlement
        return repository
            .findBestOwnOrStoredEntitlement(userId, now)
            ?.let { SubscriptionEntitlementMapper.activeToDto(it) }
            ?: SubscriptionEntitlementMapper.free()
    }

    suspend fun listStoredEntitlementsForUser(
        userIdText: String,
        limitText: String?,
        actorId: String,
        reason: String,
    ): List<StoredEntitlementRecord> {
        val userId = userIdText.toUuidOrThrow("INVALID_ENTITLEMENT_USER")
        val limit = limitText?.toIntOrNull()?.coerceIn(1, 100) ?: 50
        val normalizedActorId = actorId.validatedAdminActor()
        val normalizedReason = reason.validatedAdminReason()
        val records = repository.listStoredEntitlementsForUser(userId, limit)
        // SEC-2: nothing is revealed without an audit row naming who looked and why.
        repository.recordEntitlementListAudit(actorId = normalizedActorId, userId = userId, reason = normalizedReason)
        return records
    }

    suspend fun grantStoredEntitlement(
        userIdText: String,
        tierText: String?,
        sourceText: String?,
        startsAtText: String?,
        endsAtText: String?,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord {
        val grant = parseGrant(userIdText, tierText, sourceText, startsAtText, endsAtText, actorId, reason)
        val record =
            repository.grantStoredEntitlement(
                userId = grant.userId,
                tier = grant.tier,
                source = grant.source,
                startsAt = grant.startsAt,
                endsAt = grant.endsAt,
                actorId = grant.actorId,
                reason = grant.reason,
            ) ?: throw SubscriptionException("INVALID_ENTITLEMENT_USER")
        invalidateEntitlement(grant.userId)
        return record
    }

    /**
     * SEC-2: the input checks of the admin entitlement routes ([listStoredEntitlementsForUser],
     * [grantStoredEntitlement], [revokeStoredEntitlement]), run by the route before it spends the
     * admin's one-time MFA code, so a typo never burns it.
     */
    fun validateEntitlementListing(
        userIdText: String,
        actorId: String,
        reason: String,
    ) {
        userIdText.toUuidOrThrow("INVALID_ENTITLEMENT_USER")
        actorId.validatedAdminActor()
        reason.validatedAdminReason()
    }

    fun validateStoredEntitlementGrant(
        userIdText: String,
        tierText: String?,
        sourceText: String?,
        startsAtText: String?,
        endsAtText: String?,
        actorId: String,
        reason: String,
    ) {
        parseGrant(userIdText, tierText, sourceText, startsAtText, endsAtText, actorId, reason)
    }

    fun validateStoredEntitlementRevoke(
        entitlementIdText: String,
        actorId: String,
        reason: String,
    ) {
        entitlementIdText.toUuidOrThrow("ENTITLEMENT_NOT_FOUND")
        actorId.validatedAdminActor()
        reason.validatedAdminReason()
    }

    private fun parseGrant(
        userIdText: String,
        tierText: String?,
        sourceText: String?,
        startsAtText: String?,
        endsAtText: String?,
        actorId: String,
        reason: String,
    ): AdminEntitlementGrant {
        val userId = userIdText.toUuidOrThrow("INVALID_ENTITLEMENT_USER")
        val tier =
            tierText
                ?.trim()
                ?.lowercase()
                ?.takeIf { it in ADMIN_GRANTABLE_TIERS }
                ?: throw SubscriptionException("INVALID_ENTITLEMENT_TIER")
        val source = sourceText?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: EntitlementSource.ADMIN
        if (source !in ADMIN_GRANTABLE_SOURCES) throw SubscriptionException("INVALID_ENTITLEMENT_SOURCE")
        val startsAt = startsAtText?.toInstantOrThrow("INVALID_ENTITLEMENT_PERIOD") ?: clock.instant()
        val endsAt = endsAtText?.toInstantOrThrow("INVALID_ENTITLEMENT_PERIOD")
        if (endsAt != null && endsAt <= startsAt) throw SubscriptionException("INVALID_ENTITLEMENT_PERIOD")
        return AdminEntitlementGrant(
            userId = userId,
            tier = tier,
            source = source,
            startsAt = startsAt,
            endsAt = endsAt,
            actorId = actorId.validatedAdminActor(),
            reason = reason.validatedAdminReason(),
        )
    }

    private data class AdminEntitlementGrant(
        val userId: UUID,
        val tier: String,
        val source: String,
        val startsAt: Instant,
        val endsAt: Instant?,
        val actorId: String,
        val reason: String,
    )

    suspend fun revokeStoredEntitlement(
        entitlementIdText: String,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord {
        val entitlementId = entitlementIdText.toUuidOrThrow("ENTITLEMENT_NOT_FOUND")
        val record =
            repository.revokeStoredEntitlement(
                entitlementId = entitlementId,
                actorId = actorId.validatedAdminActor(),
                reason = reason.validatedAdminReason(),
            ) ?: throw SubscriptionException("ENTITLEMENT_NOT_FOUND")
        invalidateEntitlement(record.userId)
        return record
    }

    suspend fun getPolicy(userId: UUID): EntitlementPolicy = getEntitlement(userId).toPolicy()

    fun invalidateEntitlement(userId: UUID) {
        entitlementCache.invalidate(userId)
    }

    private companion object {
        private val ADMIN_GRANTABLE_TIERS = setOf(SubscriptionTier.SOCIAL, SubscriptionTier.SELECT)
        private val ADMIN_GRANTABLE_SOURCES = setOf(EntitlementSource.ADMIN, EntitlementSource.PROMO)
    }
}
