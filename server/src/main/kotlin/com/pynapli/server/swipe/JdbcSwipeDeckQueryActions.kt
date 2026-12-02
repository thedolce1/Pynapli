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
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSwipeDeckQueryActions(
    private val dataSource: DataSource,
    rankCacheTtl: Duration,
    rankCacheMaxEntries: Int,
    // Bypassed since S2-3 with the rank cache; kept for S2-5.
    @Suppress("unused")
    private val rankCacheWindow: Int,
) {
    // Bypassed since S2-3: the deck session's stored natural order replaced it (SwipeDeckQueryAction);
    // kept, with its config, for the cross-viewer dense-metro work (S2-5).
    @Suppress("unused")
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
    ): SwipeDeckResult =
        withContext(Dispatchers.IO) {
            val day = rotationDay ?: SwipeDeckRotation.day(Instant.now())
            val ranking =
                DeckRanking(
                    rotationSeed = SwipeDeckRotation.seed(viewerUserId, coViewerUserId, day),
                    // A Psync deck is shared by two partners: one partner's likers are never lifted
                    // into it (that would tell the other partner who liked them).
                    likerViewerId = if (coViewerUserId == null) viewerUserId else null,
                    // One lift a day (B1(e)): a liker already dealt to the viewer this UTC day keeps
                    // their natural place.
                    likerSince = day.atStartOfDay(ZoneOffset.UTC).toInstant(),
                )
            dataSource.connection.use { connection ->
                val viewerLocationKey =
                    profile("swipe.deck.repo.viewerLocation") {
                        connection.findViewerLocationCacheKey(viewerUserId, browseCenter)
                    }

                if (viewerLocationKey == null) {
                    return@withContext SwipeDeckResult(viewerHadLocation = false, cards = emptyList())
                }
                val cellKey = "${viewerLocationKey.cellLongitude}:${viewerLocationKey.cellLatitude}"
                val hiddenTargetUserIds = connection.listHiddenProfileIds(viewerUserId)
                val discoveryExcludedTargetIds = excludedTargetUserIds + hiddenTargetUserIds

                // Two-phase deck query (mirrors the Grid pattern from IMPLEMENTATION_AUDIT L70):
                //   Phase 1 ranks candidates with cheap row-level filters and base profile columns only.
                //   Phase 2 hydrates only the rows that can reach this page.
                val rankedRows =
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
                            ranking = ranking,
                            // Keyed (B1(c)): the hidden-distance placement can't be recomputed outside.
                            hiddenBucketSeed = SwipeRankingKey.hmacHex("hidden:$cellKey"),
                            relaxation =
                                relaxation.map {
                                    it.copy(radiusMeters = CoarseLocation.snapRadiusMeters(it.radiusMeters))
                                },
                            candidateUserIds = candidateUserIds,
                            orderWindow = orderWindow,
                        )
                    }

                if (rankedRows.isEmpty()) {
                    return@withContext SwipeDeckResult(viewerHadLocation = true, cards = emptyList(), viewerCellKey = cellKey)
                }

                // The stored natural order (S3): every unboosted row of the order window, and the boosted.
                val naturalRows = rankedRows.filter { it.isBoosted || it.groupRank <= orderWindow.coerceAtLeast(limit) }
                val naturalOrder = naturalRows.map { SwipeDeckNaturalEntry(it.userId, it.relaxLevel, it.isBoosted) }
                val naturalComplete =
                    naturalRows.count { !it.isBoosted } < orderWindow.coerceAtLeast(limit) &&
                        naturalRows.count { it.isBoosted } < limit.coerceAtLeast(orderWindow)

                // What can reach this page: the page window, the first boosted, and the lift candidates.
                val pageRows =
                    rankedRows.filter { row ->
                        when {
                            row.isBoosted -> row.groupRank <= limit
                            !row.beyondWindow -> true
                            else -> row.likerPriority > 0 && row.likerRank <= limit
                        }
                    }

                val hydration =
                    profile("swipe.deck.repo.hydrate") {
                        connection.hydrateDeckCards(
                            viewerUserId = viewerUserId,
                            coViewerUserId = coViewerUserId,
                            partnerHiddenUserIds = hiddenFromViewerIds,
                            userIds = pageRows.map { it.userId },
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
                                tags = row.tags,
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
                                likerLift = if (row.beyondWindow) row.likerPriority else 0,
                                relaxLevel = row.relaxLevel,
                                rankTier = row.rankTier,
                                softScore = row.softScore,
                                orderBand = row.orderBand,
                                beyondWindow = row.beyondWindow,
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

                SwipeDeckResult(
                    viewerHadLocation = true,
                    cards = cards,
                    naturalOrder = naturalOrder,
                    naturalOrderComplete = naturalComplete,
                    viewerCellKey = cellKey,
                )
            }
        }

    /**
     * One rank for this viewer (no shared cache: the order, the couple badge score and the liker lift
     * are per viewer and day). A linked-only deck ("Linked" on, at every rung: a dealbreaker or the
     * strict pass) first narrows to people with a visible partner near the viewer.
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
        ranking: DeckRanking,
        hiddenBucketSeed: String,
        relaxation: List<SwipeRelaxationStep>,
        candidateUserIds: Set<UUID>?,
        orderWindow: Int,
    ): List<DeckRankRow> {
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
            if (linkedTargetIds.isEmpty()) return emptyList()
            forced = linkedTargetIds
            rankFilters = filters.copy(linkedOnly = null)
            rankRelaxation = relaxation.map { it.copy(filters = it.filters.copy(linkedOnly = null)) }
        }
        if (forced != null && forced.isEmpty()) return emptyList()
        return queryDeckRank(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            limit = limit,
            filters = rankFilters,
            excludedTargetUserIds = excludedTargetUserIds,
            userSpecificViewerId = viewerUserId,
            forcedTargetUserIds = forced,
            boostedWindow = maxOf(limit, orderWindow),
            hiddenFromViewerIds = hiddenFromViewerIds,
            coViewerUserId = coViewerUserId,
            browseCenter = browseCenter,
            rotationSeed = ranking.rotationSeed,
            hiddenBucketSeed = hiddenBucketSeed,
            likerViewerId = ranking.likerViewerId,
            likerWindow = limit,
            orderWindow = orderWindow,
            relaxation = rankRelaxation,
            likerSince = ranking.likerSince,
        )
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
}

/** S2-3: the per-viewer, per-day ranking inputs of one deck query. */
internal data class DeckRanking(
    val rotationSeed: String,
    val likerViewerId: UUID?,
    val likerSince: Instant?,
)
