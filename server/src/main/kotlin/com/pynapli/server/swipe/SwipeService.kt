package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import com.pynapli.shared.network.dto.SwipeRewindResponseDto
import java.time.Clock
import java.util.UUID

class SwipeService(
    private val repository: SwipeRepository,
    mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val blockRepository: BlockRepository? = null,
    notificationPublisher: NotificationPublisher? = null,
    private val rateLimitService: RateLimitService? = null,
    private val riskPolicyService: RiskPolicyService? = null,
    private val subscriptionService: SubscriptionService? = null,
    private val presenceService: PresenceService? = null,
    private val travelLocationRepository: com.pynapli.server.location.TravelLocationRepository? = null,
    private val deckTokenCodec: SwipeDeckTokenCodec = SwipeDeckTokenCodec(),
    private val clock: Clock = Clock.systemUTC(),
    private val activityService: ActivityService? = null,
    private val productMetrics: com.pynapli.server.metrics.ProductMetrics? = null,
    matchConversationOpener: com.pynapli.server.messaging.MatchConversationOpener? = null,
    // "Hide from people you know": viewer-side only (the deck, rewind and like-back of the person
    // someone hides from), never the hiding member's own deck.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G2-2: partner minis use the Grid thumbnail when ready; photos carry stable cache keys.
    mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
    // Lifestyle tags in deck filters need an age-verified viewer (safety, not payment).
    viewerTrustRepository: com.pynapli.server.grid.GridViewerTrustRepository? = null,
    // The viewer's own hides, for the rewound card's partner mini (G2-4).
    hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    // G3-C "Browse a city": browse tokens on deck and action requests, and what stays Select there.
    browseCenters: com.pynapli.server.location.BrowseCenterResolver? = null,
    destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // S2-1: match side effects that no longer hold (an unmatch raced them) are skipped.
    matchSideEffectLiveness: MatchSideEffectLiveness? = null,
    // S2-7: a dealt or rewound card's online dots (owner and partner mini) show only for members the
    // Swipe deck could show, the same rule as the live presence stream's Swipe surface.
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
) {
    private val dtoMapper = SwipeDtoMapper(mediaAssetUrlResolver, mediaImages)
    private val sideEffects =
        SwipeActionSideEffects(
            repository = repository,
            delivery = MatchSideEffectDelivery(activityService, notificationPublisher, matchConversationOpener, matchSideEffectLiveness),
            clock = clock,
        )
    private val deckPageBuilder = SwipeDeckPageBuilder(deckTokenCodec, dtoMapper)
    private val deckQuery =
        SwipeDeckQueryAction(
            repository = repository,
            blockRepository = blockRepository,
            subscriptionService = subscriptionService,
            presenceService = presenceService,
            deckTokenCodec = deckTokenCodec,
            deckPageBuilder = deckPageBuilder,
            clock = clock,
            contactBlockVisibility = contactBlockVisibility,
            viewerTrustRepository = viewerTrustRepository,
            browseCenters = browseCenters,
            destinationReachPolicy = destinationReachPolicy,
            travelLocationRepository = travelLocationRepository,
            presenceVisibility = presenceVisibility,
        )
    private val submitAction =
        SwipeSubmitAction(
            repository = repository,
            sideEffects = sideEffects,
            deckTokenCodec = deckTokenCodec,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            clock = clock,
            contactBlockVisibility = contactBlockVisibility,
            browseCenters = browseCenters,
            destinationReachPolicy = destinationReachPolicy,
        )
    private val rewindAction =
        SwipeRewindAction(
            repository = repository,
            dtoMapper = dtoMapper,
            blockRepository = blockRepository,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            presenceService = presenceService,
            deckTokenCodec = deckTokenCodec,
            clock = clock,
            contactBlockVisibility = contactBlockVisibility,
            hiddenProfileRepository = hiddenProfileRepository,
            destinationReachPolicy = destinationReachPolicy,
            presenceVisibility = presenceVisibility,
        )

    suspend fun queryDeck(
        viewerUserId: UUID,
        request: SwipeDeckRequestDto,
    ): SwipeDeckResponseDto = deckQuery.queryDeck(viewerUserId, request)

    /**
     * The ranked deck a Psync session is dealt from. Unlike [queryDeck] it does not leave out people
     * hiding from [viewerUserId] ("Hide from people you know"): the deck is shared with the partner, and
     * each partner's view of it leaves out the people hiding from them (PsyncDeckCoordinator). A
     * candidate's partner mini, and the Linked / verified-couples filters, hold only when the partner is
     * shown to BOTH [viewerUserId] and [partnerUserId] (PSYNC_SPEC, the strictest of the two views).
     */
    internal suspend fun queryDeckForPsync(
        viewerUserId: UUID,
        partnerUserId: UUID,
        request: SwipeDeckRequestDto,
    ): SwipeDeckResponseDto = deckQuery.queryDeck(viewerUserId, request, psyncPartnerUserId = partnerUserId)

    suspend fun submitAction(
        viewerUserId: UUID,
        request: SwipeActionRequestDto,
    ): SwipeActionResponseDto {
        val response = submitAction.submitAction(viewerUserId, request)
        // Authoritative match KPI (ProductMetrics): a mutual like just created a match.
        if (response.match != null) productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED)
        return response
    }

    suspend fun rewind(viewerUserId: UUID): SwipeRewindResponseDto = rewindAction.rewind(viewerUserId)

    /**
     * Like back someone who liked the viewer, from Activity. Without this a received like could
     * only become a match if that person happened to come up in the viewer's Swipe deck, so likes
     * (including ones delivered from Psync) often went nowhere. Same rules as a Swipe like: blocks,
     * risk, rate limit, the 24h travel like tail, activity, match push and match conversation.
     * Reach: never refused for distance, near or far, on any plan, and it never consults
     * DestinationReachPolicy. It is the policy's mutual-like exception by construction:
     * likeBackTransaction records the like only when the target's like is live (else
     * LIKE_BACK_NOT_AVAILABLE, the same answer at any distance) and makes the match in the same
     * transaction, so it never reveals more than the match itself does.
     *
     * S2-6a review: on a plan with a capped Likes You reveal (Free 1, Social 10) the liker must be one the
     * viewer's Likes You actually reveals (likeBackRevealsLiker: the Activity feed's own rule), or the
     * answer is LIKE_BACK_NOT_AVAILABLE, as for someone who never liked them, so this endpoint is no back
     * door into the paid reveal. And a like-back is a plain like: on Free it counts against the like cap.
     * The cap is checked first, before anything about the target, so at 0 the answer is OUT_OF_LIKES
     * whatever the target did; likeBackTransaction then counts it with the like, under the same lock.
     */
    suspend fun likeBack(
        viewerUserId: UUID,
        request: com.pynapli.shared.network.dto.LikeBackRequestDto,
    ): SwipeActionResponseDto {
        val targetUserId =
            runCatching { UUID.fromString(request.targetUserId.trim()) }.getOrNull()
                ?: throw SwipeException("INVALID_SWIPE_TARGET")
        if (targetUserId == viewerUserId) throw SwipeException("INVALID_SWIPE_TARGET")
        if (riskPolicyService?.isSocialActionRestricted(viewerUserId) == true) throw SwipeException("RISK_RESTRICTED")
        if (rateLimitService?.check(viewerUserId, com.pynapli.server.safety.RateLimitedAction.SWIPE_ACTION)?.allowed == false) {
            throw SwipeException("RATE_LIMITED")
        }
        // S2-6a review: the Free like cap, before any check that depends on the target (reads only the
        // viewer's own window row).
        val policy = subscriptionService?.getPolicy(viewerUserId)
        val likeCap = policy?.swipeLikeCap()
        if (likeCap != null) {
            val allowance = repository.findLikeAllowance(viewerUserId, likeCap, clock.instant())
            if (allowance.remaining <= 0) throw outOfLikes()
        }
        if (blockRepository?.isBlockedEitherWay(viewerUserId, targetUserId) == true) throw SwipeException("INVALID_SWIPE_TARGET")
        // Someone hiding from the viewer: the same answer as when there is no like to answer.
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId, targetUserId) == true) throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        // S2-6a review: only a liker the viewer's Likes You reveals can be liked back from it.
        if (policy != null && !likeBackRevealsLiker(activityService, policy, viewerUserId, targetUserId)) {
            throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        }
        val travelLocationId = travelLocationRepository?.findActive(viewerUserId)?.id
        val result =
            repository.likeBack(UUID.randomUUID(), viewerUserId, targetUserId, travelLocationId, likeCap = likeCap, now = clock.instant())
                ?: throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        if (result.likeCapReached) {
            throw outOfLikes()
        }
        contactBlockVisibility?.noteActToward(viewerUserId, targetUserId)
        sideEffects.deliver(result, actorUserId = viewerUserId, targetUserId = targetUserId, action = com.pynapli.shared.network.dto.SwipeAction.LIKE)
        val match = result.match
        if (match != null && result.newlyRecorded) productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED)
        val allowance = likeCap?.let { repository.findLikeAllowance(viewerUserId, it, clock.instant()) }
        return SwipeActionResponseDto(
            recorded = true,
            match = match?.toDto(viewerUserId),
            likesRemaining = allowance?.remaining,
        )
    }

    /**
     * Unmatch (S2-1, Tinder-like): either person ends the match. Silent: no push, no system message
     * and no Activity row for the other person. The match and its conversation are gone for both
     * (the conversation is hidden and closed like a block's; its messages stay server-side, so a
     * report can still be filed), the pair is never dealt to each other or shown in each other's
     * Likes You again, and the Grid is not affected. Idempotent: a repeat, or the other person
     * unmatching first, answers `unmatched = true`. A Psync together match is two 1:1 matches; this
     * ends only the viewer's own.
     */
    suspend fun unmatch(
        viewerUserId: UUID,
        request: com.pynapli.shared.network.dto.UnmatchRequestDto,
    ): com.pynapli.shared.network.dto.UnmatchResponseDto {
        val targetUserId =
            runCatching { UUID.fromString(request.targetUserId.trim()) }.getOrNull()
                ?: throw SwipeException("MATCH_NOT_FOUND")
        if (targetUserId == viewerUserId) throw SwipeException("MATCH_NOT_FOUND")
        // No risk gate: leaving a match is always allowed (a safety exit, like block). Rate limited
        // only so it can't hammer the database.
        if (rateLimitService?.check(viewerUserId, com.pynapli.server.safety.RateLimitedAction.UNMATCH)?.allowed == false) {
            throw SwipeException("RATE_LIMITED")
        }
        return when (repository.unmatch(viewerUserId, targetUserId, clock.instant())) {
            UnmatchOutcome.UNMATCHED,
            UnmatchOutcome.ALREADY_UNMATCHED,
            ->
                com.pynapli.shared.network.dto
                    .UnmatchResponseDto(unmatched = true)
            UnmatchOutcome.NO_MATCH -> throw SwipeException("MATCH_NOT_FOUND")
        }
    }
}

class SwipeException(
    val code: String,
) : RuntimeException(code)
