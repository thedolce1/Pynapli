package com.pynapli.server.swipe

import com.pynapli.server.location.centerFor
import com.pynapli.server.profiling.profile
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import java.time.Clock
import java.util.UUID

internal class SwipeSubmitAction(
    private val repository: SwipeRepository,
    private val sideEffects: SwipeActionSideEffects,
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val rateLimitService: RateLimitService?,
    private val riskPolicyService: RiskPolicyService?,
    private val subscriptionService: SubscriptionService?,
    private val clock: Clock,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G3-C: the deck's browse centre keeps destination cards actionable; likes toward people there
    // stay Select (DestinationReachPolicy).
    private val browseCenters: com.pynapli.server.location.BrowseCenterResolver? = null,
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
) {
    suspend fun submitAction(
        viewerUserId: UUID,
        request: SwipeActionRequestDto,
    ): SwipeActionResponseDto {
        // S2-6a: the Free like cap, from the cached entitlement (null: unlimited, or nothing metered).
        val likeCap = subscriptionService?.getPolicy(viewerUserId)?.swipeLikeCap()
        val response = recordAction(viewerUserId, request, likeCap)
        if (likeCap == null) return response
        // Every answer on a capped plan says what is left, so the app knows it is at 0 without a refusal.
        val allowance = repository.findLikeAllowance(viewerUserId, likeCap, clock.instant())
        return response.copy(likesRemaining = allowance.remaining)
    }

    private suspend fun recordAction(
        viewerUserId: UUID,
        request: SwipeActionRequestDto,
        likeCap: SwipeLikeCap?,
    ): SwipeActionResponseDto {
        val parsedRequest = SwipeActionRequestParser.parse(viewerUserId, request)
        val targetUserId = parsedRequest.targetUserId
        val action = parsedRequest.action
        val noteText = parsedRequest.noteText
        val actionId = parsedRequest.actionId
        val existingAction =
            profile("swipe.action.idempotency") {
                repository.findSwipeActionById(actionId, viewerUserId)
            }
        if (existingAction != null) {
            if (
                existingAction.targetUserId != targetUserId ||
                existingAction.action != action ||
                existingAction.noteText != noteText
            ) {
                throw SwipeException("INVALID_SWIPE_ACTION_ID")
            }
            if (existingAction.rewoundAt != null) {
                return SwipeActionResponseDto(recorded = false)
            }
            return existingAction.toResponseDto(viewerUserId)
        }
        val now = clock.instant()
        val actionTokens =
            try {
                deckTokenCodec.validateAction(
                    deckSessionId = parsedRequest.deckSessionId,
                    cardToken = parsedRequest.cardToken,
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    now = now,
                )
            } catch (error: SwipeDeckTokenException) {
                throw SwipeException(error.code)
            }
        val browseCenter =
            browseCenters.centerFor(viewerUserId, request.browseToken) { throw SwipeException("INVALID_BROWSE_TOKEN") }
        // S2-4a "Who can like me", the reversed partner gate: contact blocks are deliberately NOT read here
        // (always empty). Reading the partner's contact blocks would let a couple confirm whose email an
        // address is by watching this member's deck (ContactBlockVisibility: nothing the blocker observes may
        // depend on a block). Accepted residual: a target the partner contact-blocks still reads them as a couple.
        val likerPartnerHidesFrom = emptySet<UUID>()
        val preconditions =
            profile("swipe.action.preconditions") {
                repository.checkActionPreconditions(
                    sessionId = actionTokens.sessionId,
                    cardTokenHash = actionTokens.cardTokenHash,
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    radiusMeters = SWIPE_MAX_RADIUS_METERS,
                    now = now,
                    browseCenter = browseCenter,
                    likerPartnerHidesFrom = likerPartnerHidesFrom,
                )
            }
        if (!preconditions.deckCardActionable) {
            // S2-1: the card was already swiped (another device, a second request): the client treats
            // this as already saved and drops its copy quietly.
            if (preconditions.deckCardAlreadyUsed) throw SwipeException(SWIPE_CARD_ALREADY_USED)
            throw SwipeException(SwipeDeckTokenCodec.INVALID_CARD_TOKEN)
        }
        if (profile("swipe.action.risk") { riskPolicyService?.isSocialActionRestricted(viewerUserId) == true }) {
            throw SwipeException("RISK_RESTRICTED")
        }
        if (profile("swipe.action.rateLimit") {
                rateLimitService?.check(viewerUserId, RateLimitedAction.SWIPE_ACTION)?.allowed == false
            }
        ) {
            throw SwipeException("RATE_LIMITED")
        }

        if (!preconditions.targetEligible) {
            throw SwipeException("INVALID_SWIPE_TARGET")
        }
        // S2-6a, the Free like cap: only a plain like counts. Answered here, straight after the deck's own
        // eligibility check and before every answer that depends on what the target allows (who can like
        // them, hiding, notes) and before the reach decision: it reads only the viewer's own window, so at 0
        // every like answers OUT_OF_LIKES and nothing about the target can be probed without spending, and
        // a far target who liked the viewer gets the same answer as one who did not (no Likes You oracle).
        // The count inside the record transaction stays the authority for races.
        val countedLikeCap = likeCap?.takeIf { action == SwipeAction.LIKE }
        if (countedLikeCap != null) {
            val allowance = repository.findLikeAllowance(viewerUserId, countedLikeCap, clock.instant())
            if (allowance.remaining <= 0) throw outOfLikes()
        }
        // S2-4a "Who can like me" (always, every plan): a like or Pineapple Like toward someone who does
        // not take likes from the viewer's kind (as that person may know it) is refused with the SAME
        // answer as any ineligible target, here, before the note, inventory and reach decisions, so it
        // costs nothing and says nothing more. No exemption for a target who already likes the viewer:
        // with one, the later answers (inventory, note) would tell the viewer who liked them for free.
        // Their like is answered from Likes You (like-back), which never reads this. A pass is never
        // refused for it.
        if (action != SwipeAction.PASS && !preconditions.targetAdmitsLike) {
            throw SwipeException("INVALID_SWIPE_TARGET")
        }
        // "Hide from people you know": a card dealt before the block was bound can't be used to like
        // (and so match) someone who now hides from the viewer. Same answer as any ineligible target.
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId, targetUserId) == true) {
            throw SwipeException("INVALID_SWIPE_TARGET")
        }
        // "Allow notes with Pineapple Likes" off: refuse the note, not the like. Nothing is spent, so
        // the client can offer to send the same Pineapple Like without it. Before the reach decision, so
        // this answer is the same whether or not a far target liked the viewer (no Likes You oracle).
        if (noteText != null && !preconditions.targetAcceptsNotes) {
            throw SwipeException("PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED")
        }
        // A Pineapple Like (with or without a note) spends its unit inside the record transaction, so
        // a retry, a second request for the same person, or a failed insert can never cost the user a
        // unit for nothing.
        // Without a subscription service nothing is metered, as before.
        val spendInventory =
            when {
                subscriptionService == null -> null
                action == SwipeAction.PINEAPPLE_LIKE -> SwipeInventorySpend.PINEAPPLE_LIKE
                else -> null
            }
        // What the plan includes this period (Social 1, Select 5 Pineapple Likes a week), from the
        // cached entitlement. Resolved only for a Pineapple Like, so likes and passes pay nothing.
        val includedAllowance =
            spendInventory?.let { spend -> subscriptionService?.includedAllowance(viewerUserId, spend.inventoryType) }
        // No Pineapple Like to spend: answered here, before the reach decision, so it is the same answer
        // after the same work whether or not a far target liked the viewer. Without it a far liker's
        // ALLOWED_IF_MATCH path ran a record transaction and rolled back on the empty inventory, a
        // measurable delay a non-liker never paid (a timing Likes You oracle, privacy review
        // 2026-12-02). It reads only the viewer's own balance, from the rows the record spends;
        // the spend inside the record transaction stays the authority for races.
        if (spendInventory != null &&
            !repository.hasPremiumInventory(viewerUserId, spendInventory.inventoryType, includedAllowance, clock.instant())
        ) {
            throw SwipeException("PINEAPPLE_LIKE_INVENTORY_REQUIRED")
        }
        // RT-4 (R7): after rewinding a Pineapple Like with a note, the same sender can't put a new note
        // in front of the same person for a while (the rewind already gave nothing back). Refuses the
        // note, not the like, and reads only the viewer's own history, so it says nothing about the
        // target. The answer never says when notes come back. After the inventory refusal (a sender with
        // no unit hears that first, RT-4 review) and before the reach decision, so it is the same answer
        // whatever the target did.
        if (noteText != null &&
            repository.hasRewoundPineappleNoteSince(viewerUserId, targetUserId, clock.instant().minus(PINEAPPLE_NOTE_REWIND_COOLDOWN))
        ) {
            throw SwipeException(PINEAPPLE_LIKE_NOTE_COOLDOWN)
        }
        // G3-C: anyone can pass through a destination deck; a like (any kind) toward someone beyond the
        // viewer's real reach needs Select. The rule reads where both really are, never the token.
        // S2-2: the deck marks such cards (`beyondReach`, the same rule: only ties the viewer can see),
        // but the app still sends the like (founder decision 2026-12-02, "try it, match if mutual"):
        // this is the authority. A visible tie makes it a normal like; otherwise the far like goes
        // through only when the target's live like makes it a match on the spot (ALLOWED_IF_MATCH),
        // and it is then recorded only with that match (requireMatch below), so an allowed far like
        // never reveals a like the match doesn't. One code at home and in a browse (shipped apps and
        // the Grid's profile surfaces key on it); the app picks the copy from whether it is browsing.
        // Far attempts past 30 an hour answer RATE_LIMITED; a like within reach is never refused by
        // that cap. Decided before the Pineapple Like spend below, so a refused Pineapple Like never
        // costs a unit.
        val reach =
            if (action != SwipeAction.PASS) destinationReachPolicy?.decide(viewerUserId, targetUserId, allowMutualLike = true) else null
        when (reach) {
            com.pynapli.server.location.DestinationReachDecision.SELECT_REQUIRED -> throw SwipeException("DESTINATION_SELECT_REQUIRED")
            com.pynapli.server.location.DestinationReachDecision.RATE_LIMITED -> throw SwipeException("RATE_LIMITED")
            else -> Unit
        }

        // P-3b R2: the target's live like came from a Psync couple: the other partner, so the record takes
        // both pair locks and a together-open viewer's match answers the couple (as resolution would). A
        // partner hiding from the viewer is never matched this way.
        val pairPartner =
            if (action != SwipeAction.PASS) psyncPairPartnerFor(repository, contactBlockVisibility, viewerUserId, targetUserId) else null

        suspend fun record(requireMatch: Boolean): SwipeActionResult =
            profile("swipe.action.record") {
                if (pairPartner != null) {
                    return@profile repository.recordSwipeActionAndMarkCardWithPair(
                        actionId = actionId,
                        actorUserId = viewerUserId,
                        targetUserId = targetUserId,
                        action = action,
                        sessionId = actionTokens.sessionId,
                        cardTokenHash = actionTokens.cardTokenHash,
                        now = clock.instant(),
                        noteText = noteText,
                        travelLocationId = preconditions.viewerTravelLocationId,
                        spendInventory = spendInventory,
                        includedAllowance = includedAllowance,
                        requireMatch = requireMatch,
                        likeCap = countedLikeCap,
                        pairPartner = pairPartner,
                    )
                }
                repository.recordSwipeActionAndMarkCard(
                    actionId = actionId,
                    actorUserId = viewerUserId,
                    targetUserId = targetUserId,
                    action = action,
                    sessionId = actionTokens.sessionId,
                    cardTokenHash = actionTokens.cardTokenHash,
                    now = clock.instant(),
                    noteText = noteText,
                    travelLocationId = preconditions.viewerTravelLocationId,
                    spendInventory = spendInventory,
                    includedAllowance = includedAllowance,
                    requireMatch = requireMatch,
                    likeCap = countedLikeCap,
                )
            }
        val onlyIfMatch = reach == com.pynapli.server.location.DestinationReachDecision.ALLOWED_IF_MATCH
        var result = record(requireMatch = onlyIfMatch)
        if (result.likeCapReached) {
            // A racing like took the last one between the check above and this record. For a far like
            // allowed only because the target liked the viewer, answer as for any far like (a non-liker
            // never gets this far), so the refusal can't say "they liked you".
            if (onlyIfMatch) throw SwipeException("DESTINATION_SELECT_REQUIRED")
            throw outOfLikes()
        }
        if (onlyIfMatch && result.match == null) {
            // A far like allowed only if it matched did not: the target's like went between the check
            // and the record (rewound, its Travel tail lapsed, an unmatch: requiredMatchMissing), the
            // last Pineapple Like was spent by a racing request, or the insert did not land. Nothing was
            // recorded or spent. Any answer but the match must be the one a far person who never liked
            // the viewer gets, or it would say "they liked you": so answer
            // as for any far like, counted against the cap. If a visible tie or reach appeared
            // meanwhile, record it normally (and an empty inventory then answers as usual).
            when (destinationReachPolicy?.decide(viewerUserId, targetUserId)) {
                com.pynapli.server.location.DestinationReachDecision.SELECT_REQUIRED -> throw SwipeException("DESTINATION_SELECT_REQUIRED")
                com.pynapli.server.location.DestinationReachDecision.RATE_LIMITED -> throw SwipeException("RATE_LIMITED")
                else -> result = record(requireMatch = false)
            }
        }
        if (result.inventoryUnavailable) {
            throw SwipeException("PINEAPPLE_LIKE_INVENTORY_REQUIRED")
        }
        if (result.likeCapReached) {
            // The second record above (a tie or reach appeared meanwhile) found the cap used up.
            throw outOfLikes()
        }
        // A like the target can see: if the target hides from the viewer (a bind that raced this like), the pair is now exempt.
        if (action != SwipeAction.PASS) contactBlockVisibility?.noteActToward(viewerUserId, targetUserId)
        result.pairMatch?.let { pairMatch -> contactBlockVisibility?.noteActToward(viewerUserId, pairMatch.otherThan(viewerUserId)) }
        sideEffects.deliver(result, actorUserId = viewerUserId, targetUserId = targetUserId, action = action)
        val match = result.match

        return SwipeActionResponseDto(
            recorded = result.recorded,
            match = match?.toDto(viewerUserId),
            pairMatch = result.pairMatch?.toDto(viewerUserId),
        )
    }
}

/** RT-4 (R7): a note to someone whose noted Pineapple Like the sender rewound recently. */
internal const val PINEAPPLE_LIKE_NOTE_COOLDOWN = "PINEAPPLE_LIKE_NOTE_COOLDOWN"

/** RT-4 (R7): how long after rewinding a noted Pineapple Like the sender can't note the same person. */
internal val PINEAPPLE_NOTE_REWIND_COOLDOWN: java.time.Duration = java.time.Duration.ofDays(7)

/** S2-1: the dealt card was already swiped (another device raced this one). The swipe is already saved. */
internal const val SWIPE_CARD_ALREADY_USED = "SWIPE_CARD_ALREADY_USED"

/**
 * P-3b R2: the other partner of the Psync couple whose shared like [likedUserId] sent [viewerUserId] (read
 * unlocked; the record re-checks it under the locks), unless that partner hides from the viewer ("Hide from
 * people you know", which only the service can read).
 */
internal suspend fun psyncPairPartnerFor(
    repository: SwipeRepository,
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility?,
    viewerUserId: UUID,
    likedUserId: UUID,
): PsyncPairPartner? {
    val pair = repository.findPsyncPairPartner(viewerUserId, likedUserId) ?: return null
    // "Hide from people you know", either direction: the other partner is matched without the viewer acting
    // on them, so a viewer hiding from them must not be revealed to them by a match push.
    if (contactBlockVisibility?.isHiddenFrom(viewerUserId, pair.partnerUserId) == true) return null
    if (contactBlockVisibility?.isHiddenFrom(pair.partnerUserId, viewerUserId) == true) return null
    return pair
}

/** The other person in this match. */
internal fun MatchRecord.otherThan(userId: UUID): UUID = if (userA == userId) userB else userA
