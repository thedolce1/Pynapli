package com.pynapli.server.swipe

import com.pynapli.server.distance.CoarseLocation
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
    // S2-7: dots only for members the Swipe deck could show (onlineSwipeUserIdsFor).
    private val presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
) {
    suspend fun queryDeck(
        viewerUserId: UUID,
        request: SwipeDeckRequestDto,
        // Set only for a Psync deck: the other partner of the session. That deck is shared by both, so
        // people hiding from one partner are still dealt (each partner's view leaves out who hides from
        // them, PsyncDeckCoordinator), but a candidate's PARTNER is shown, and counts for Linked /
        // verified couples, only when both partners may see them (PSYNC_SPEC, strictest view).
        psyncPartnerUserId: UUID? = null,
        // P-4 M12: a Psync deal's extra exclusions (people both partners already answered in an earlier
        // Psync session within 30 days), left out before ranking so they never take an oversampled slot.
        psyncExcludedUserIds: Set<UUID> = emptySet(),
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
        // S2-4a mutual match: "Matches you" by default, "Everyone" on request. A Psync deck is always
        // dealt as Everyone with the couple's kind (SwipeMutualMatch.psync: who-can-like-me still holds).
        val showEveryone = psyncPartnerUserId != null || request.showEveryone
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
                // Only the solo toggle: a Psync deck is always Everyone, so its scope (and its cursors from
                // before S2-4a) stays as it was.
                showEveryone = psyncPartnerUserId == null && request.showEveryone,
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
        // S2-4a "Who can like me", the reversed partner gate: contact blocks are deliberately NOT read here
        // (always empty). Reading the partner's contact blocks would let a couple confirm whose email an
        // address is by watching this member's deck (ContactBlockVisibility: nothing the blocker observes may
        // depend on a block). Accepted residual: a target the partner contact-blocks still reads them as a couple.
        val likerPartnerHidesFrom = emptySet<UUID>()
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
            existingSessionState?.targetUserIds.orEmpty() + blockedRelatedIds + hiddenFromViewerIds + unmatchedIds +
                (if (psyncPartnerUserId != null) psyncExcludedUserIds else emptySet())
        val startPosition = cursor?.nextPosition ?: 0
        // S2-3: the order rotates per viewer and UTC day; the day is the deck session's, so the pages of
        // one deck keep one order even across midnight.
        // Likes never touch the order (S2-3 review, founder decision 2026-12-02): a Free member's deck must
        // not tell them who liked them (Likes You is a paid list). The one exception is disclosed by its
        // sender: a Pineapple Like opens the page with a visible badge (S2-3b, SwipeDeckPineapple).
        val rotationDay = SwipeDeckRotation.day(deckSession.generatedAt)
        val dealbreakerSet = deckRequest.dealbreakers
        val lowWaterMark = SwipeDeckRelaxation.lowWaterMark(limit)
        // S2-2: how far this viewer may like without a tie (Free and Social: max(100 km, their home
        // sparse radius), 100 km in Travel mode; null on Select). Only the viewer's own reach, the
        // Grid's value (DestinationReachPolicy.contactReachMetersFor). A Psync deck carries none: its radius
        // is already capped at the couple's plan reach before it gets here (P-4, PsyncDeckCoordinator).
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
                    travelLocationRepository?.findActiveHeld(viewerUserId) != null -> SWIPE_MAX_RADIUS_METERS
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
            expectedCellKey: String? = null,
            everyone: Boolean = showEveryone,
            limitOverride: Int? = null,
        ): SwipeDeckResult =
            repository.queryDeck(
                viewerUserId = viewerUserId,
                radiusMeters = radiusMeters,
                limit = limitOverride ?: pageTarget,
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
                expectedCellKey = expectedCellKey,
                showEveryone = everyone,
                likerPartnerHidesFrom = likerPartnerHidesFrom,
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
            // P-4 M2: a Psync deck is dealt on the agreed filters strictly. Widening is a suggestion the
            // partner approves (the deck-empty screen), never a silent relaxation, so a short deck is dealt
            // as is and an empty one is PSYNC_DECK_EMPTY.
            if (psyncPartnerUserId != null) return strictPage
            val steps = relaxationSteps()
            if (steps.isEmpty()) return strictPage
            val relaxed =
                profile("swipe.deck.repo.queryDeckRelaxed") {
                    rank(steps, excludedTargetUserIds + strictIds, null, SwipeDeckNaturalOrder.WINDOW)
                }
            // Every card of the relaxed rank is outside the viewer's filters (the strict ones are excluded),
            // so none of them is a Pineapple card (S2-3b: the viewer's own filters only).
            val relaxedCards =
                relaxed.cards
                    .filterNot { it.userId in strictIds }
                    .map { it.copy(outsideYourFilters = true, pineappleLikedAt = null, pineappleNote = null) }
            val relaxedOrder = relaxed.naturalOrder.filterNot { it.userId in strictIds }
            return RankedDeckPage(
                result = strict,
                cards = strict.cards + relaxedCards,
                naturalOrder = strict.naturalOrder + relaxedOrder,
                naturalOrderComplete = relaxed.naturalOrderComplete,
                relaxed = true,
            )
        }

        // S2-3 review S3: a later page of a session re-ranks only what is left of the session's stored
        // natural order (fresh eligibility, exclusions and card data for those ids), and ranks the
        // whole radius again only when that list runs out or no longer applies (another cell). Null = rank
        // the whole radius.
        suspend fun rankStoredOrder(stored: SwipeDeckNaturalOrder): RankedDeckPage? {
            val remaining = stored.entries.filter { it.userId !in excludedTargetUserIds }
            // S2-3b review: ids stored only for a Pineapple Like past the order window. They sit after
            // everyone the window left out, so they never count toward a full page.
            val pineappleOnlyIds = remaining.filter { it.pineappleOnly }.mapTo(mutableSetOf()) { it.userId }
            // The end of a complete, relaxed list is the end of the deck; otherwise a short list ranks
            // again (more people, or the ladder for a thin strict deck).
            val isFinal = stored.complete && stored.relaxed
            if (remaining.isEmpty() || (remaining.count { !it.boosted && !it.pineappleOnly } < pageTarget && !isFinal)) return null
            val steps = if (stored.relaxed) relaxationSteps() else emptyList()
            val result =
                profile("swipe.deck.repo.queryDeckStored") {
                    rank(steps, excludedTargetUserIds, remaining.mapTo(mutableSetOf()) { it.userId }, remaining.size, stored.cellKey)
                }
            if (!result.viewerHadLocation || result.viewerCellKey != stored.cellKey) return null
            // A Pineapple-only id is dealt from the stored order only as one of this page's front Pineapple
            // cards (badged). Rewound, retired, past its Travel tail or simply not among the newest, it
            // is left for the next whole-radius rank to place in its natural band: dealt here, after the
            // window, it would land ahead of nearer people the window left out, and unbadged it would
            // say "someone Pineapple-liked you and took it back".
            val frontPineappleIds =
                result.cards
                    .filter { it.pineappleLikedAt != null && !it.outsideYourFilters }
                    .sortedByDescending { it.pineappleLikedAt }
                    .take(SwipeDeckPineapple.FRONT_MAX)
                    .mapTo(mutableSetOf()) { it.userId }
            val cards = result.cards.filter { it.userId !in pineappleOnlyIds || it.userId in frontPineappleIds }
            if (cards.count { !it.boosted && it.userId !in pineappleOnlyIds } < pageTarget && !isFinal) return null
            return RankedDeckPage(result, cards, emptyList(), stored.complete, stored.relaxed)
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
        // One layout for the whole page from its real deck position, so the one-in-four Boost cap holds
        // across the relaxed rungs and across pages, and a relaxed card is never lifted above an in-filter
        // one. Unboosted cards keep the rank's order exactly, except the disclosed exception (S2-3b,
        // SwipeDeckPineapple): the newest live Pineapple Likes on the viewer (at most three, on the
        // viewer's own filters, never on a Psync deck) open the page, badged. Ordinary likes never move
        // a card. Recomputed on every page from the ids that page ranks (a stored-order page sees no new
        // sender until the next whole-radius rank); dealt cards are excluded as always, so nothing is
        // dealt twice or skipped.
        val visible =
            SwipeDeckPlacement.arrange(
                items = eligible,
                limit = pageTarget,
                startPosition = startPosition,
                isBoosted = { it.boosted },
                isOutside = { it.outsideYourFilters },
                pineappleLikedAt = { card -> card.pineappleLikedAt.takeUnless { card.outsideYourFilters } },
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
                onlineSwipeUserIdsFor(presenceService, presenceLookupIds, presenceVisibility)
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
        // L6 (Psync P-1): a Psync deal is stored only as the session's own cards (psync_session_cards, with
        // their own tokens). Writing it here too would mark up to the whole oversampled rank as dealt to the
        // initiator in solo Swipe, which the live-presence watch bound (RecentlyDealtLookup) and the solo
        // action's dealt-card check read. So a Psync rank persists nothing and issues no cursor.
        if (psyncPartnerUserId == null) {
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
        }
        val nextCursor =
            if (psyncPartnerUserId == null && visible.size > limit) {
                deckTokenCodec.issueCursor(
                    deckSession = deckSession,
                    viewerUserId = viewerUserId,
                    scopeHash = scopeHash,
                    nextPosition = startPosition + pageItems.size,
                )
            } else {
                null
            }

        // S2-4a honest empty state: a "Matches you" first page that came back empty (after relaxation)
        // asks ONE cheap question, whether "Everyone" would deal anyone (one rank, a few cards, the whole
        // ladder; who-can-like-me still applies). A few, not one: the blocked / hidden backstop below may
        // drop a card, and one dropped card must not read as "nobody". Solo decks only; never on later
        // pages. Says nothing about who.
        val everyoneWouldShowMore =
            if (psyncPartnerUserId == null && !showEveryone && cursor == null && pageItems.isEmpty()) {
                profile("swipe.deck.everyoneProbe") {
                    rank(
                        relaxation = relaxationSteps(),
                        excluded = excludedTargetUserIds,
                        candidates = null,
                        orderWindow = 1,
                        everyone = true,
                        limitOverride = EVERYONE_PROBE_LIMIT,
                    ).cards.any { it.userId !in blockedRelatedIds && it.userId !in hiddenFromViewerIds }
                }
            } else {
                false
            }

        // S2-6a: the Free like cap, so the app knows it is at 0 before a like is refused. Solo decks only:
        // a Psync deck carries none (Psync likes never count: P-3 delivers only the likes both partners
        // made, uncounted, and a like one partner made alone is never delivered). Reads only the
        // viewer's own window.
        val likeAllowance =
            if (psyncPartnerUserId == null) {
                subscriptionService?.getPolicy(viewerUserId)?.swipeLikeCap()?.let { cap ->
                    profile("swipe.deck.likeAllowance") { repository.findLikeAllowance(viewerUserId, cap, clock.instant()) }
                }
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
            everyoneWouldShowMore = everyoneWouldShowMore,
            likesRemaining = likeAllowance?.remaining,
        )
    }
}

/** S2-4a: cards the empty-state "Everyone" probe asks for (a few, so the backstop filter can't zero it). */
internal const val EVERYONE_PROBE_LIMIT = 5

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
