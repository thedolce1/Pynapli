package com.pynapli.server.swipe

import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.location.centerFor
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.profiling.profile
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import java.time.Clock
import java.util.UUID

internal class SwipeDeckQueryAction(
    private val repository: SwipeRepository,
    private val blockRepository: BlockRepository?,
    private val subscriptionService: SubscriptionService?,
    private val presenceService: PresenceService?,
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val deckPageBuilder: SwipeDeckPageBuilder,
    private val clock: Clock,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // Lifestyle tags need an age-verified viewer (safety, not payment), as on the Grid and Tonight.
    private val viewerTrustRepository: com.pynapli.server.grid.GridViewerTrustRepository? = null,
    // G3-C "Browse a city": resolves a deck request's browse token to its destination cell.
    private val browseCenters: com.pynapli.server.location.BrowseCenterResolver? = null,
    // S2-2 reach honesty: the viewer's contact reach (`contactReachMeters`) and which dealt cards
    // they would need Select to like (`beyondReach`), from the same policy the like is refused by.
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // S2-2: a thin deck at home relaxes no farther than the contact reach; Travel decks keep relaxing
    // as before, so the relaxation needs to know whether the viewer is travelling.
    private val travelLocationRepository: com.pynapli.server.location.TravelLocationRepository? = null,
) {
    suspend fun queryDeck(
        viewerUserId: UUID,
        request: SwipeDeckRequestDto,
        // Set only for a Psync deck: the other partner of the session. That deck is shared by both, so
        // people hiding from one partner are still dealt (each partner's view leaves out who hides from
        // them, PsyncDeckCoordinator), but a candidate's PARTNER is shown, and counts for Linked /
        // verified couples, only when both partners may see them (PSYNC_SPEC, strictest view).
        psyncPartnerUserId: UUID? = null,
    ): SwipeDeckResponseDto {
        val applyContactBlocks = psyncPartnerUserId == null
        val deckRequest =
            SwipeDeckRequestParser.parse(
                request = request,
                minRadiusMeters = SWIPE_MIN_RADIUS_METERS,
                maxRadiusMeters = SWIPE_MAX_RADIUS_METERS,
                maxLimit = SWIPE_MAX_LIMIT,
            )
        val limit = deckRequest.limit
        val filters = deckRequest.filters
        // Founder decision 2 (2026-11-26): every Swipe filter is free. Lifestyle tags still need age
        // verification. A Psync deck is gated when the session is created or its filters re-suggested
        // (PsyncLifecycleActions), never mid-deal, so it skips this check.
        if (psyncPartnerUserId == null && filters.lifestyleTags.isNotEmpty()) {
            val ageVerified = viewerTrustRepository?.isAgeVerified(viewerUserId) ?: true
            if (!ageVerified) throw SwipeException("AGE_VERIFICATION_REQUIRED")
        }
        val now = clock.instant()
        // G3-C: a browse token deals this deck from the destination's cell, for this viewer only. A
        // Psync deck is the couple's shared deck where they are, so it never browses.
        val browseCenter =
            if (psyncPartnerUserId != null) {
                null
            } else {
                browseCenters.centerFor(viewerUserId, request.browseToken) { throw SwipeException("INVALID_BROWSE_TOKEN") }
            }
        // Fixed radius steps (L-09), as in the Grid: a radius between two steps returns its step, so a
        // slider moved metre by metre can never binary-search where someone is. G3-G: a browsed city
        // deals from at most 100 km, as on the Grid (the 250 and 500 km steps are for home).
        val radiusMeters =
            CoarseLocation.snapRadiusMeters(
                if (browseCenter == null) deckRequest.radiusMeters else deckRequest.radiusMeters.coerceAtMost(SWIPE_BROWSE_RELAX_CAP_METERS),
            )
        val scopeHash =
            SwipeDeckTokenCodec.deckScopeHash(
                viewerUserId = viewerUserId,
                radiusMeters = radiusMeters,
                limit = limit,
                filters = filters,
                dealbreakers = deckRequest.dealbreakers,
                browseCellKey = browseCenter?.cellKey(),
            )
        val cursor =
            request.cursor?.trim()?.takeIf { it.isNotEmpty() }?.let { token ->
                try {
                    deckTokenCodec.decodeCursor(token, viewerUserId, now)
                } catch (error: SwipeDeckTokenException) {
                    throw SwipeException(error.code)
                }
            }
        if (cursor != null && cursor.scopeHash != scopeHash) {
            throw SwipeException(SwipeDeckTokenCodec.INVALID_CURSOR)
        }
        val existingSessionState =
            cursor?.let { decoded ->
                val stored =
                    profile("swipe.deck.session.find") {
                        repository.findDeckSessionState(decoded.sessionId, viewerUserId)
                    } ?: throw SwipeException(SwipeDeckTokenCodec.INVALID_CURSOR)
                val session = stored.session
                if (
                    session.deckSessionTokenHash != decoded.deckSessionTokenHash ||
                    session.scopeHash != decoded.scopeHash ||
                    !session.expiresAt.isAfter(now)
                ) {
                    throw SwipeException(
                        if (!session.expiresAt.isAfter(now)) {
                            SwipeDeckTokenCodec.STALE_DECK_SESSION
                        } else {
                            SwipeDeckTokenCodec.INVALID_CURSOR
                        },
                    )
                }
                stored
            }
        val existingSession = existingSessionState?.session
        val deckSession =
            existingSession?.toIssuedSwipeDeckSession() ?: deckTokenCodec.issueDeckSession(
                viewerUserId = viewerUserId,
                scopeHash = scopeHash,
                now = now,
            )
        val blockedRelatedIds =
            profile("swipe.deck.blocks") {
                blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty()
            }
        // "Hide from people you know": people hiding from this viewer, excluded with the blocks (after
        // the shared ranked window, which stays free of per-viewer exclusions).
        val hiddenFromViewerIds =
            profile("swipe.deck.contactBlocks") {
                if (applyContactBlocks) contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty() else emptySet()
            }
        // Whose partner is never shown (nor counted for Linked / verified couples): people hiding from this
        // viewer; on a Psync deck, from EITHER partner, so neither can infer a partner hidden from them.
        val partnerHiddenIds =
            if (psyncPartnerUserId == null) {
                hiddenFromViewerIds
            } else {
                profile("swipe.deck.psyncContactBlocks") {
                    contactBlockVisibility?.let { it.hiddenFrom(viewerUserId) + it.hiddenFrom(psyncPartnerUserId) }.orEmpty()
                }
            }
        // Blocked people are excluded before ranking, not only from the finished page: a Boost lifts
        // candidates onto the page, and a blocked one must never take a slot.
        // Unmatch (S2-1): an unmatched pair is never dealt to each other again, whatever their decisions
        // say (none is written by the unmatch). On a Psync deck, nobody either partner unmatched.
        val unmatchedIds =
            profile("swipe.deck.unmatches") {
                repository.listUnmatchedUserIds(viewerUserId) +
                    (psyncPartnerUserId?.let { repository.listUnmatchedUserIds(it) }.orEmpty())
            }
        val excludedTargetUserIds =
            existingSessionState?.targetUserIds.orEmpty() + blockedRelatedIds + hiddenFromViewerIds + unmatchedIds
        val startPosition = cursor?.nextPosition ?: 0
        // S2-3: the order rotates per viewer and UTC day; the day is the deck session's, so the pages of
        // one deck keep one order even across midnight.
        val rotationDay = SwipeDeckRotation.day(deckSession.generatedAt)
        // The bounded "they liked you" mix: never on a Psync deck (one partner's likers would show the
        // other partner who liked them).
        val likerSlots = if (psyncPartnerUserId == null) SwipeLikerSlots(viewerUserId, rotationDay) else null
        val dealbreakerSet = deckRequest.dealbreakers
        val lowWaterMark = SwipeDeckRelaxation.lowWaterMark(limit)
        // S2-2: how far this viewer may like without a tie (Free and Social: max(100 km, their home
        // sparse radius), 100 km in Travel mode; null on Select). Only the viewer's own reach, the
        // Grid's value (DestinationReachPolicy.contactReachMetersFor). A Psync deck has no reach rule
        // (Psync likes are not reach-gated), so it carries none.
        val contactReachMeters =
            if (psyncPartnerUserId == null) {
                profile("swipe.deck.contactReach") { destinationReachPolicy?.contactReachMetersFor(viewerUserId) }
            } else {
                null
            }

        // S2-3: the relaxation ladder (SwipeDeckRelaxation.steps: age +-3, +-6, looking-for, lifestyle,
        // verified and Who, then radius). G3-G: a thin home deck may relax its radius up to the 500 km
        // step; a browsed city (G3-C) no farther than 100 km. S2-2 (decided 2026-12-01): at home, Free
        // and Social relax no farther than their contact reach, so relaxation never deals people they
        // cannot like. A radius the viewer picked beyond it stays (the cards carry beyondReach); Travel
        // decks relax as before. Computed only when a deck actually relaxes.
        suspend fun relaxationSteps(): List<SwipeRelaxationStep> {
            val relaxCapMeters =
                when {
                    browseCenter != null -> SWIPE_BROWSE_RELAX_CAP_METERS
                    contactReachMeters == null -> SWIPE_MAX_RADIUS_METERS
                    travelLocationRepository?.findActive(viewerUserId) != null -> SWIPE_MAX_RADIUS_METERS
                    else -> homeRelaxCapMeters(radiusMeters = radiusMeters, contactReachMeters = contactReachMeters)
                }
            return SwipeDeckRelaxation.steps(
                filters = filters,
                radiusMeters = radiusMeters,
                maxRadiusMeters = relaxCapMeters,
                dealbreakers = dealbreakerSet,
            )
        }

        // One page needs limit + 1 cards (the extra says whether another page follows).
        val pageTarget = limit + 1

        suspend fun rank(
            relaxation: List<SwipeRelaxationStep>,
            excluded: Set<UUID>,
            candidates: Set<UUID>?,
            orderWindow: Int,
        ): SwipeDeckResult =
            repository.queryDeck(
                viewerUserId = viewerUserId,
                radiusMeters = radiusMeters,
                limit = pageTarget,
                filters = filters,
                excludedTargetUserIds = excluded,
                // "Linked" treats a partner hiding from the viewer as not shown, as the card does.
                hiddenFromViewerIds = partnerHiddenIds,
                coViewerUserId = psyncPartnerUserId,
                browseCenter = browseCenter,
                rotationDay = rotationDay,
                relaxation = relaxation,
                candidateUserIds = candidates,
                orderWindow = orderWindow,
            )

        // A whole-radius rank: the strict pass, then (when it comes back thin) ONE rank over the whole
        // relaxation ladder (S2-3 review S2), whose cards carry the first rung they pass and come after
        // every in-filter card. Relaxation starts only when the strict pass came back thin, so it already
        // returned everyone who matches the filters. Its natural order is stored on the session (S3).
        suspend fun rankWholeRadius(): RankedDeckPage {
            val strict =
                profile("swipe.deck.repo.queryDeck") {
                    rank(emptyList(), excludedTargetUserIds, null, SwipeDeckNaturalOrder.WINDOW)
                }
            val strictIds = strict.naturalOrder.mapTo(mutableSetOf()) { it.userId } + strict.cards.map { it.userId }
            val strictPage = RankedDeckPage(strict, strict.cards, strict.naturalOrder, strict.naturalOrderComplete, relaxed = false)
            if (!strict.viewerHadLocation || strictIds.size >= lowWaterMark) return strictPage
            val steps = relaxationSteps()
            if (steps.isEmpty()) return strictPage
            val relaxed =
                profile("swipe.deck.repo.queryDeckRelaxed") {
                    rank(steps, excludedTargetUserIds + strictIds, null, SwipeDeckNaturalOrder.WINDOW)
                }
            // Every card of the relaxed rank is outside the viewer's filters (the strict ones are excluded).
            val relaxedCards =
                relaxed.cards
                    .filterNot { it.userId in strictIds }
                    .map { it.copy(outsideYourFilters = true, relaxLevel = it.relaxLevel.coerceAtLeast(1)) }
            val relaxedOrder =
                relaxed.naturalOrder
                    .filterNot { it.userId in strictIds }
                    .map { it.copy(relaxLevel = it.relaxLevel.coerceAtLeast(1)) }
            return RankedDeckPage(
                result = strict,
                cards = strict.cards + relaxedCards,
                naturalOrder = strict.naturalOrder + relaxedOrder,
                naturalOrderComplete = relaxed.naturalOrderComplete,
                relaxed = true,
            )
        }

        // S2-3 review S3: a later page of a session re-ranks only what is left of the session's stored
        // natural order (fresh eligibility, exclusions, likes and card data for those ids), and ranks the
        // whole radius again only when that list runs out or no longer applies (another cell). Null = rank
        // the whole radius.
        suspend fun rankStoredOrder(stored: SwipeDeckNaturalOrder): RankedDeckPage? {
            val remaining = stored.entries.filter { it.userId !in excludedTargetUserIds }
            // The end of a complete, relaxed list is the end of the deck; otherwise a short list ranks
            // again (more people, or the ladder for a thin strict deck).
            val isFinal = stored.complete && stored.relaxed
            if (remaining.isEmpty() || (remaining.count { !it.boosted } < pageTarget && !isFinal)) return null
            val steps = if (stored.relaxed) relaxationSteps() else emptyList()
            val result =
                profile("swipe.deck.repo.queryDeckStored") {
                    rank(steps, excludedTargetUserIds, remaining.mapTo(mutableSetOf()) { it.userId }, remaining.size)
                }
            if (!result.viewerHadLocation || result.viewerCellKey != stored.cellKey) return null
            if (result.cards.count { !it.boosted && !it.beyondWindow } < pageTarget && !isFinal) return null
            return RankedDeckPage(result, result.cards, emptyList(), stored.complete, stored.relaxed)
        }

        val storedOrder = existingSession?.naturalOrder?.let { SwipeDeckNaturalOrder.decode(it) }
        val fromStored = storedOrder?.let { rankStoredOrder(it) }
        val ranked = fromStored ?: rankWholeRadius()
        if (!ranked.result.viewerHadLocation) throw SwipeException("LOCATION_REQUIRED")
        // Stored only when this page ranked the whole radius (page 1, or the list ran out).
        val naturalOrderToStore =
            if (fromStored == null && ranked.naturalOrder.isNotEmpty()) {
                SwipeDeckNaturalOrder(
                    entries = ranked.naturalOrder,
                    cellKey = ranked.result.viewerCellKey,
                    complete = ranked.naturalOrderComplete,
                    relaxed = ranked.relaxed,
                ).encode()
            } else {
                null
            }

        // N1: blocks, hides and partner rules apply BEFORE the layout, so a card that can't be dealt never
        // takes (or decides) a slot. Backstop for a repository that does not apply the exclusion set.
        val eligible =
            ranked.cards
                .filterNot { it.userId in blockedRelatedIds || it.userId in hiddenFromViewerIds }
                // "Verified couples only" means the badge this viewer sees, which a stripped partner
                // takes away.
                .filterNot { filters.verifiedCouplesOnly && it.linkedPartnerUserId in partnerHiddenIds }
                // Partner filters and "No single men" too (PartnerFilterSql already gates this partner out
                // in SQL). For "No single men" the card carries no gender, so any card that loses its
                // partner here is dropped: stricter, never a leak.
                .filterNot {
                    (filters.hasPartnerFilters || filters.excludeSingleMen) && it.linkedPartnerUserId in partnerHiddenIds
                }.map { it.withoutPartnerIn(partnerHiddenIds) }
                // Past the page window only a lift candidate may come onto this page.
                .filter { !it.beyondWindow || it.likerLift > 0 }
        // One layout for the whole page from its real deck position, so the one-in-four Boost cap and the
        // one-in-five liker cap hold across the relaxed rungs and across pages; a liker is lifted only
        // within its own visible group (B1, S1), and a relaxed card is never lifted above an in-filter one.
        val visible =
            SwipeDeckPlacement.arrange(
                items = eligible,
                limit = pageTarget,
                startPosition = startPosition,
                likerSlots = likerSlots,
                isBoosted = { it.boosted },
                likerLift = { if (it.beyondWindow) it.likerLift else 0 },
                isOutside = { it.outsideYourFilters },
                visibleKey = { it.visibleKey() },
            )
        val pageCards = visible.take(limit)
        val presenceLookupIds =
            buildSet {
                pageCards.forEach { card ->
                    add(card.userId)
                    card.linkedPartnerUserId?.let { add(it) }
                }
            }
        val onlineUserIds =
            profile("swipe.deck.presence") {
                onlineSwipeUserIdsFor(presenceService, presenceLookupIds)
            }
        // S2-2: the cards this viewer would be refused a like on, so the app shows the Select upsell
        // before the swipe instead of bouncing the card. Same rule as the like (ties, discoverable
        // targets, effective locations), one query for the page; nothing about distance beyond that.
        val beyondReachUserIds =
            if (contactReachMeters == null || pageCards.isEmpty()) {
                emptySet()
            } else {
                profile("swipe.deck.beyondReach") {
                    destinationReachPolicy?.beyondReachAmong(viewerUserId, pageCards.map { it.userId }, contactReachMeters).orEmpty()
                }
            }
        val pageItems =
            deckPageBuilder.buildPageItems(
                pageCards = pageCards,
                deckSession = deckSession,
                viewerUserId = viewerUserId,
                scopeHash = scopeHash,
                startPosition = startPosition,
                onlineUserIds = onlineUserIds,
                dealtAt = now,
                beyondReachUserIds = beyondReachUserIds,
            )
        profile("swipe.deck.session.upsert") {
            repository.upsertDeckSession(
                session =
                    deckSession
                        .toSwipeDeckSessionRecord(
                            viewerUserId = viewerUserId,
                            scopeHash = scopeHash,
                            radiusMeters = radiusMeters,
                            pageLimit = limit,
                            filterPayload = filters.toPersistedJson(),
                        ).copy(naturalOrder = naturalOrderToStore),
                cards = pageItems.map { it.persistedCard },
            )
        }
        val nextCursor =
            if (visible.size > limit) {
                deckTokenCodec.issueCursor(
                    deckSession = deckSession,
                    viewerUserId = viewerUserId,
                    scopeHash = scopeHash,
                    nextPosition = startPosition + pageItems.size,
                )
            } else {
                null
            }

        return SwipeDeckResponseDto(
            deckSessionId = deckSession.deckSessionId,
            generatedAt = deckSession.generatedAt.toString(),
            items = pageItems.map { it.dto },
            nextCursor = nextCursor,
            // Kept on the wire for shipped clients, which lock chips when it is false: always true now.
            advancedFiltersAllowed = true,
            advancedFiltersApplied = false,
            contactReachMeters = contactReachMeters,
        )
    }
}

/**
 * S2-2: the farthest a thin home deck of a Free or Social viewer relaxes: their contact reach, or the
 * radius they picked when that is already wider (relaxation never narrows a deck). Both are radius
 * steps, so the snapped relaxed radius never passes it.
 */
internal fun homeRelaxCapMeters(
    radiusMeters: Int,
    contactReachMeters: Int,
): Int = maxOf(radiusMeters, contactReachMeters).coerceAtMost(SWIPE_MAX_RADIUS_METERS)

/** One rank's outcome for a page (S2-3 review S3): the cards in natural order and what to store. */
private class RankedDeckPage(
    val result: SwipeDeckResult,
    val cards: List<SwipeCardRecord>,
    val naturalOrder: List<SwipeDeckNaturalEntry>,
    val naturalOrderComplete: Boolean,
    val relaxed: Boolean,
)

/** Hidden distance: one visible "band" (the card shows no distance). */
private const val HIDDEN_DISTANCE_BAND = -1

/**
 * S2-3 review B1: everything a card shows that the deck order depends on: the relaxation rung ("Outside
 * your filters", and the filters it is outside of), the rank tier (a photo or none), the soft score (the
 * verified badges, with "Prefer verified") and the public distance band (or hidden). Within one key the
 * order carries no information, so a liker is lifted only within its own key (SwipeDeckPlacement).
 */
internal data class SwipeVisibleKey(
    val relaxLevel: Int,
    val rankTier: Int,
    val softScore: Int,
    val distanceBand: Int,
)

internal fun SwipeCardRecord.visibleKey(): SwipeVisibleKey =
    SwipeVisibleKey(
        relaxLevel = relaxLevel,
        rankTier = rankTier,
        softScore = softScore,
        distanceBand = if (showDistance) distanceMeters.toPublicDistanceMeters() else HIDDEN_DISTANCE_BAND,
    )
