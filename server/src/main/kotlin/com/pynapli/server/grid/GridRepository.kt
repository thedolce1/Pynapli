package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.location.BrowseCenter
import java.util.UUID

interface GridRepository {
    suspend fun queryNearby(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters = DiscoveryFilters(),
        cursor: GridCursorAnchor? = null,
        // People hiding from the viewer ("Hide from people you know"). The partner rule (linkedOnly)
        // never counts one of them as a partner shown to the viewer, as the card strips their mini.
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        // G3-C "Browse a city": rank from this destination cell instead of the viewer's own centre.
        browseCenter: BrowseCenter? = null,
    ): GridQueryResult

    /**
     * The result count's window (plan G2-4): exactly [queryNearby]'s first page of [limit] under the
     * same filters, but ranked for this viewer and never read from or written to a shared rank cache.
     * The default (test fakes) is the first page itself.
     */
    suspend fun queryNearbyForCount(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters = DiscoveryFilters(),
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        browseCenter: BrowseCenter? = null,
    ): GridQueryResult = queryNearby(viewerUserId, radiusMeters, limit, filters, null, hiddenFromViewerIds, browseCenter)

    /**
     * People whose announced planned trip reaches the viewer's area within two weeks and who pass every
     * Grid filter: soonest arrival first, then distance bucket, then id, paged by [cursor]
     * (JdbcGridVisitingSoonSql).
     */
    suspend fun queryVisitingSoon(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters = DiscoveryFilters(),
        cursor: GridCursorAnchor? = null,
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        browseCenter: BrowseCenter? = null,
    ): GridQueryResult = GridQueryResult(viewerHadLocation = true, cards = emptyList())
}

interface GridViewerTrustRepository {
    suspend fun isAgeVerified(userId: UUID): Boolean
}

data class GridQueryResult(
    val viewerHadLocation: Boolean,
    val cards: List<GridCardRecord>,
    val nextCursorAnchor: GridCursorAnchor? = null,
)

data class GridCardRecord(
    val userId: UUID,
    val displayName: String,
    val thumbnailMediaAssetId: UUID? = null,
    val showDistance: Boolean,
    val distanceMeters: Double,
    val boostBucket: Int = 1,
    /**
     * Ordering bucket (metres, L-08): whole-km coarse distance for people who show distance, a
     * distance-independent pseudo-random bucket for people who hide it. Never a displayed value.
     */
    val orderBucket: Int = distanceMeters.toInt(),
    /** Stable per-viewer-cell pseudo-random tiebreak inside an [orderBucket]. */
    val orderTiebreak: Long = 0,
    val linkedPartnerUserId: UUID? = null,
    val linkedPartnerDisplayName: String? = null,
    val linkedPartnerThumbnailMediaAssetId: UUID? = null,
    // The partner's own declared age and gender key (plan G2-3); stripped with the rest of the mini.
    val linkedPartnerAge: Int? = null,
    val linkedPartnerGender: String? = null,
    /**
     * Target has an active travel_locations row. Surfaced as a "Visiting" pill
     * on the Grid card (SWIPE_IMPLEMENTATION_SPEC L348) so the viewer knows
     * the person is browsing their area in passport mode, not local.
     */
    val visiting: Boolean = false,
    // An announced planned trip bringing this person to the viewer's area ("Visiting soon").
    val visitingFrom: java.time.LocalDate? = null,
    val visitingUntil: java.time.LocalDate? = null,
    val verified: Boolean = false,
    val coupleVerified: Boolean = false,
    /**
     * Individual has a live Playing Tonight session (PLAYING_TONIGHT_SPEC). Drives a
     * subtle per-tile indicator; hydrated per page (not part of the shared rank cache)
     * so it stays fresh as sessions start/expire.
     */
    val tonightActive: Boolean = false,
    /** Plan G4 Fresh rule, hydrated per page like [tonightActive]. */
    val fresh: Boolean = false,
    /** Plan G11 inputs to the card's activeAgo key; the instant itself never leaves the server. */
    val lastActiveAt: java.time.Instant? = null,
    val activityHidden: Boolean = false,
)

/** Keyset position: (boostBucket, orderBucket, orderTiebreak, userId). Travels only inside a sealed cursor. */
data class GridCursorAnchor(
    val boostBucket: Int,
    val orderBucket: Int,
    val userId: UUID,
    val seenCount: Int = 0,
    val orderTiebreak: Long = 0,
)

fun GridCardRecord.toCursorAnchor(): GridCursorAnchor =
    GridCursorAnchor(
        boostBucket = boostBucket,
        orderBucket = orderBucket,
        userId = userId,
        orderTiebreak = orderTiebreak,
    )
