package com.pynapli.server.psync

import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.CurrentPsyncSessionDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import kotlinx.serialization.json.Json
import java.time.Clock
import java.util.UUID

/**
 * Psync session product authority (PSYNC_SPEC): negotiation, the shared deck and private swipes,
 * resolution and recap, and the eligibility and enforcement rules that hold throughout (P-1).
 *
 * "Psync is shared discovery without shared accounts." Both linked partners must consent,
 * and re-approve after any filter change, before a session is `ready`.
 */
class PsyncSessionService(
    private val repository: PsyncSessionRepository,
    deckGenerator: PsyncDeckGenerator? = null,
    blockRepository: com.pynapli.server.safety.BlockRepository? = null,
    hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    presenceService: com.pynapli.server.presence.PresenceService? = null,
    mediaAssetUrlResolver: com.pynapli.server.media.MediaAssetUrlResolver? = null,
    travelLocationRepository: com.pynapli.server.location.TravelLocationRepository? = null,
    matchConversationOpener: com.pynapli.server.messaging.MatchConversationOpener? = null,
    activityService: com.pynapli.server.activity.ActivityService? = null,
    notificationPublisher: com.pynapli.server.notifications.NotificationPublisher? = null,
    broadcaster: PsyncBroadcaster? = null,
    rateLimitService: com.pynapli.server.safety.RateLimitService? = null,
    riskPolicyService: com.pynapli.server.safety.RiskPolicyService? = null,
    subscriptionService: com.pynapli.server.subscriptions.SubscriptionService? = null,
    // Pineapple Likes sent in a session spend inventory; null (tests, no billing) leaves them free.
    pineappleInventory: PsyncPineappleInventory? = subscriptionService?.let(::SubscriptionPsyncPineappleInventory),
    deckTokenCodec: com.pynapli.server.swipe.SwipeDeckTokenCodec =
        com.pynapli.server.swipe
            .SwipeDeckTokenCodec(),
    clock: Clock = Clock.systemUTC(),
    json: Json = Json,
    // "Hide from people you know": anyone hiding from EITHER partner is left out of the shared deck.
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // Lifestyle tags in session filters need an age-verified suggester (FILTERS_SPEC).
    viewerTrustRepository: com.pynapli.server.grid.GridViewerTrustRepository? = null,
    // S2-1: match side effects that no longer hold (an unmatch raced them) are skipped.
    matchSideEffectLiveness: com.pynapli.server.swipe.MatchSideEffectLiveness? = null,
    // S2-5b review: deck reads re-issue only photos that are still eligible (null: re-issue all, as before).
    photoEligibility: com.pynapli.server.media.MediaThumbnailRepository? = null,
    // S2-7: Psync card dots follow the Swipe surface's presence rule (null: the plain Redis answer).
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
    // P-4 M2: the couple's reach is solo Swipe's contact reach for the initiator's plan (null: the flat
    // 100 km floor for Free and Social; Select is always the largest step).
    destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // P-8 (F2): a together match opens the couple's one group with the target instead of two 1:1s, and the
    // recap names that group for each member of it (null: two 1:1s and no conversation id, as before).
    psyncGroupConversationOpener: com.pynapli.server.messaging.PsyncGroupConversationOpener? = null,
    psyncGroupConversationLookup: com.pynapli.server.messaging.PsyncGroupConversationLookup? = null,
) {
    private val events = PsyncSessionEvents(activityService, notificationPublisher, broadcaster, clock)
    private val reach = PsyncReach(subscriptionService, destinationReachPolicy)

    // P-2: the deck-size cap the setup screens offer. R12 (RT-2): the couple's best plan, so the same cap
    // whichever partner asks; [partnerUserIds] null means "the asker's active link partner, if any".
    private val maxDeckSizeFor: suspend (UUID, Collection<UUID>?) -> Int? = { userId, partnerUserIds ->
        subscriptionService?.let { subscriptions ->
            val partners = partnerUserIds ?: listOfNotNull(repository.findActiveLink(userId)?.partnerUserId)
            subscriptions.getCouplePolicy(userId, partners).psyncMaxDeckSize
        }
    }
    private val pineappleRefunds = PsyncPineappleRefunds(repository, pineappleInventory)
    private val deckCoordinator =
        PsyncDeckCoordinator(
            repository = repository,
            deckGenerator = deckGenerator,
            blockRepository = blockRepository,
            hiddenProfileRepository = hiddenProfileRepository,
            presenceService = presenceService,
            mediaAssetUrlResolver = mediaAssetUrlResolver,
            deckTokenCodec = deckTokenCodec,
            clock = clock,
            contactBlockVisibility = contactBlockVisibility,
            photoEligibility = photoEligibility,
            presenceVisibility = presenceVisibility,
            reach = reach,
        )
    private val activeSessions =
        PsyncActiveSessionActions(
            repository = repository,
            deckCoordinator = deckCoordinator,
            recapBuilder =
                PsyncRecapBuilder(
                    repository,
                    hiddenFrom = deckCoordinator::hiddenFrom,
                    psyncGroupConversationLookup = psyncGroupConversationLookup,
                ),
            events = events,
            pineappleInventory = pineappleInventory,
            pineappleRefunds = pineappleRefunds,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            travelLocationRepository = travelLocationRepository,
            subscriptionService = subscriptionService,
            deckTokenCodec = deckTokenCodec,
            sideEffectDelivery =
                com.pynapli.server.swipe
                    .MatchSideEffectDelivery(
                        activityService,
                        notificationPublisher,
                        matchConversationOpener,
                        matchSideEffectLiveness,
                        psyncGroupOpener = psyncGroupConversationOpener,
                    ),
            clock = clock,
        )
    private val lifecycle =
        PsyncLifecycleActions(
            repository = repository,
            activityService = activityService,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            events = events,
            pineappleRefunds = pineappleRefunds,
            resolveOverdueStarted = { activeSessions.resolveOverdue() },
            resolveOverdueStartedFor = { userId -> activeSessions.resolveOverdueFor(userId) },
            travelLocationRepository = travelLocationRepository,
            clock = clock,
            json = json,
            viewerTrustRepository = viewerTrustRepository,
            reach = reach,
        )

    suspend fun create(
        userId: UUID,
        request: CreatePsyncSessionRequestDto,
    ): PsyncSessionDto = lifecycle.create(userId, request)

    suspend fun accept(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto = lifecycle.accept(sessionId, userId).forViewer(userId)

    suspend fun deny(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto = lifecycle.deny(sessionId, userId).forViewer(userId)

    suspend fun suggestFilters(
        sessionId: UUID,
        userId: UUID,
        request: SuggestPsyncFiltersRequestDto,
    ): PsyncSessionDto = lifecycle.suggestFilters(sessionId, userId, request).forViewer(userId)

    suspend fun leave(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        // Leaving before the deck exists is a plain cancel. Leaving a started session ends it for
        // both partners but keeps what each already decided (PSYNC_SPEC "Either partner ends the
        // session" -> complete). Which one is decided under the session lock (P-2 L2): an unlocked
        // read could see 'ready' just before the deal and cancel a session that has decisions. A
        // session never goes back from started, so falling through to the resolve is race-free.
        val left = lifecycle.leave(sessionId, userId) ?: activeSessions.endStarted(sessionId, userId)
        return left.forViewer(userId)
    }

    suspend fun start(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        val started =
            try {
                activeSessions.start(sessionId, userId)
            } catch (refused: PsyncException) {
                // P-2: a lapsed invite is refused under the lock. Close it out now (and tell both
                // partners), so the caller's refetch finds it expired instead of a ready setup that can't
                // start. Never replaces the refusal.
                if (refused.code == "PSYNC_INVALID_STATE") runCatching { lifecycle.expireStaleFor(userId) }
                throw refused
            }
        return started.forViewer(userId)
    }

    suspend fun getDeck(
        sessionId: UUID,
        userId: UUID,
    ): PsyncDeckResponseDto = activeSessions.getDeck(sessionId, userId)

    suspend fun submitAction(
        sessionId: UUID,
        userId: UUID,
        request: SubmitPsyncActionRequestDto,
    ): PsyncActionResponseDto = activeSessions.submitAction(sessionId, userId, request)

    suspend fun complete(
        sessionId: UUID,
        userId: UUID,
    ): PsyncRecapDto = activeSessions.complete(sessionId, userId)

    suspend fun getRecap(
        sessionId: UUID,
        userId: UUID,
    ): PsyncRecapDto = activeSessions.getRecap(sessionId, userId)

    suspend fun pause(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto = activeSessions.pause(sessionId, userId).forViewer(userId)

    suspend fun resume(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto = activeSessions.resume(sessionId, userId).forViewer(userId)

    suspend fun nudge(
        sessionId: UUID,
        userId: UUID,
    ): com.pynapli.shared.network.dto.PsyncNudgeResponseDto = activeSessions.nudge(sessionId, userId)

    suspend fun get(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto = lifecycle.get(sessionId, userId).forViewer(userId)

    suspend fun current(userId: UUID): CurrentPsyncSessionDto = lifecycle.current(userId).let { it.copy(session = it.session?.forViewer(userId), maxDeckSize = maxDeckSizeFor(userId, null)) }

    suspend fun expireStale(): Int = lifecycle.expireStale()

    /**
     * The deck size is the shared deck's: the dealt size minus every card dropped for the couple (P-1:
     * blocks, hides, reports, ineligibility; P-5 M8: someone hiding from either partner), answered or not.
     * The same number for both partners and the same count the deck read and completion use, so no count
     * says a profile was left out for one of them. Live while the session is active or paused; frozen once
     * it has ended (PsyncDeckCoordinator.droppedCount). [userId] only shapes the setup caps above.
     */
    private suspend fun PsyncSessionDto.forViewer(userId: UUID): PsyncSessionDto {
        val sessionId = runCatching { UUID.fromString(id) }.getOrNull() ?: return this
        // Before the deal the setup can still change size: say which sizes the couple's plan allows.
        val beforeTheDeal = status in PSYNC_SUGGESTABLE_STATUSES
        val withCap =
            if (beforeTheDeal) {
                val initiator = runCatching { UUID.fromString(initiatorUserId) }.getOrNull()
                val coupleIds = participants.mapNotNull { p -> runCatching { UUID.fromString(p.userId) }.getOrNull() }
                // P-4: and how far it may reach, for the deck-empty screen's "Widen distance".
                copy(
                    maxDeckSize = initiator?.let { maxDeckSizeFor(it, coupleIds) },
                    maxRadiusMeters = initiator?.let { reach.maxRadiusMetersFor(it, coupleIds) },
                )
            } else {
                this
            }
        val participantIds = participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
        val dropped = deckCoordinator.droppedCount(sessionId, status, participantIds)
        return if (dropped == 0) withCap else withCap.copy(deckSize = (deckSize - dropped).coerceAtLeast(0))
    }
}

class PsyncException(
    val code: String,
) : RuntimeException(code)
