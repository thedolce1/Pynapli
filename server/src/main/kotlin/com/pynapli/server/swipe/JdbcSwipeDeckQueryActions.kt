package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.profiling.profile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSwipeDeckQueryActions(
    private val dataSource: DataSource,
    rankCacheTtl: Duration,
    rankCacheMaxEntries: Int,
    private val rankCacheWindow: Int,
) {
    private val deckRankCache =
        JdbcSwipeDeckRankCache(
            ttl = rankCacheTtl,
            maxEntries = rankCacheMaxEntries,
        )

    suspend fun queryDeck(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        // A Psync deck's other partner: partner rules and minis must hold for both partners.
        coViewerUserId: UUID? = null,
        // G3-C "Browse a city": deal from this destination cell (shares the window keyed by that cell).
        browseCenter: BrowseCenter? = null,
        // S2-3: the UTC day the order rotates on (the deck session's day); null = today.
        rotationDay: LocalDate? = null,
    ): SwipeDeckResult =
        withContext(Dispatchers.IO) {
            val day = rotationDay ?: SwipeDeckRotation.day(Instant.now())
            val ranking =
                DeckRanking(
                    rotationSeed = SwipeDeckRotation.seed(viewerUserId, coViewerUserId, day),
                    // A Psync deck is shared by two partners: one partner's likers are never lifted
                    // into it (that would tell the other partner who liked them).
                    likerViewerId = if (coViewerUserId == null) viewerUserId else null,
                    likerSlots = if (coViewerUserId == null) SwipeLikerSlots(viewerUserId, day) else null,
                )
            dataSource.connection.use { connection ->
                val viewerLocationKey =
                    profile("swipe.deck.repo.viewerLocation") {
                        connection.findViewerLocationCacheKey(viewerUserId, browseCenter)
                    }

                if (viewerLocationKey == null) {
                    return@withContext SwipeDeckResult(viewerHadLocation = false, cards = emptyList())
                }
                val hiddenTargetUserIds = connection.listHiddenProfileIds(viewerUserId)
                val discoveryExcludedTargetIds = excludedTargetUserIds + hiddenTargetUserIds

                // Two-phase deck query (mirrors the Grid pattern from IMPLEMENTATION_AUDIT L70):
                //   Phase 1 ranks candidates with cheap row-level filters and base profile columns only.
                //   Phase 2 hydrates only the returned LIMIT N rows.
                val rankedRows =
                    profile("swipe.deck.repo.rank") {
                        connection.queryDeckRankCached(
                            viewerLocationKey = viewerLocationKey,
                            viewerUserId = viewerUserId,
                            // Only the fixed radius steps are ever tested (L-09), whoever calls.
                            radiusMeters = CoarseLocation.snapRadiusMeters(radiusMeters),
                            limit = limit,
                            filters = filters,
                            excludedTargetUserIds = discoveryExcludedTargetIds,
                            hiddenFromViewerIds = hiddenFromViewerIds,
                            coViewerUserId = coViewerUserId,
                            browseCenter = browseCenter,
                            ranking = ranking,
                        )
                    }

                if (rankedRows.isEmpty()) {
                    return@withContext SwipeDeckResult(viewerHadLocation = true, cards = emptyList())
                }

                val hydration =
                    profile("swipe.deck.repo.hydrate") {
                        connection.hydrateDeckCards(
                            viewerUserId = viewerUserId,
                            coViewerUserId = coViewerUserId,
                            partnerHiddenUserIds = hiddenFromViewerIds,
                            userIds = rankedRows.map { it.userId },
                        )
                    }

                val cards =
                    rankedRows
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
                                tags = row.tags,
                                thumbnailMediaAssetIds = h?.thumbnailMediaAssetIds.orEmpty(),
                                verified = row.verified,
                                linkedPartnerVerified = h?.linkedPartnerVerified ?: false,
                                linkedPartnerAge = h?.linkedPartnerAge,
                                linkedPartnerGender = h?.linkedPartnerGender,
                                visiting = row.visiting,
                                // Placement metadata only (SwipeDeckQueryAction lays the merged page
                                // out again); never on the card.
                                boosted = row.isBoosted,
                                likerLift = row.likerPriority,
                            )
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

                SwipeDeckResult(viewerHadLocation = true, cards = cards)
            }
        }

    private fun Connection.queryDeckRankCached(
        viewerLocationKey: DeckLocationCacheKey,
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        coViewerUserId: UUID?,
        browseCenter: BrowseCenter?,
        ranking: DeckRanking,
    ): List<DeckRankRow> {
        if (filters.linkedOnly == true) {
            val linkedTargetIds =
                listLinkedCandidateUserIdsNear(viewerUserId, radiusMeters, hiddenFromViewerIds, coViewerUserId, browseCenter = browseCenter)
            if (linkedTargetIds.isEmpty()) return emptyList()
            val linkedRows =
                queryDeckRank(
                    viewerUserId = viewerUserId,
                    radiusMeters = radiusMeters,
                    limit = limit,
                    filters = filters.copy(linkedOnly = null),
                    excludedTargetUserIds = excludedTargetUserIds,
                    userSpecificViewerId = viewerUserId,
                    forcedTargetUserIds = linkedTargetIds,
                    hiddenFromViewerIds = hiddenFromViewerIds,
                    coViewerUserId = coViewerUserId,
                    browseCenter = browseCenter,
                    rotationSeed = ranking.rotationSeed,
                    likerViewerId = ranking.likerViewerId,
                )
            return place(linkedRows, limit, ranking)
        }

        if (!filters.isRankCacheEligible() || !deckRankCache.isEnabled()) {
            return place(
                queryDeckRankForViewer(viewerUserId, radiusMeters, limit, filters, excludedTargetUserIds, hiddenFromViewerIds, coViewerUserId, browseCenter, ranking),
                limit,
                ranking,
            )
        }

        // S2-3: one ranked window per (viewer, rotation seed, Psync partner, viewer cell, radius step,
        // filter class). The order and the scores are per viewer and day, so the window is a per-viewer
        // burst cache (pages within the TTL), never shared across viewers. This viewer's live
        // exclusions are applied below, so a swipe made within the TTL is never dealt again.
        val cacheWindow = rankCacheWindow.coerceAtLeast(limit)
        val cacheKey =
            DeckRankCacheKey(
                viewerUserId = viewerUserId,
                coViewerUserId = coViewerUserId,
                rotationSeed = ranking.rotationSeed,
                location = viewerLocationKey,
                radiusMeters = radiusMeters,
                filterKey = filters.rankCacheKey(),
                window = cacheWindow,
            )
        val cachedRows =
            deckRankCache.load(cacheKey) {
                queryDeckRank(
                    viewerUserId = viewerUserId,
                    radiusMeters = radiusMeters,
                    limit = cacheWindow,
                    filters = filters,
                    excludedTargetUserIds = emptySet(),
                    userSpecificViewerId = null,
                    hiddenFromViewerIds = hiddenFromViewerIds,
                    coViewerUserId = coViewerUserId,
                    browseCenter = browseCenter,
                    rotationSeed = ranking.rotationSeed,
                    likerViewerId = ranking.likerViewerId,
                )
            }
        val swipedTargetIds = listActiveSwipedTargetIds(viewerUserId, cachedRows.mapTo(mutableSetOf()) { it.userId })
        val excluded = excludedTargetUserIds + swipedTargetIds + viewerUserId
        val remaining = cachedRows.filterNot { it.userId in excluded }

        // The unboosted window (group ranks 1..cacheWindow) plus the boosted and liker candidates
        // beyond it. Enough of the window left for a page, or a window that holds everyone in range,
        // serves this viewer; otherwise the next candidates lie beyond it, so rank them directly.
        val windowRows = cachedRows.count { !it.isBoosted && it.groupRank <= cacheWindow }
        val windowRowsLeft = remaining.count { !it.isBoosted && it.groupRank <= cacheWindow }
        if (windowRowsLeft >= limit || windowRows < cacheWindow) {
            return place(remaining, limit, ranking)
        }

        return place(
            queryDeckRankForViewer(viewerUserId, radiusMeters, limit, filters, excludedTargetUserIds, hiddenFromViewerIds, coViewerUserId, browseCenter, ranking),
            limit,
            ranking,
        )
    }

    /**
     * The page from rows in natural order: likers beyond the page are marked as lifted (the others
     * lose their liker mark, so they keep their natural place), then [SwipeDeckPlacement] lays out the
     * boost and liker slots from position 0. SwipeDeckQueryAction lays the merged page out again from
     * its real deck position.
     */
    private fun place(
        rows: List<DeckRankRow>,
        limit: Int,
        ranking: DeckRanking,
    ): List<DeckRankRow> {
        val lifted = SwipeDeckPlacement.liftedLikers(rows, limit, isBoosted = { it.isBoosted }, likerPriority = { it.likerPriority })
        val marked = rows.map { if (it in lifted) it else it.copy(likerPriority = 0) }
        return SwipeDeckPlacement.arrange(
            items = marked,
            limit = limit,
            startPosition = 0,
            likerSlots = ranking.likerSlots,
            isBoosted = { it.isBoosted },
            likerLift = { it.likerPriority },
        )
    }

    // Uncached rank for one viewer: self, already-swiped and session exclusions applied in SQL.
    private fun Connection.queryDeckRankForViewer(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        coViewerUserId: UUID?,
        browseCenter: BrowseCenter?,
        ranking: DeckRanking,
    ): List<DeckRankRow> =
        queryDeckRank(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            limit = limit,
            filters = filters,
            excludedTargetUserIds = excludedTargetUserIds,
            userSpecificViewerId = viewerUserId,
            hiddenFromViewerIds = hiddenFromViewerIds,
            coViewerUserId = coViewerUserId,
            browseCenter = browseCenter,
            rotationSeed = ranking.rotationSeed,
            likerViewerId = ranking.likerViewerId,
        )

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
}

/** S2-3: the per-viewer, per-day ranking inputs of one deck query. */
internal data class DeckRanking(
    val rotationSeed: String,
    val likerViewerId: UUID?,
    val likerSlots: SwipeLikerSlots?,
)
