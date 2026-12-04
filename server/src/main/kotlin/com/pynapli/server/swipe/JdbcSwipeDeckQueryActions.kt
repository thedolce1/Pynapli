package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.profiling.profile
import com.pynapli.server.profiling.profileBlocking
import com.pynapli.server.profiling.profileCount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSwipeDeckQueryActions(
    private val dataSource: DataSource,
    // S2-5: the shared, viewer-free candidate pool (SwipeCandidatePool.kt); Disabled = every deck uncached.
    private val candidatePoolCache: SwipeCandidatePoolCache = DisabledSwipeCandidatePoolCache,
    // S2-5: a pool larger than this is not kept (an oversize marker is): that key ranks uncached.
    private val candidatePoolMaxRows: Int = DEFAULT_POOL_MAX_ROWS,
) {
    suspend fun queryDeck(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        // A Psync deck's other partner: partner rules and minis must hold for both partners.
        coViewerUserId: UUID? = null,
        // G3-C "Browse a city": deal from this destination cell.
        browseCenter: BrowseCenter? = null,
        // S2-3: the UTC day the order rotates on (the deck session's day); null = today.
        rotationDay: LocalDate? = null,
        // S2-3 review S2: the relaxation rungs; empty = the strict pass.
        relaxation: List<SwipeRelaxationStep> = emptyList(),
        // S2-3 review S3: rank only these ids (a later page of a session: its stored natural order).
        candidateUserIds: Set<UUID>? = null,
        // S2-3 review S3: how many unboosted rows of natural order to return as the stored list.
        orderWindow: Int = limit,
        // The stored order's keyed cell: another cell answers at once, without a rank.
        expectedCellKey: String? = null,
        // S2-4a: "Everyone" (drops "Matches you"; "Who can like me" always applies).
        showEveryone: Boolean = false,
        // S2-4a "Who can like me": whom the viewer's linked partner hides from (the reversed partner gate).
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeDeckResult =
        withContext(Dispatchers.IO) {
            val day = rotationDay ?: SwipeDeckRotation.day(Instant.now())
            val rotationSeed = SwipeDeckRotation.seed(viewerUserId, coViewerUserId, day)
            dataSource.connection.use { connection ->
                val viewerLocationKey =
                    profile("swipe.deck.repo.viewerLocation") {
                        connection.findViewerLocationCacheKey(viewerUserId, browseCenter)
                    }

                if (viewerLocationKey == null) {
                    return@withContext SwipeDeckResult(viewerHadLocation = false, cards = emptyList())
                }
                val cellKey = "${viewerLocationKey.cellLongitude}:${viewerLocationKey.cellLatitude}"
                // What a session's stored order remembers of the cell (S2-3 review): keyed, so the stored
                // JSON never holds a location, but two ranks from one cell still compare equal.
                val storedCellKey = SwipeRankingKey.hmacHex("cell:$cellKey")
                if (expectedCellKey != null && expectedCellKey != storedCellKey) {
                    return@withContext SwipeDeckResult(viewerHadLocation = true, cards = emptyList(), viewerCellKey = storedCellKey)
                }
                // S2-4a: who this viewer is (kinds) and is looking for, derived server-side once per rank.
                // A Psync deck's viewer is the couple (SwipeMutualMatch.psync).
                val mutual =
                    if (coViewerUserId != null) {
                        SwipeMutualMatch.psync()
                    } else {
                        profile("swipe.deck.repo.mutualMatch") { connection.loadSwipeMutualMatch(viewerUserId, showEveryone) }
                    }
                val hiddenTargetUserIds = connection.listHiddenProfileIds(viewerUserId)
                val discoveryExcludedTargetIds = excludedTargetUserIds + hiddenTargetUserIds

                // Two-phase deck query (mirrors the Grid pattern from IMPLEMENTATION_AUDIT L70):
                //   Phase 1 ranks candidates with cheap row-level filters and base profile columns only.
                //   Phase 2 hydrates only the rows that can reach this page.
                val ranked =
                    profile("swipe.deck.repo.rank") {
                        connection.rankForViewer(
                            viewerUserId = viewerUserId,
                            // Only the fixed radius steps are ever tested (L-09), whoever calls.
                            radiusMeters = CoarseLocation.snapRadiusMeters(radiusMeters),
                            limit = limit,
                            filters = filters,
                            excludedTargetUserIds = discoveryExcludedTargetIds,
                            hiddenFromViewerIds = hiddenFromViewerIds,
                            coViewerUserId = coViewerUserId,
                            browseCenter = browseCenter,
                            rotationSeed = rotationSeed,
                            // Keyed (B1(c)): the hidden-distance placement can't be recomputed outside.
                            hiddenBucketSeed = SwipeRankingKey.hmacHex("hidden:$cellKey"),
                            relaxation =
                                relaxation.map {
                                    it.copy(radiusMeters = CoarseLocation.snapRadiusMeters(it.radiusMeters))
                                },
                            candidateUserIds = candidateUserIds,
                            orderWindow = orderWindow,
                            viewerLocationKey = viewerLocationKey,
                            mutual = mutual,
                            // Psync: the couple is always a couple (SwipeMutualMatch.psync), no gate.
                            likerPartnerHidesFrom = if (coViewerUserId == null) likerPartnerHidesFrom else emptySet(),
                        )
                    }
                val rankedRows = ranked.rows

                if (rankedRows.isEmpty()) {
                    return@withContext SwipeDeckResult(viewerHadLocation = true, cards = emptyList(), viewerCellKey = storedCellKey)
                }

                // The stored natural order (S3): every unboosted row of the order window, the boosted, and
                // (S2-3b) the Pineapple cards however far down they sit, so a later page re-ranks them too.
                // Those past the window are flagged: a later page deals one only while it is still a front
                // Pineapple card, never in the stored order's tail (SwipeDeckQueryAction.rankStoredOrder).
                val window = orderWindow.coerceAtLeast(limit)
                val inWindowRows = rankedRows.filter { it.isBoosted || it.groupRank <= window }
                val naturalRows = rankedRows.filter { it.isBoosted || it.groupRank <= window || it.pineappleLikedAt != null }
                val naturalOrder =
                    naturalRows.map {
                        SwipeDeckNaturalEntry(it.userId, it.isBoosted, pineappleOnly = it.groupRank > window)
                    }
                // From the pool's own counts on a pool rank (a row the re-rank dropped must not read as
                // "the order ran out"), else from the rows.
                val naturalComplete =
                    ranked.complete ?: (
                        inWindowRows.count { !it.isBoosted } < window &&
                            inWindowRows.count { it.isBoosted } < limit.coerceAtLeast(orderWindow)
                    )

                // What can reach this page: the page window, the first boosted and (S2-3b) the newest
                // Pineapple cards, which open the page (SwipeDeckPlacement).
                val frontPineappleIds =
                    rankedRows
                        .filter { it.pineappleLikedAt != null }
                        .sortedWith(compareByDescending<DeckRankRow> { it.pineappleLikedAt }.thenBy { it.naturalRank })
                        .take(SwipeDeckPineapple.FRONT_MAX)
                        .mapTo(mutableSetOf()) { it.userId }
                val pageRows = rankedRows.filter { row -> row.groupRank <= limit || row.userId in frontPineappleIds }

                val hydration =
                    profile("swipe.deck.repo.hydrate") {
                        connection.hydrateDeckCards(
                            viewerUserId = viewerUserId,
                            coViewerUserId = coViewerUserId,
                            partnerHiddenUserIds = hiddenFromViewerIds,
                            userIds = pageRows.map { it.userId },
                        )
                    }
                // S2-4b: identity and "In common" fields, per viewer (and per Psync couple), page rows only:
                // never in the shared pool or the stored order.
                val identities =
                    profile("swipe.deck.repo.identity") {
                        connection.hydrateSwipeCardIdentity(
                            viewerUserId = viewerUserId,
                            userIds = pageRows.map { it.userId },
                            coViewerUserId = coViewerUserId,
                        )
                    }

                val cards =
                    pageRows
                        .map { row ->
                            val h = hydration[row.userId]
                            SwipeCardRecord(
                                userId = row.userId,
                                displayName = row.displayName,
                                displayAge = row.displayAge,
                                thumbnailMediaAssetId = h?.thumbnailMediaAssetId,
                                showDistance = row.showDistance,
                                distanceMeters = row.distanceMeters,
                                linkedPartnerUserId = h?.linkedPartnerUserId,
                                linkedPartnerDisplayName = h?.linkedPartnerDisplayName,
                                linkedPartnerThumbnailMediaAssetId = h?.linkedPartnerThumbnailMediaAssetId,
                                bio = row.bio,
                                thumbnailMediaAssetIds = h?.thumbnailMediaAssetIds.orEmpty(),
                                verified = row.verified,
                                linkedPartnerVerified = h?.linkedPartnerVerified ?: false,
                                linkedPartnerAge = h?.linkedPartnerAge,
                                linkedPartnerGender = h?.linkedPartnerGender,
                                visiting = row.visiting,
                                outsideYourFilters = row.relaxLevel > 0,
                                // Placement metadata only (SwipeDeckQueryAction lays the page out);
                                // never on the card.
                                boosted = row.isBoosted,
                                // S2-3b: disclosed by the sender; placement plus the card's badge and note.
                                pineappleLikedAt = row.pineappleLikedAt,
                                pineappleNote = row.pineappleNote,
                            ).withIdentity(identities[row.userId])
                        }.map { card ->
                            if (card.linkedPartnerUserId in hiddenTargetUserIds) {
                                card.copy(
                                    linkedPartnerUserId = null,
                                    linkedPartnerDisplayName = null,
                                    linkedPartnerThumbnailMediaAssetId = null,
                                    linkedPartnerVerified = false,
                                    linkedPartnerAge = null,
                                    linkedPartnerGender = null,
                                )
                            } else {
                                card
                            }
                        }

                SwipeDeckResult(
                    viewerHadLocation = true,
                    cards = cards,
                    naturalOrder = naturalOrder,
                    naturalOrderComplete = naturalComplete,
                    viewerCellKey = storedCellKey,
                )
            }
        }

    /**
     * One rank for this viewer. A linked-only deck ("Linked" on, at every rung: a dealbreaker or the
     * strict pass) first narrows to people with a visible partner near the viewer. A whole-radius solo
     * deck whose filters read only the candidate is served from the shared candidate pool (S2-5,
     * [rankFromPool]); everything else ranks uncached, as before.
     */
    private fun Connection.rankForViewer(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        coViewerUserId: UUID?,
        browseCenter: BrowseCenter?,
        rotationSeed: String,
        hiddenBucketSeed: String,
        relaxation: List<SwipeRelaxationStep>,
        candidateUserIds: Set<UUID>?,
        orderWindow: Int,
        viewerLocationKey: DeckLocationCacheKey,
        mutual: SwipeMutualMatch,
        likerPartnerHidesFrom: Set<UUID>,
    ): DeckRank {
        val widestFilters = relaxation.lastOrNull()?.filters ?: filters
        val widestRadius = (relaxation.map { it.radiusMeters } + radiusMeters).max()
        var rankFilters = filters
        var rankRelaxation = relaxation
        var forced = candidateUserIds
        if (candidateUserIds == null && widestFilters.linkedOnly == true) {
            // Linked at every rung (relaxation only ever clears it), so clearing it everywhere is exact
            // once the candidates are the linked people near the viewer.
            val linkedTargetIds =
                listLinkedCandidateUserIdsNear(viewerUserId, widestRadius, hiddenFromViewerIds, coViewerUserId, browseCenter = browseCenter)
            if (linkedTargetIds.isEmpty()) return DeckRank(emptyList())
            forced = linkedTargetIds
            rankFilters = filters.copy(linkedOnly = null)
            rankRelaxation = relaxation.map { it.copy(filters = it.filters.copy(linkedOnly = null)) }
        }
        if (forced != null && forced.isEmpty()) return DeckRank(emptyList())

        fun rank(forcedIds: Set<UUID>?): List<DeckRankRow> =
            queryDeckRank(
                viewerUserId = viewerUserId,
                radiusMeters = radiusMeters,
                limit = limit,
                filters = rankFilters,
                excludedTargetUserIds = excludedTargetUserIds,
                userSpecificViewerId = viewerUserId,
                forcedTargetUserIds = forcedIds,
                boostedWindow = maxOf(limit, orderWindow),
                hiddenFromViewerIds = hiddenFromViewerIds,
                coViewerUserId = coViewerUserId,
                browseCenter = browseCenter,
                rotationSeed = rotationSeed,
                hiddenBucketSeed = hiddenBucketSeed,
                orderWindow = orderWindow,
                relaxation = rankRelaxation,
                // S2-3b: never on a Psync deck (the couple's shared deck): no badge, no front placement.
                pineappleLikes = coViewerUserId == null,
                mutual = mutual,
                likerPartnerHidesFrom = likerPartnerHidesFrom,
            )

        // S2-5 bypass: a forced-id rank (a stored-order page, a linked-only deck), a Psync deck (two
        // viewers), filters that run the per-viewer partner gate, or the pool switched off.
        val poolable =
            forced == null &&
                coViewerUserId == null &&
                candidatePoolCache.isEnabled() &&
                isSwipePoolEligible(rankFilters, rankRelaxation)
        if (!poolable) {
            if (forced == null) profileCount("swipe.pool.bypass")
            return DeckRank(rank(forced))
        }
        return rankFromPool(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            limit = limit,
            filters = rankFilters,
            relaxation = rankRelaxation,
            excludedTargetUserIds = excludedTargetUserIds,
            hiddenFromViewerIds = hiddenFromViewerIds,
            rotationSeed = rotationSeed,
            orderWindow = orderWindow,
            viewerLocationKey = viewerLocationKey,
            mutual = mutual,
            likerPartnerHidesFrom = likerPartnerHidesFrom,
            rank = { ids -> rank(ids) },
        )
    }

    /**
     * S2-5: a whole-radius solo rank through the shared candidate pool. The pool (viewer-free, every
     * rung, keyed by cell, radius, filters and ladder) comes from the cache or is loaded once; then ONE
     * statement orders it for this viewer exactly as the uncached rank would ([selectFromSwipePool]) and
     * picks the top of each order plus the live Pineapple senders; then the ordinary forced-id rank
     * re-ranks just those ids on live data, so every eligibility rule, exclusion and card field is
     * current (a profile hidden, a ban, a block or a swipe since the pool was cached never ships), and
     * the stored natural order, the Boost slots and the Pineapple placement come out exactly as from an
     * uncached rank.
     *
     * The top is fetched with [POOL_SELECTION_MARGIN] spare rows, so a few rows the re-rank drops are
     * back-filled; if more were dropped than that and the order was longer than the window, the deck
     * ranks uncached (a stale pool never shortens a deck). An oversize pool ranks uncached.
     */
    private fun Connection.rankFromPool(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        relaxation: List<SwipeRelaxationStep>,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        rotationSeed: String,
        orderWindow: Int,
        viewerLocationKey: DeckLocationCacheKey,
        mutual: SwipeMutualMatch,
        likerPartnerHidesFrom: Set<UUID>,
        rank: (Set<UUID>?) -> List<DeckRankRow>,
    ): DeckRank {
        val key =
            SwipePoolKey(
                cellLongitude = viewerLocationKey.cellLongitude,
                cellLatitude = viewerLocationKey.cellLatitude,
                radiusMeters = radiusMeters,
                filters = filters,
                relaxation = relaxation,
                // S2-4a: the viewer's kinds / looking-for / Everyone, so the pool can apply mutual match.
                mutual = mutual,
            )
        var loadedNow = false
        val pool =
            profileBlocking("swipe.deck.repo.pool") {
                candidatePoolCache.load(key) {
                    loadedNow = true
                    // The loader takes only the key: nothing about this viewer reaches the shared pool.
                    loadSwipeCandidatePool(key, candidatePoolMaxRows)
                }
            }
        profileCount(if (loadedNow) "swipe.pool.miss" else "swipe.pool.hit")
        if (pool.oversize) {
            profileCount("swipe.pool.oversize")
            return DeckRank(rank(null))
        }
        val window = maxOf(orderWindow, limit)
        val selection =
            profileBlocking("swipe.deck.repo.poolOrder") {
                selectFromSwipePool(
                    pool = pool.rows,
                    viewerUserId = viewerUserId,
                    excludedTargetUserIds = excludedTargetUserIds,
                    hiddenFromViewerIds = hiddenFromViewerIds,
                    rotationSeed = rotationSeed,
                    unboostedFetch = window + POOL_SELECTION_MARGIN,
                    boostedFetch = window + POOL_SELECTION_MARGIN,
                    pineappleLikes = true,
                    mutual = mutual,
                    likerPartnerHidesFrom = likerPartnerHidesFrom,
                )
            }
        if (selection.ids.isEmpty()) return DeckRank(emptyList(), complete = true)
        val rows = rank(selection.ids)
        // Each truncated order (more rows than the window) must still fill its window from its OWN
        // picks after the live re-rank; otherwise more stale rows dropped than the margin covers. Only
        // order picks count: a deep Pineapple sender in the re-rank set may not fill a dropped ordinary
        // slot, or it would be stored as an ordinary row and dealt again after a rewind (S2-3b; S2-5
        // review). The re-rank returns at most the window of each group, so a full window means the
        // margin held.
        val unboostedFromOrder = rows.count { !it.isBoosted && it.groupRank <= window && it.userId in selection.orderIds }
        val boostedFromOrder = rows.count { it.isBoosted && it.groupRank <= window && it.userId in selection.orderIds }
        if ((selection.unboostedCount > window && unboostedFromOrder < window) || (selection.boostedCount > window && boostedFromOrder < window)) {
            // More pool rows failed the live re-rank than the margin covers: rank this deck uncached.
            profileCount("swipe.pool.fallback")
            return DeckRank(rank(null))
        }
        return DeckRank(rows, complete = selection.unboostedCount < window && selection.boostedCount < window)
    }

    private fun Connection.listHiddenProfileIds(viewerUserId: UUID): Set<UUID> =
        prepareStatement(
            """
            SELECT hidden_user_id
            FROM user_hidden_profiles
            WHERE hider_user_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, viewerUserId)
            statement.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) {
                        add(rs.getObject("hidden_user_id", UUID::class.java))
                    }
                }
            }
        }

    internal companion object {
        /** S2-5: the default size cap of one pool (PYNAPLI_SWIPE_POOL_MAX_ROWS). */
        const val DEFAULT_POOL_MAX_ROWS = 20_000

        /** S2-5: spare rows fetched past the window, back-filling rows the live re-rank drops. */
        const val POOL_SELECTION_MARGIN = 50
    }
}

/**
 * One rank's rows, and (S2-5, a pool rank) whether the natural order is complete, from the pool's own
 * counts; null = derive it from the rows.
 */
internal class DeckRank(
    val rows: List<DeckRankRow>,
    val complete: Boolean? = null,
)
