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
    // P-8: a Psync together match (P-3b like-back, R2 mirror) opens the couple's one group with the target.
    psyncGroupConversationOpener: com.pynapli.server.messaging.PsyncGroupConversationOpener? = null,
    // P-8: the match response names that group for the viewer (MatchDto.conversationId).
    private val psyncGroupConversationLookup: com.pynapli.server.messaging.PsyncGroupConversationLookup? = null,
) {
    private val dtoMapper = SwipeDtoMapper(mediaAssetUrlResolver, mediaImages)
    private val sideEffects =
        SwipeActionSideEffects(
            repository = repository,
            delivery =
                MatchSideEffectDelivery(
                    activityService,
                    notificationPublisher,
                    matchConversationOpener,
                    matchSideEffectLiveness,
                    psyncGroupOpener = psyncGroupConversationOpener,
                ),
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
    ): SwipeDeckResponseDto {
        // SEC-5 (#40): each deal is a full ranking, so it has its own budget, as the Grid has GRID_QUERY.
        // A Psync deal is capped by PSYNC_EMPTY_DEAL and the session lifecycle, not here.
        if (rateLimitService?.check(viewerUserId, com.pynapli.server.safety.RateLimitedAction.SWIPE_DECK_QUERY)?.allowed == false) {
            throw SwipeException("RATE_LIMITED")
        }
        return deckQuery.queryDeck(viewerUserId, request)
    }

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
        // P-4: people left out before ranking (both partners answered them in Psync within 30 days).
        excludedUserIds: Set<UUID> = emptySet(),
    ): SwipeDeckResponseDto =
        deckQuery.queryDeck(viewerUserId, request, psyncPartnerUserId = partnerUserId, psyncExcludedUserIds = excludedUserIds)

    suspend fun submitAction(
        viewerUserId: UUID,
        request: SwipeActionRequestDto,
    ): SwipeActionResponseDto {
        val response = submitAction.submitAction(viewerUserId, request)
        // Authoritative match KPI (ProductMetrics): a mutual like just created a match.
        if (response.match != null) productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED)
        return withPsyncGroup(viewerUserId, response)
    }

    /**
     * P-8: a match that made (or is half of) a Psync together match names the couple's group with the target,
     * so the match moment's "Send a message" opens it by id instead of minting a 1:1 beside it. Read after the
     * side effects were delivered (the group is made by the first MATCH effect); null when the viewer is not
     * in a live group with that person.
     */
    private suspend fun withPsyncGroup(
        viewerUserId: UUID,
        response: SwipeActionResponseDto,
    ): SwipeActionResponseDto {
        val lookup = psyncGroupConversationLookup ?: return response
        val match = response.match ?: return response
        val matchConversation =
            runCatching { UUID.fromString(match.matchedUserId) }.getOrNull()?.let { lookup.findFor(viewerUserId, it) }
        val pairConversation =
            response.pairMatch
                ?.let { runCatching { UUID.fromString(it.matchedUserId) }.getOrNull() }
                ?.let { lookup.findFor(viewerUserId, it) }
        if (matchConversation == null && pairConversation == null) return response
        return response.copy(
            match = match.copy(conversationId = matchConversation?.toString()),
            pairMatch = response.pairMatch?.copy(conversationId = pairConversation?.toString()),
        )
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
     *
     * P-3b (PSYNC_SPEC "Liking back a couple (P-3b)"): with `pairSessionId` the call answers a "liked you together"
     * card as the couple ([pairLikeBack]). Without it, a liker whose live like came from a Psync couple is
     * answered as resolution would answer it: a together-open viewer matches the other partner too (R2,
     * `pairMatch` in the response). An already-matched liker answers with that match, counting and
     * announcing nothing (an old client's second call for a couple's card).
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
        // P-3b R1: a couple's card. Each partner's block, hide and reveal is checked per partner there, so
        // one partner failing them leaves the other answerable.
        val pairSessionId =
            request.pairSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                runCatching { UUID.fromString(text) }.getOrNull() ?: throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
            }
        if (pairSessionId != null) return withPsyncGroup(viewerUserId, pairLikeBack(viewerUserId, targetUserId, pairSessionId, policy, likeCap))
        return withPsyncGroup(viewerUserId, individualLikeBack(viewerUserId, targetUserId, policy, likeCap))
    }

    /**
     * A like-back of one liker (no `pairSessionId`, or a couple's card whose pair is no longer shown to the
     * viewer, P-5 L9a). The like cap was already checked by [likeBack].
     */
    private suspend fun individualLikeBack(
        viewerUserId: UUID,
        targetUserId: UUID,
        policy: com.pynapli.server.subscriptions.EntitlementPolicy?,
        likeCap: SwipeLikeCap?,
    ): SwipeActionResponseDto {
        // RT-1 (R9): a block is the same answer as when there is no like to answer, so this endpoint never
        // tells a block apart from anything else about the target.
        if (blockRepository?.isBlockedEitherWay(viewerUserId, targetUserId) == true) throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        // Someone hiding from the viewer: the same answer as when there is no like to answer.
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId, targetUserId) == true) throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        // S2-6a review: only a liker the viewer's Likes You reveals can be liked back from it.
        if (policy != null && !likeBackRevealsLiker(activityService, policy, viewerUserId, targetUserId)) {
            throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        }
        val travelLocationId = travelLocationRepository?.findActiveHeld(viewerUserId)?.id
        // P-3b R2: a liker whose live like came from a Psync couple.
        val pairPartner = psyncPairPartnerFor(repository, contactBlockVisibility, viewerUserId, targetUserId)
        val result =
            (
                if (pairPartner != null) {
                    repository.likeBackWithPair(UUID.randomUUID(), viewerUserId, targetUserId, travelLocationId, pairPartner, likeCap = likeCap, now = clock.instant())
                } else {
                    repository.likeBack(UUID.randomUUID(), viewerUserId, targetUserId, travelLocationId, likeCap = likeCap, now = clock.instant())
                }
            ) ?: throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        if (result.likeCapReached) {
            throw outOfLikes()
        }
        contactBlockVisibility?.noteActToward(viewerUserId, targetUserId)
        result.pairMatch?.let { pairMatch -> contactBlockVisibility?.noteActToward(viewerUserId, pairMatch.otherThan(viewerUserId)) }
        sideEffects.deliver(result, actorUserId = viewerUserId, targetUserId = targetUserId, action = com.pynapli.shared.network.dto.SwipeAction.LIKE)
        val match = result.match
        if (match != null && result.newlyRecorded) productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED)
        if (result.pairMatch != null && result.sideEffects.orEmpty().any { it.kind == MatchSideEffectKind.MATCH && it.targetUserId != targetUserId }) {
            productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED)
        }
        val allowance = likeCap?.let { repository.findLikeAllowance(viewerUserId, it, clock.instant()) }
        return SwipeActionResponseDto(
            recorded = true,
            match = match?.toDto(viewerUserId),
            likesRemaining = allowance?.remaining,
            pairMatch = result.pairMatch?.toDto(viewerUserId),
        )
    }

    /**
     * P-3b R1: answer a Psync couple's "liked you together" card ([cardActorUserId] and their partner in
     * session [sessionId]) in one call and one transaction (pairLikeBackTransaction). Each partner is
     * answered only if every like-back gate holds for them: here the block, "Hide from people you know"
     * and the Likes You reveal (likeBackRevealsLiker), there their live like from this session, standing,
     * unmatch, hides and reports. A partner who fails is left out, not the card: the other is matched on
     * their own and the response names only who matched. Answering the card is consent to the couple, so
     * together-open is not required; both matched writes the together row. A Free viewer pays one like.
     * Each partner gets their match announcement; the viewer acted and gets no push. Nobody answerable:
     * LIKE_BACK_NOT_AVAILABLE, as for any like that isn't there.
     */
    private suspend fun pairLikeBack(
        viewerUserId: UUID,
        cardActorUserId: UUID,
        sessionId: UUID,
        policy: com.pynapli.server.subscriptions.EntitlementPolicy?,
        likeCap: SwipeLikeCap?,
    ): SwipeActionResponseDto {
        val participants = repository.psyncSessionParticipants(sessionId)
        if (participants.size != 2 || cardActorUserId !in participants || viewerUserId in participants) {
            throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        }
        val gated =
            participants.filter { partner ->
                blockRepository?.isBlockedEitherWay(viewerUserId, partner) != true &&
                    // "Hide from people you know", either direction (PSYNC_SPEC: answerable).
                    contactBlockVisibility?.isHiddenFrom(viewerUserId, partner) != true &&
                    contactBlockVisibility?.isHiddenFrom(partner, viewerUserId) != true &&
                    (policy == null || likeBackRevealsLiker(activityService, policy, viewerUserId, partner))
            }
        if (gated.isEmpty()) throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        val travelLocationId = travelLocationRepository?.findActiveHeld(viewerUserId)?.id
        val result =
            repository.pairLikeBack(viewerUserId, sessionId, gated, travelLocationId, likeCap, clock.instant())
                ?: throw SwipeException("LIKE_BACK_NOT_AVAILABLE")
        // P-5 L9a: the pair is no longer shown to the viewer (a partner's partner_visibility changed since the
        // card was folded), so the feed now shows each like on its own. The tap answers the card's own person
        // as an individual like-back (no mirror either: mirrorPsyncPairMatch reads the same rule), and the
        // client names exactly who matched (likeBackFeedback), as for any partial answer.
        if (result.pairNotShown) return individualLikeBack(viewerUserId, cardActorUserId, policy, likeCap)
        if (result.likeCapReached) throw outOfLikes()
        result.matches.keys.forEach { partner -> contactBlockVisibility?.noteActToward(viewerUserId, partner) }
        sideEffects.deliverPlanned(result.sideEffects)
        repeat(result.newlyMatched.size) { productMetrics?.record(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED) }
        // The card's own person first, so `match` reads as before for a single match.
        val ordered =
            listOfNotNull(result.matches[cardActorUserId]) + result.matches.filterKeys { it != cardActorUserId }.values
        val allowance = likeCap?.let { repository.findLikeAllowance(viewerUserId, it, clock.instant()) }
        return SwipeActionResponseDto(
            recorded = true,
            match = ordered.getOrNull(0)?.toDto(viewerUserId),
            likesRemaining = allowance?.remaining,
            pairMatch = ordered.getOrNull(1)?.toDto(viewerUserId),
        )
    }

    /**
     * Unmatch (S2-1, Tinder-like): either person ends the match. Silent: no push, no system message
     * and no Activity row for the other person. The match and its conversation are gone for both
     * (the conversation is hidden and closed like a block's; its messages stay server-side, so a
     * report can still be filed), the pair is never dealt to each other or shown in each other's
     * Likes You again, and the Grid is not affected. Idempotent: a repeat, or the other person
     * unmatching first, answers `unmatched = true`. A Psync together match is two matches in one group
     * (P-8): with the group's `conversationId`, the target ends both at once and a partner ends only their
     * own; without it (older clients), only the named pair's match ends.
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
        // P-8: from a Psync couple group the caller is in, the target unmatches both partners atomically (a
        // partner the target only). Any other conversation id (or none, an older client) is the per-pair
        // unmatch; an id that doesn't parse is ignored the same way.
        val conversationId =
            request.conversationId
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val now = clock.instant()
        val outcome =
            conversationId?.let { repository.unmatchInPsyncGroup(viewerUserId, targetUserId, it, now) }
                ?: repository.unmatch(viewerUserId, targetUserId, now)
        return when (outcome) {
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
