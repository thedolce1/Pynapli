package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.CurrentPsyncSessionDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.serialization.json.Json
import java.time.Clock
import java.util.UUID

internal class PsyncLifecycleActions(
    private val repository: PsyncSessionRepository,
    private val activityService: ActivityService?,
    private val riskPolicyService: RiskPolicyService?,
    private val subscriptionService: SubscriptionService?,
    private val events: PsyncSessionEvents,
    private val pineappleRefunds: PsyncPineappleRefunds,
    // Resolves started sessions past their deadline; returns how many.
    private val resolveOverdueStarted: suspend () -> Int,
    // P-6 M9: resolves the started sessions past their deadline that one member takes part in; returns how many.
    private val resolveOverdueStartedFor: suspend (UUID) -> Int,
    private val travelLocationRepository: com.pynapli.server.location.TravelLocationRepository?,
    private val clock: Clock,
    private val json: Json,
    // Lifestyle tags in Psync filters need an age-verified suggester (null in tests: allowed).
    private val viewerTrustRepository: com.pynapli.server.grid.GridViewerTrustRepository? = null,
    // P-4 M2: the radius a setup may ask for is capped at the couple's plan reach (the initiator's plan).
    private val reach: PsyncReach = PsyncReach(subscriptionService, null),
) {
    private suspend fun ageVerified(userId: UUID): Boolean = viewerTrustRepository?.isAgeVerified(userId) ?: true

    /** Lifestyle filters shape what both partners see, so the other partner must be age-verified too. */
    private suspend fun requirePartnerAgeVerifiedForLifestyle(
        filters: com.pynapli.shared.network.dto.SwipeDeckRequestDto,
        partnerUserId: UUID,
    ) {
        if (filters.lifestyleTags.any { it.isNotBlank() } && !ageVerified(partnerUserId)) {
            throw PsyncException("PSYNC_PARTNER_AGE_VERIFICATION_REQUIRED")
        }
    }

    suspend fun create(
        userId: UUID,
        request: CreatePsyncSessionRequestDto,
    ): PsyncSessionDto {
        // A Psync session's swipes resolve into real matches with third parties,
        // so starting one is an outbound social action (TRUST_AND_SAFETY_SPEC).
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) {
            throw PsyncException("RISK_RESTRICTED")
        }
        requirePsyncDeckSize(request.deckSize)
        requirePsyncFiltersAllowed(request.filters) { ageVerified(userId) }

        // The deck is dealt around the initiator, at their Travel mode destination if one is on.
        val location = travelLocationRepository.psyncLocationFor(userId)

        val link =
            repository
                .findActiveLink(userId)
                // RT-3 (C1): a quarantined, terminated or deleted partner doesn't make a couple for Psync.
                ?.takeIf { repository.partnerStands(it.partnerUserId) }
                ?: throw PsyncException("PSYNC_NO_LINKED_PARTNER")

        // PSYNC_SPEC Monetization: the deck size is capped by the initiator's tier (Free is small).
        subscriptionService?.let { subscriptions ->
            // R12 (RT-2): the couple's best plan (a promo on either partner counts), whoever starts.
            val policy = subscriptions.getCouplePolicy(userId, listOf(link.partnerUserId))
            if (request.deckSize > policy.psyncMaxDeckSize) {
                throw PsyncException("PSYNC_DECK_SIZE_NOT_ALLOWED")
            }
            requirePsyncTravelAllowed(location, policy)
            // P-4 M2: no farther than the couple's plan reach (refused, never clamped behind their backs).
            reach.requireRadiusAllowed(userId, listOf(userId, link.partnerUserId), request.filters)
            // "Limited Psync sessions", per couple (founder decision 2026-12-05, F3): the couple shares one
            // allowance whoever starts. Plans are 2-for-1 for linked couples (a member's entitlement already
            // includes their linked partner's subscription), so the initiator's policy is the couple's plan.
            val coupleLimit = policy.psyncDailySessionLimit
            if (coupleLimit != Int.MAX_VALUE) {
                val since = clock.instant().minus(PSYNC_SESSION_LIMIT_WINDOW)
                val startedRecently = repository.countStartedCoupleSessionsSince(userId, link.partnerUserId, since)
                if (startedRecently >= coupleLimit) {
                    throw PsyncException("PSYNC_SESSION_LIMIT_REACHED")
                }
            }
        }

        // P-6 M9: a lapsed invite of the couple's is closed out here, as any read's sweep used to, so it never
        // holds the couple's one open-session slot until the background sweep reaches it.
        expireStaleFor(userId)
        if (repository.hasNonTerminalSessionForLink(link.linkId)) {
            throw PsyncException("PSYNC_SESSION_ALREADY_ACTIVE")
        }
        // Both partners swipe the deck, so lifestyle filters need both of them age-verified.
        requirePartnerAgeVerifiedForLifestyle(request.filters, link.partnerUserId)

        val now = clock.instant()
        val sessionId = UUID.randomUUID()
        // Strip request-time fields (cursor) so the persisted filters re-apply as a fresh deck.
        val filters = request.filters.copy(cursor = null)

        val session =
            PsyncSession(
                id = sessionId,
                partnerLinkId = link.linkId,
                initiatorUserId = userId,
                status = PSYNC_STATUS_INVITED,
                filters = filters,
                deckSize = request.deckSize,
                deckSessionId = null,
                createdAt = now,
                startedAt = null,
                expiresAt = now.plus(PSYNC_INVITE_TTL),
                endedAt = null,
                participants = emptyList(),
                travelLocationId = location.travelLocationId,
                locationLabel = location.label,
            )

        val participants =
            listOf(
                PsyncSessionParticipant(
                    userId = userId,
                    role = PSYNC_ROLE_INITIATOR,
                    consentStatus = PSYNC_CONSENT_ACCEPTED,
                    approved = true,
                ),
                PsyncSessionParticipant(
                    userId = link.partnerUserId,
                    role = PSYNC_ROLE_PARTNER,
                    consentStatus = PSYNC_CONSENT_PENDING,
                    approved = false,
                ),
            )

        // The partner may have created one in the moments since the check above.
        val created =
            repository.insertSession(session, participants)
                ?: throw PsyncException("PSYNC_SESSION_ALREADY_ACTIVE")
        // PS-4c: the invitee sees a Psync invite card in Activity.
        activityService?.recordPsyncSessionEvent(
            recipientUserId = link.partnerUserId,
            actorUserId = userId,
            eventType = "psync_invite",
            sessionId = created.id,
        )
        events.notifyInvite(sessionId = created.id, inviterUserId = userId, inviteeUserId = link.partnerUserId)
        // If the partner already has Psync open, the invite appears without a manual refresh.
        events.emitDelta(created.id, PsyncBroadcaster.SESSION_UPDATED, listOf(link.partnerUserId))
        return created.toDto()
    }

    suspend fun accept(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        // Accepting makes the partner an acting swiper too; denying stays open.
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) {
            throw PsyncException("RISK_RESTRICTED")
        }
        // P-6: no read swept a lapsed invite out of the way first (the global sweep is the worker's), so close
        // out the caller's own before answering, or a lapsed invite would turn ready and look live.
        expireStaleFor(userId)
        return repository.accept(sessionId, userId, clock.instant()).toDtoOrThrow().also { tellPartner(it, userId) }
    }

    suspend fun deny(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        // P-6: a lapsed invite closes out as expired (its Activity invite row simply stops being served), never as
        // a decline.
        expireStaleFor(userId)
        return repository.deny(sessionId, userId, clock.instant()).toDtoOrThrow().also {
            pineappleRefunds.sweep()
            tellPartner(it, userId)
        }
    }

    suspend fun suggestFilters(
        sessionId: UUID,
        userId: UUID,
        request: SuggestPsyncFiltersRequestDto,
    ): PsyncSessionDto {
        // The re-suggested filters are validated and age-gated for the suggester, like the first set.
        requirePsyncFiltersAllowed(request.filters) { ageVerified(userId) }
        // P-6: a lapsed setup is closed out first, so a suggestion never revives it.
        expireStaleFor(userId)
        // Only a participant's suggestion is checked against the plan: anyone else falls through to the
        // repository's refusal, so a plan check never answers for a session the caller isn't in.
        val existing = repository.findById(sessionId)?.takeIf { session -> session.participants.any { it.userId == userId } }
        existing
            ?.participants
            ?.filter { it.userId != userId }
            ?.forEach { other -> requirePartnerAgeVerifiedForLifestyle(request.filters, other.userId) }
        // P-2 M3: a new deck size, checked like the one at create (R12, RT-2: the cap is the couple's best plan).
        request.deckSize?.let { deckSize ->
            requirePsyncDeckSize(deckSize)
            if (existing != null && subscriptionService != null) {
                val couplePolicy = subscriptionService.getCouplePolicy(existing.initiatorUserId, existing.participants.map { it.userId })
                if (deckSize > couplePolicy.psyncMaxDeckSize) throw PsyncException("PSYNC_DECK_SIZE_NOT_ALLOWED")
            }
        }
        // P-4 M2: the suggested radius is held to the couple's plan reach too (the initiator's plan).
        existing?.let { session -> reach.requireRadiusAllowed(session.initiatorUserId, session.participants.map { it.userId }, request.filters) }
        val filtersJson =
            json.encodeToString(
                SwipeDeckRequestDto.serializer(),
                request.filters.copy(cursor = null),
            )
        return repository
            .suggestFilters(sessionId, userId, filtersJson, clock.instant(), request.deckSize)
            .toDtoOrThrow()
            .also { tellPartner(it, userId) }
    }

    /**
     * Cancel a session that hasn't started. Null when it had started by the time its row was locked
     * (P-2 L2): the caller then resolves it, so decisions already made are never dropped.
     */
    suspend fun leave(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto? {
        val outcome = repository.leave(sessionId, userId, clock.instant())
        if (outcome is PsyncSessionRepository.MutateOutcome.AlreadyStarted) return null
        return outcome.toDtoOrThrow().also {
            pineappleRefunds.sweep()
            tellPartner(it, userId)
        }
    }

    /**
     * Tell the other partner the setup moved (accepted, declined, filters suggested, cancelled) so
     * a screen waiting on them updates at once. Without this they stay on "Waiting for ..." until
     * they reopen Psync.
     */
    private suspend fun tellPartner(
        session: PsyncSessionDto,
        actorUserId: UUID,
    ) = events.emitDelta(
        UUID.fromString(session.id),
        PsyncBroadcaster.SESSION_UPDATED,
        session.participantIds().filter { it != actorUserId },
    )

    suspend fun get(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        // Reads close out the caller's own stale sessions first so an elapsed session never reads as live
        // (P-6 M9: only the caller's; the background sweep closes out everyone else's).
        expireStaleFor(userId)
        val session = repository.findById(sessionId, withDisplayNames = true)
        if (session == null || session.participants.none { it.userId == userId }) {
            throw PsyncException("PSYNC_SESSION_NOT_FOUND")
        }
        // Rolling deploy: an old replica's auto-pause reads as the live session it should be.
        return repository.releaseIfLegacyAutoPaused(session, events, withDisplayNames = true).toDto()
    }

    suspend fun current(userId: UUID): CurrentPsyncSessionDto {
        // The caller's own stale sessions first, so an expired session is never returned as current (P-6 M9).
        expireStaleFor(userId)
        val session = repository.findCurrentForUser(userId, clock.instant()) ?: return CurrentPsyncSessionDto()
        return CurrentPsyncSessionDto(session = repository.releaseIfLegacyAutoPaused(session, events, withDisplayNames = true).toDto())
    }

    /**
     * Close out every session past its deadline: a started one is resolved (decisions made so far
     * count), one that never started becomes 'expired'. Returns how many sessions were closed.
     * P-6 M9: the background sweep's (PsyncSessionExpiryWorker); requests use [expireStaleFor].
     */
    suspend fun expireStale(): Int {
        val resolved = resolveOverdueStarted()
        val expired = repository.expireStale(clock.instant())
        announceExpired(expired)
        // Also covers sessions cancelled elsewhere (a partner unlinking), which have no hook here.
        pineappleRefunds.sweep()
        return resolved + expired.size
    }

    /**
     * P-6 M9: [expireStale] for [userId]'s own sessions only, on the request path, so a read never sees its
     * own lapsed session as live without sweeping everyone's. The same close-out and side effects, each fired
     * once: only the call whose transaction flips (or completes) a session announces it, whether that is this
     * read or the background sweep. Resolved sessions sweep refunds as they are announced; an expired one never
     * started, so it holds no Pineapple Like, and refunds for sessions cancelled elsewhere wait for the sweep.
     */
    suspend fun expireStaleFor(userId: UUID): Int {
        val resolved = resolveOverdueStartedFor(userId)
        val expired = repository.expireStaleForUser(userId, clock.instant())
        announceExpired(expired)
        return resolved + expired.size
    }

    /**
     * The delta for both partners. AC-6 (plan AC-9): no Activity card; the lapsed invite's row simply stops being
     * served (ActivityRequestStateSql).
     */
    private suspend fun announceExpired(expired: List<PsyncExpiredSession>) {
        expired.forEach { events.emitDelta(it.sessionId, PsyncBroadcaster.SESSION_UPDATED, it.participantUserIds) }
    }
}
