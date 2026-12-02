package com.pynapli.server.swipe

import java.time.Instant
import java.util.UUID

internal data class DeckRankRow(
    val userId: UUID,
    val displayName: String,
    val displayAge: Int?,
    val bio: String?,
    val tags: List<String>,
    val verified: Boolean,
    val visiting: Boolean,
    val showDistance: Boolean,
    val distanceMeters: Double,
    val isBoosted: Boolean,
    val softScore: Int,
    /** L-08 coarse ordering key; see `pynapli_order_bucket_m` (V95). */
    val orderBucket: Int = 0,
    val orderTiebreak: Long = 0,
    /** 1-based place in the deck's natural order, before any Boost lift. */
    val naturalRank: Long = 0,
    /** 1-based place among the boosted, or among the unboosted, rows (`group_rank`). */
    val groupRank: Long = 0,
    /** S2-3 rank tier: 0 boosted, 1 active with a photo, 2 dormant or photo-less (GridActivitySql). */
    val rankTier: Int = 1,
    /**
     * S2-3: 2 = a live Pineapple Like on the viewer, 1 = a live like, 0 = none. Placement input only
     * (SwipeDeckPlacement); never put on a card or a DTO.
     */
    val likerPriority: Int = 0,
    /** S2-3 review S2: the first relaxation rung this row passes (0 = the viewer's own filters). */
    val relaxLevel: Int = 0,
    /**
     * S2-3 review B1: the order band, in metres. For someone who shows distance it is exactly the public
     * band their card shows (`pynapli_public_distance_m`); for someone who hides it, the public band of
     * their keyed pseudo-random placement bucket (never shown).
     */
    val orderBand: Int = 0,
    /** Unboosted and past the page window in natural order (a lift candidate or a stored-list row). */
    val beyondWindow: Boolean = false,
    /** 1-based place among the unboosted likers past the page window (Pineapple first). */
    val likerRank: Long = 0,
)

internal data class DeckHydration(
    val thumbnailMediaAssetId: UUID?,
    val thumbnailMediaAssetIds: List<UUID>,
    val linkedPartnerUserId: UUID?,
    val linkedPartnerDisplayName: String?,
    val linkedPartnerThumbnailMediaAssetId: UUID?,
    /** The visible linked partner is photo-verified (false without a visible partner). */
    val linkedPartnerVerified: Boolean = false,
    /** The visible linked partner's own declared age and gender key (null without a visible partner). */
    val linkedPartnerAge: Int? = null,
    val linkedPartnerGender: String? = null,
)

/** The viewer's location cell (CoarseLocation.cellKey): hundredths of a degree. */
internal data class DeckLocationCacheKey(
    val cellLongitude: Int,
    val cellLatitude: Int,
)

/**
 * Unused since S2-3: the window is ordered per viewer and day (rotation seed) and carries per-viewer
 * scores (the couple badge, the liker lift), so it can't be shared across a cell, and the deck ranks
 * for each viewer (JdbcSwipeDeckQueryActions). Keyed by viewer, seed and Psync partner in case a
 * per-viewer cache comes back; cross-viewer sharing is the dense-metro work (S2-5).
 */
internal data class DeckRankCacheKey(
    val viewerUserId: java.util.UUID,
    val coViewerUserId: java.util.UUID?,
    val rotationSeed: String,
    val location: DeckLocationCacheKey,
    val radiusMeters: Int,
    val filterKey: String,
    val window: Int,
)

internal data class CachedDeckRankRows(
    val rows: List<DeckRankRow>,
    val expiresAt: Instant,
)
