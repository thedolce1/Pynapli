package com.pynapli.server.grid

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.discovery.DiscoveryCursorCodec
import com.pynapli.server.discovery.DiscoveryCursorException
import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.discovery.discoveryFiltersFrom
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.distance.toPublicDistanceLabel
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.location.BrowseCenterResolver
import com.pynapli.server.location.centerFor
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.media.MediaImageSet
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.presence.GridActiveAgo
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.profiling.profile
import com.pynapli.server.profiling.profileCount
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.GridCardDto
import com.pynapli.shared.network.dto.GridCountResponseDto
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.network.dto.GridQueryResponseDto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

class GridService(
    private val repository: GridRepository,
    private val cursorCodec: DiscoveryCursorCodec = DiscoveryCursorCodec("pynapli-local-dev-discovery-cursor-secret"),
    private val presenceService: PresenceService? = null,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val blockRepository: BlockRepository? = null,
    private val hiddenProfileRepository: HiddenProfileRepository? = null,
    private val subscriptionService: SubscriptionService? = null,
    private val viewerTrustRepository: GridViewerTrustRepository? = null,
    private val rateLimitService: RateLimitService? = null,
    // "Hide from people you know": people hiding from this viewer, applied with blocks and hides
    // after the shared ranked window (never inside it).
    private val contactBlockVisibility: ContactBlockVisibility? = null,
    // Buckets the cards' activeAgo keys (plan G11).
    private val clock: Clock = Clock.systemUTC(),
    // Section 3: opaque per-viewer ids for locked cards. Production derives it from the cursor secret.
    private val lockedCardTokens: LockedGridCardTokens = LockedGridCardTokens("pynapli-local-dev-discovery-cursor-secret"),
    // G2-2: tile photos use the server-made thumbnail when ready, with stable cache keys.
    private val mediaImages: MediaImageResolver? = null,
    // G3-C "Browse a city": resolves a request's browse token to the destination cell it ranks from.
    private val browseCenters: BrowseCenterResolver? = null,
    // G3-G: the viewer's own contact reach, for the "needs Select" line when the Grid shows people
    // farther than it (a widened or a picked 250/500 km home Grid).
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
) {
    suspend fun queryGrid(
        viewerUserId: UUID,
        request: GridQueryRequestDto,
    ): GridQueryResponseDto {
        profile("grid.rateLimit") { requireGridQueryRateLimit(viewerUserId) }
        // G3-C: a browse token ranks this page from the destination's cell, for this viewer only. It is
        // part of every cursor scope below, so a browse cursor never continues nearby or the reverse.
        val browseCenter = browseCenterFor(viewerUserId, request)
        val radiusMeters =
            profile("grid.radius") {
                // L-09: snap UP to a fixed step so the radius cannot be binary-searched.
                gridRadiusMeters(request.radiusMeters, browseCenter)
            }
        val filters =
            profile("grid.filters") { gridFiltersFrom(request) }
        profile("grid.lifestyleGate") { requireLifestyleFilterAccess(viewerUserId, filters) }
        // Founder decision 2 (2026-11-26, Grindr model): every Grid filter is free on every plan. The
        // only filter gate is age verification for lifestyle tags (safety, above). Plans buy depth
        // (locked cards), saved presets and Boost. advancedFiltersApplied stays on the wire, always false.
        val advancedFiltersApplied = false
        val policy =
            profile("grid.entitlement") {
                subscriptionService?.getPolicy(viewerUserId) ?: EntitlementPolicy.unrestricted()
            }
        // L-07: never fewer than MIN_PAGE_SIZE cards per request (a one-card page lets a client probe
        // the ranking card by card). Only the tier depth cap below can make a final page shorter.
        val pageLimit = request.limit.coerceIn(MIN_PAGE_SIZE, maxOf(MIN_PAGE_SIZE, minOf(MAX_LIMIT, policy.gridPageLimit)))
        // Section 3 paywall on tap. The tier depth is where locking starts; a client that accepts locked
        // cards keeps paging past it with locked cards (no identity). G3-D: on Free and Social that locked
        // window has no end (gridLockedPreviewDepth is Int.MAX_VALUE), so paging stops only when the
        // ranked people run out, as on Select.
        // Everything here comes from the server-read entitlement and the sealed seen count, never from
        // the client. A client that doesn't opt in stops at the depth exactly as before.
        val lockedFrom = policy.gridResultDepthLimit
        val lockingApplies = request.acceptLockedCards && policy.gridLockedPreviewDepth > lockedFrom
        val servedDepth = if (lockingApplies) policy.gridLockedPreviewDepth else lockedFrom
        val depthLimited = servedDepth != Int.MAX_VALUE

        // The one cursor scope recipe: [scopeLimit] is the page size, [widenedTo] the sparse ladder step
        // a widened page was searched at (null when not widened).
        fun gridScope(
            scopeLimit: Int,
            widenedTo: Int?,
        ): String =
            DiscoveryCursorCodec.gridScopeHash(
                viewerUserId = viewerUserId,
                radiusMeters = widenedTo ?: radiusMeters,
                limit = scopeLimit,
                filters = filters,
                onlineOnly = request.onlineOnly,
                widenedFromRadiusMeters = if (widenedTo != null) radiusMeters else null,
                acceptLockedCards = request.acceptLockedCards,
                // G2-1: Visiting soon has its own keyset order (arrival day first), so its cursors never
                // continue Nearby. Part of every scope, the page-size fallbacks included.
                visitingSoonOnly = request.visitingSoonOnly,
                browseCellKey = browseCenter?.cellKey(),
            )
        val cursorScopeHash = profile("grid.cursorScope") { gridScope(pageLimit, widenedTo = null) }
        // Sparse-area widening (plan G10, G3-G ladder) pages under its own scope: the step searched plus
        // the radius the viewer asked for. The client keeps sending its own radius, so a follow-up cursor
        // that does not decode under the normal scope is tried under each ladder step. All are sealed, so
        // none can be forged, and a widened cursor continues only the request that produced it.
        // G3-C browsing widens no farther than 100 km, as before: the wider steps are the HOME grid's.
        val widenSteps =
            if (request.visitingSoonOnly) {
                emptyList<Int>()
            } else {
                SparseGridLadder.stepsAbove(
                    radiusMeters,
                    capMeters = if (browseCenter == null) SparseGridLadder.HOME_CAP_METERS else SparseGridLadder.BROWSE_CAP_METERS,
                )
            }
        var continuingRadius: Int? = null

        fun decodeOrNull(
            token: String,
            scope: String,
        ): GridCursorAnchor? =
            try {
                cursorCodec.decodeGridCursor(token, scope)
            } catch (_: DiscoveryCursorException) {
                null
            }
        // G2-2 ticket 4: page size follows the plan, and a plan change between two pages (an upgrade, a
        // lapse) changes it. A cursor sealed under another plan's page size still continues: it is the
        // same sealed position (keyset anchor + seen count), only the page length differs, so the next
        // page uses this plan's size and is re-sealed under it. Old clients keep sending 60 and match first.
        val otherPageSizes = GRID_TIER_PAGE_SIZES.filter { it != pageLimit }
        val cursor =
            profile("grid.cursorDecode") {
                request.cursor?.let { token ->
                    decodeOrNull(token, cursorScopeHash)
                        ?: widenSteps.firstNotNullOfOrNull { step ->
                            decodeOrNull(token, gridScope(pageLimit, widenedTo = step))?.also { continuingRadius = step }
                        }
                        ?: otherPageSizes.firstNotNullOfOrNull { size -> decodeOrNull(token, gridScope(size, widenedTo = null)) }
                        ?: otherPageSizes.firstNotNullOfOrNull { size ->
                            widenSteps.firstNotNullOfOrNull { step ->
                                decodeOrNull(token, gridScope(size, widenedTo = step))?.also { continuingRadius = step }
                            }
                        }
                        ?: throw GridException("INVALID_GRID_CURSOR")
                }
            }
        val seenBefore = cursor?.seenCount ?: 0
        val remainingVisible = remainingGridResults(servedDepth, seenBefore)
        val limit = pageLimit.coerceAtMost(remainingVisible)
        if (limit <= 0) {
            return GridQueryResponseDto(
                items = emptyList(),
                nextCursor = null,
                advancedFiltersApplied = advancedFiltersApplied,
                resultLimitReached = depthLimited,
                resultLimitTier = policy.tier.takeIf { depthLimited },
                lockedFromIndex = lockedFrom.takeIf { lockingApplies },
                unlockTier = policy.gridUnlockTier.takeIf { lockingApplies },
                pageSize = pageLimit,
            )
        }

        // Section 3 scraping guard: a page reaching into the locked window also spends the tighter
        // locked-page budget (on top of GRID_QUERY), before any ranking work is done.
        if (lockingApplies && seenBefore + limit > lockedFrom) {
            profile("grid.lockedRateLimit") { requireLockedPageRateLimit(viewerUserId) }
        }

        // Online-only pages under-fill because presence is filtered AFTER the SQL (presence lives in
        // Redis, not the DB): a page of `limit` ranked candidates can lose most rows to the online
        // filter. Over-fetch a bounded larger candidate window when onlineOnly so the page still fills
        // to `limit`; the cursor is rebuilt from the last KEPT card below. Default (non-online) queries
        // fetch exactly `limit`, unchanged.
        val fetchLimit =
            if (request.onlineOnly) {
                (limit * ONLINE_OVERFETCH_MULTIPLIER).coerceAtMost(MAX_ONLINE_FETCH)
            } else {
                limit
            }

        val blockedRelatedIds =
            profile("grid.blockList") {
                blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty()
            }
        // Profiles the viewer hid, plus anyone hiding from the viewer (contact blocks): both drop the
        // card and strip the partner mini, the same way.
        val hiddenFromViewerIds =
            profile("grid.contactBlocks") {
                contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
            }
        val hiddenProfileIds =
            profile("grid.hiddenProfiles") {
                hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty() + hiddenFromViewerIds
            }
        profile("grid.presenceRefresh") { refreshViewerPresence(viewerUserId) }

        // One ranked page at [queryRadius] with every per-viewer exclusion applied: what the viewer
        // would actually see. Run once, or twice when a sparse first page widens.
        suspend fun visiblePage(queryRadius: Int): VisiblePage {
            profileCount("grid.rank.pass")
            val result =
                profile("grid.repository") {
                    if (request.visitingSoonOnly) {
                        // Every Grid filter, soonest arrival first, paged by its own cursor. Blocks, hides
                        // and contact blocks are applied in SQL (so pages fill) and again below.
                        // G3-C: Visiting soon is never browsed: it lists trips into the viewer's own area
                        // (who is coming to where they are), whatever city they are browsing.
                        repository.queryVisitingSoon(viewerUserId, queryRadius, fetchLimit, filters, cursor, hiddenFromViewerIds, null)
                    } else {
                        // The contact-block set goes in too: "Linked" must treat a partner hiding from
                        // the viewer as not shown, exactly as the card below strips their mini.
                        repository.queryNearby(viewerUserId, queryRadius, fetchLimit, filters, cursor, hiddenFromViewerIds, browseCenter)
                    }
                }
            if (!result.viewerHadLocation) throw GridException("LOCATION_REQUIRED")
            val discoverableCards =
                profile("grid.visibility") { result.cards.visibleToViewer(blockedRelatedIds, hiddenProfileIds, filters) }
            val onlineUserIds = profile("grid.presenceLookup") { onlineUserIdsFor(discoverableCards) }
            val filteredCards =
                profile("grid.onlineFilter") {
                    if (request.onlineOnly) {
                        discoverableCards.filter { it.userId in onlineUserIds }
                    } else {
                        discoverableCards
                    }
                }
            return VisiblePage(result = result, filteredCards = filteredCards, onlineUserIds = onlineUserIds)
        }

        // Plan G10 / G3-G sparse areas (GRID_IMPLEMENTATION_SPEC "Sparse widening ladder"): like Grindr,
        // whose grid is the nearest people whatever the distance, a first page at the requested radius
        // showing fewer than SPARSE_FIRST_PAGE people is ranked again one ladder step out (100, then
        // 250, then 500 km), stopping at the first step that holds enough people or at the cap. Each
        // step is a superset that starts with the same nearby people. The widened answer pages normally
        // under its own cursor scope (above), and every filter still applies: only distance relaxes.
        // Location privacy is unchanged: each pass is the same cell-to-cell rank at a fixed radius step.
        // Cost: a city's first pass fills and nothing more runs; a wide step's candidate pool is capped
        // (CoarseLocation.WIDE_POOL_CAP), so even a filtered metro request climbing to 500 km is bounded.
        val queryRadius = continuingRadius ?: radiusMeters
        var page = visiblePage(queryRadius)
        var searchedRadius = queryRadius
        if (cursor == null) {
            for (step in widenSteps) {
                if (page.filteredCards.size >= minOf(SPARSE_FIRST_PAGE, limit)) break
                profileCount("grid.rank.widenPass")
                val wider = profile("grid.repositoryWiden") { visiblePage(step) }
                // Each step is a superset (CoarseLocation.nearbyIdsSql); never trade a page for a smaller one.
                if (wider.filteredCards.size < page.filteredCards.size) break
                page = wider
                searchedRadius = step
            }
        }
        val widenedTo = searchedRadius.takeIf { it != radiusMeters }
        val widened = widenedTo != null
        val result = page.result
        val filteredCards = page.filteredCards
        val onlineUserIds = page.onlineUserIds

        // Over-fetch reconciliation: return exactly the requested page and rebuild the cursor from the
        // last KEPT card. When more matches remain in the fetched window, the next page resumes after
        // the last kept card; otherwise it resumes past the fetched window (the repository anchor).
        val pageCards = filteredCards.take(limit)
        val moreInFetchedWindow = filteredCards.size > limit
        val now = clock.instant()
        val images =
            profile("grid.images") {
                mediaImages.forAssetsOrOriginals(
                    mediaAssetUrlResolver,
                    pageCards.flatMap { listOf(it.thumbnailMediaAssetId, it.linkedPartnerThumbnailMediaAssetId) },
                )
            }
        val dtoCards =
            profile("grid.dto") {
                pageCards.mapIndexed { index, card ->
                    // Locked by overall position, so a page can straddle the boundary (Social's 600 is
                    // not a multiple of every page size).
                    if (lockingApplies && seenBefore + index >= lockedFrom) {
                        card.toLockedGridCardDto(
                            token = lockedCardTokens.tokenFor(viewerUserId, card.userId),
                            onlineUserIds = onlineUserIds,
                            mediaAssetUrlResolver = mediaAssetUrlResolver,
                            images = images,
                        )
                    } else {
                        card.toGridCardDto(onlineUserIds, mediaAssetUrlResolver, now, images)
                    }
                }
            }
        // G3-G: when this home Grid reaches past 100 km (widened, or a picked 250/500 km step), say how
        // far the viewer may start contact on their plan, if that is short of what the Grid shows. Only
        // the viewer's own reach (DestinationReachPolicy), never anything about the people shown. A
        // browsed city has its own Select banner (G3-C).
        val shownRadius = widenedTo ?: radiusMeters
        val contactReachMeters =
            if (browseCenter == null && shownRadius > com.pynapli.server.location.DestinationReachPolicy.REACH_METERS) {
                profile("grid.contactReach") { destinationReachPolicy?.contactReachMetersFor(viewerUserId) }?.takeIf { it < shownRadius }
            } else {
                null
            }
        val seenCount = seenBefore + dtoCards.size
        val effectiveNextAnchor =
            when {
                moreInFetchedWindow -> pageCards.lastOrNull()?.toCursorAnchor()
                else -> result.nextCursorAnchor
            }
        // For a client that doesn't opt in this is the tier depth, as before. For one that does, the
        // locked window is unbounded (G3-D), so it is never set: the Grid ends only when candidates do
        // (lockedFromIndex/unlockTier mark where the paywall starts).
        val resultLimitReached =
            effectiveNextAnchor != null &&
                depthLimited &&
                seenCount >= servedDepth
        val nextScopeHash = if (widenedTo != null) gridScope(pageLimit, widenedTo = widenedTo) else cursorScopeHash
        val nextCursor =
            effectiveNextAnchor
                ?.takeUnless { resultLimitReached }
                ?.let { cursorCodec.encodeGridCursor(nextScopeHash, it.copy(seenCount = seenCount)) }
        // Signalled on the page holding a locked card, every later page, and the page whose next page
        // starts locked (an unlocked page ending exactly at the depth).
        val lockSignal =
            lockingApplies &&
                (seenCount > lockedFrom || (seenCount >= lockedFrom && nextCursor != null))

        return GridQueryResponseDto(
            items = dtoCards,
            nextCursor = nextCursor,
            advancedFiltersApplied = advancedFiltersApplied,
            resultLimitReached = resultLimitReached,
            resultLimitTier = policy.tier.takeIf { resultLimitReached },
            widened = widened,
            widenedRadiusMeters = widenedTo,
            contactReachMeters = contactReachMeters,
            lockedFromIndex = lockedFrom.takeIf { lockSignal },
            unlockTier = policy.gridUnlockTier.takeIf { lockSignal },
            pageSize = pageLimit,
        )
    }

    /**
     * The filter sheet's "Show N people" count (plan G2-4). It parses the request with the Grid's own
     * [gridFiltersFrom], applies the same age gate, ranks with the same SQL (for this viewer, never from
     * the shared window), and drops the same people after it ([visibleToViewer], online presence), so it
     * never counts anyone the Grid would not show. It counts at most the Grid's served depth for this
     * plan (locked cards included only when the client opts in, as on the Grid) and at most
     * [GRID_COUNT_CAP]; [GridCountResponseDto.atLeast] says more match. Since G3-D an opted-in Free or
     * Social client's served depth is unbounded, so the count is "up to 500" on every plan (locked
     * people included); a client that doesn't opt in still counts up to its tier depth (Free 60). It counts at the radius asked,
     * so a sparse first page that the Grid widens shows more people than the count, never fewer.
     */
    suspend fun countGrid(
        viewerUserId: UUID,
        request: GridQueryRequestDto,
    ): GridCountResponseDto {
        val decision = rateLimitService?.check(viewerUserId, RateLimitedAction.GRID_COUNT)
        if (decision != null && !decision.allowed) throw GridException("RATE_LIMITED")
        val browseCenter = browseCenterFor(viewerUserId, request)
        val radiusMeters = gridRadiusMeters(request.radiusMeters, browseCenter)
        val filters = gridFiltersFrom(request)
        requireLifestyleFilterAccess(viewerUserId, filters)
        val policy = subscriptionService?.getPolicy(viewerUserId) ?: EntitlementPolicy.unrestricted()
        val lockingApplies = request.acceptLockedCards && policy.gridLockedPreviewDepth > policy.gridResultDepthLimit
        val servedDepth = if (lockingApplies) policy.gridLockedPreviewDepth else policy.gridResultDepthLimit
        val cap = minOf(GRID_COUNT_CAP, servedDepth)

        val blockedRelatedIds = blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty()
        val hiddenFromViewerIds = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        val hiddenProfileIds = hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty() + hiddenFromViewerIds
        // Keyed on everything that decides the answer: the sealed filter scope (viewer included), the
        // plan's cap, and this viewer's current blocks and hides, so a hide never leaves a stale count.
        val cacheKey =
            buildString {
                append(
                    DiscoveryCursorCodec.gridScopeHash(
                        viewerUserId = viewerUserId,
                        radiusMeters = radiusMeters,
                        limit = cap,
                        filters = filters,
                        onlineOnly = request.onlineOnly,
                        acceptLockedCards = request.acceptLockedCards,
                        visitingSoonOnly = request.visitingSoonOnly,
                        browseCellKey = browseCenter?.cellKey(),
                    ),
                )
                append('|').append((blockedRelatedIds.sorted() + hiddenProfileIds.sorted()).hashCode())
            }
        countCache.get(cacheKey, clock.instant())?.let { return it }

        val ranked =
            if (request.visitingSoonOnly) {
                repository.queryVisitingSoon(viewerUserId, radiusMeters, cap, filters, null, hiddenFromViewerIds, null)
            } else {
                repository.queryNearbyForCount(viewerUserId, radiusMeters, cap, filters, hiddenFromViewerIds, browseCenter)
            }
        if (!ranked.viewerHadLocation) throw GridException("LOCATION_REQUIRED")
        val visible = ranked.cards.visibleToViewer(blockedRelatedIds, hiddenProfileIds, filters)
        val kept =
            if (request.onlineOnly) {
                val online = onlineUserIdsFor(visible)
                visible.filter { it.userId in online }
            } else {
                visible
            }
        val response =
            GridCountResponseDto(
                count = kept.size.coerceAtMost(cap),
                atLeast = ranked.nextCursorAnchor != null || kept.size > cap,
            )
        countCache.put(cacheKey, response, clock.instant())
        return response
    }

    private val countCache = GridCountCache()

    /**
     * The radius step a request searches (L-09: snapped UP to a fixed step). G3-G: a browsed city (G3-C)
     * searches at most 100 km, whatever radius the client sends: the 250 and 500 km steps are for a
     * member's own sparse home area, and Explore browses one city, not a region around it.
     */
    private fun gridRadiusMeters(
        requestedMeters: Int,
        browseCenter: BrowseCenter?,
    ): Int {
        val max = if (browseCenter == null) MAX_RADIUS_METERS else SparseGridLadder.BROWSE_CAP_METERS
        return CoarseLocation.snapRadiusMeters(requestedMeters.coerceIn(MIN_RADIUS_METERS, max))
    }

    /** The request's browse centre, or null when not browsing; a stale or foreign token is refused. */
    private fun browseCenterFor(
        viewerUserId: UUID,
        request: GridQueryRequestDto,
    ): BrowseCenter? = browseCenters.centerFor(viewerUserId, request.browseToken) { throw GridException("INVALID_BROWSE_TOKEN") }

    private suspend fun requireGridQueryRateLimit(viewerUserId: UUID) {
        val decision = rateLimitService?.check(viewerUserId, RateLimitedAction.GRID_QUERY) ?: return
        if (!decision.allowed) throw GridException("RATE_LIMITED")
    }

    private suspend fun requireLockedPageRateLimit(viewerUserId: UUID) {
        val decision = rateLimitService?.check(viewerUserId, RateLimitedAction.GRID_LOCKED_PAGE) ?: return
        if (!decision.allowed) throw GridException("RATE_LIMITED")
    }

    private suspend fun refreshViewerPresence(viewerUserId: UUID) {
        // Throttled (one write a minute); the auth hook usually claimed it already for this request.
        runCatching { presenceService?.touch(viewerUserId) }
    }

    private suspend fun onlineUserIdsFor(cards: List<GridCardRecord>): Set<UUID> =
        runCatching {
            presenceService?.onlineUserIds(cards.map { it.userId }).orEmpty()
        }.getOrDefault(emptySet())

    private suspend fun requireLifestyleFilterAccess(
        viewerUserId: UUID,
        filters: DiscoveryFilters,
    ) {
        if (filters.lifestyleTags.isEmpty()) return
        val verified = viewerTrustRepository?.isAgeVerified(viewerUserId) ?: true
        if (!verified) throw GridException("AGE_VERIFICATION_REQUIRED")
    }

    companion object {
        private const val MIN_RADIUS_METERS = 1_000

        // G3-G: the largest radius step a member can pick (DiscoveryRadiusSteps); Explore is for farther.
        private const val MAX_RADIUS_METERS = SparseGridLadder.HOME_CAP_METERS
        private const val MAX_LIMIT = 120
        const val MIN_PAGE_SIZE = 12

        // G2-2 ticket 4: the page sizes the plans use (SubscriptionPolicy: Free 60, Social 90, Select 120).
        // A cursor sealed under any of them continues under the viewer's current plan.
        internal val GRID_TIER_PAGE_SIZES: List<Int> = listOf(60, 90, MAX_LIMIT)

        // Plan G10 / G3-G: a first page showing fewer people than this climbs the sparse ladder.
        const val SPARSE_FIRST_PAGE = SparseGridLadder.SPARSE_FIRST_PAGE

        // Plan G2-4: the filter sheet count stops here ("500+").
        const val GRID_COUNT_CAP = 500

        // Online-only over-fetch: presence is filtered after SQL, so fetch this many times the page
        // size (bounded) to fill the page from the online subset without unbounded DB work.
        private const val ONLINE_OVERFETCH_MULTIPLIER = 4
        private const val MAX_ONLINE_FETCH = 240
    }
}

/** One ranked page after block, hide and online filtering, plus the presence it was filtered with. */
private class VisiblePage(
    val result: GridQueryResult,
    val filteredCards: List<GridCardRecord>,
    val onlineUserIds: Set<UUID>,
)

class GridException(
    val code: String,
) : RuntimeException(code)

private fun remainingGridResults(
    depth: Int,
    seenCount: Int,
): Int =
    if (depth == Int.MAX_VALUE) {
        Int.MAX_VALUE
    } else {
        (depth - seenCount).coerceAtLeast(0)
    }

/**
 * The one Grid card mapping, shared by the Grid and Favorites so both lists return the same minimal
 * card. Distance is the public bucket of the coarse cell-to-cell distance, and none when hidden.
 */
internal fun GridCardRecord.toGridCardDto(
    onlineUserIds: Set<UUID>,
    mediaAssetUrlResolver: MediaAssetUrlResolver?,
    now: Instant = Instant.now(),
    // G2-2: thumbnail-or-original per photo with its stable cache key (one lookup per page).
    images: MediaImageSet = MediaImageSet.originalsOnly(mediaAssetUrlResolver),
): GridCardDto {
    val tile = images.tile(thumbnailMediaAssetId)
    val partnerTile = images.tile(linkedPartnerThumbnailMediaAssetId)
    return GridCardDto(
        userId = userId.toString(),
        displayName = displayName,
        visitingFrom = visitingFrom?.toString(),
        visitingUntil = visitingUntil?.toString(),
        thumbnailUrl = tile?.url,
        thumbnailCacheKey = tile?.cacheKey,
        online = userId in onlineUserIds,
        distanceLabel = if (showDistance) distanceMeters.toPublicDistanceLabel() else null,
        distanceMeters = if (showDistance) distanceMeters.toPublicDistanceMeters() else null,
        linkedPartner =
            linkedPartnerUserId?.let { partnerUserId ->
                LinkedPartnerMiniDto(
                    userId = partnerUserId.toString(),
                    displayName = linkedPartnerDisplayName,
                    thumbnailUrl = partnerTile?.url,
                    thumbnailCacheKey = partnerTile?.cacheKey,
                    // Only inside the shown mini: a stripped partner takes these with it.
                    age = linkedPartnerAge,
                    gender = linkedPartnerGender,
                )
            },
        rankToken = "grid:v1:$userId",
        visiting = visiting,
        tonightActive = tonightActive,
        verified = verified,
        coupleVerified = coupleVerified,
        fresh = fresh,
        activeAgo =
            GridActiveAgo.keyFor(
                online = userId in onlineUserIds,
                activityHidden = activityHidden,
                sinceLastActive = lastActiveAt?.let { Duration.between(it, now) },
            ),
    )
}

/**
 * The one parse of a Grid request's filters, shared by the Grid query and the result count (plan G2-4:
 * the count never uses a looser filter set than the Grid it counts).
 */
internal fun gridFiltersFrom(request: GridQueryRequestDto): DiscoveryFilters =
    discoveryFiltersFrom(
        minimumAge = request.minimumAge,
        maximumAge = request.maximumAge,
        relationshipContexts = request.relationshipContexts,
        linkedOnly = request.linkedOnly,
        verifiedOnly = request.verifiedOnly,
        facePhotoVerifiedOnly = request.facePhotoVerifiedOnly,
        ageVerifiedOnly = request.ageVerifiedOnly,
        discoveryStyles = request.discoveryStyles,
        lifestyleTags = request.lifestyleTags,
        boundaryItems = request.boundaryItems,
        logisticsTags = request.logisticsTags,
        tonightAvailableOnly = request.tonightAvailableOnly,
        activeTodayOnly = request.activeTodayOnly,
        // Fresh replaced "Recently joined"; an old client's field means Fresh now.
        freshOnly = request.freshOnly || request.recentlyJoinedOnly,
        travelingHereOnly = request.travelingHereOnly,
        withPhotosOnly = request.withPhotosOnly,
        hasPrivateAlbumOnly = request.hasPrivateAlbumOnly,
        intents = request.intents,
        genders = request.genders,
        orientations = request.orientations,
        verifiedCouplesOnly = request.verifiedCouplesOnly,
        partnerGenders = request.partnerGenders,
        partnerMinimumAge = request.partnerMinimumAge,
        partnerMaximumAge = request.partnerMaximumAge,
        partnerOrientations = request.partnerOrientations,
        partnerVerifiedOnly = request.partnerVerifiedOnly,
        excludeSingleMen = request.excludeSingleMen,
        haventChattedOnly = request.haventChattedOnly,
        lifestyleMatchAll = request.lifestyleMatchAll,
    ) { _ -> GridException("INVALID_GRID_FILTER") }

/**
 * The per-viewer exclusions applied after the SQL rank, shared by the Grid page and the result count
 * (plan G2-4), so both drop exactly the same people: blocks either way ([blockedRelatedIds]), the
 * viewer's hides and people hiding from the viewer ([hiddenProfileIds]), and the partner backstop.
 */
internal fun List<GridCardRecord>.visibleToViewer(
    blockedRelatedIds: Set<UUID>,
    hiddenProfileIds: Set<UUID>,
    filters: DiscoveryFilters,
): List<GridCardRecord> {
    val unblocked = if (blockedRelatedIds.isEmpty()) this else filterNot { it.userId in blockedRelatedIds }
    if (hiddenProfileIds.isEmpty()) return unblocked
    return unblocked
        .filterNot { it.userId in hiddenProfileIds }
        // "Verified couples only" means the badge this viewer sees: a couple whose
        // partner is stripped below no longer qualifies.
        .filterNot { filters.verifiedCouplesOnly && it.linkedPartnerUserId in hiddenProfileIds }
        // Partner filters (PartnerFilterSql) likewise need the partner this viewer
        // sees. The SQL gate already leaves out these partners; this is the backstop.
        // "No single men" likewise: the card has no gender here, so any card losing
        // its partner is dropped (stricter, never a leak).
        .filterNot {
            (filters.hasPartnerFilters || filters.excludeSingleMen) && it.linkedPartnerUserId in hiddenProfileIds
        }.map { card ->
            if (card.linkedPartnerUserId in hiddenProfileIds) {
                card.copy(
                    linkedPartnerUserId = null,
                    linkedPartnerDisplayName = null,
                    linkedPartnerThumbnailMediaAssetId = null,
                    linkedPartnerAge = null,
                    linkedPartnerGender = null,
                    // The badge needs a visible partner, as on Swipe cards.
                    coupleVerified = false,
                )
            } else {
                card
            }
        }
}
