package com.pynapli.server.tonight

import com.pynapli.server.discovery.DiscoveryFilters
import java.time.Instant
import java.util.UUID

/**
 * Read-only storage for the public Playing Tonight feed (PT-3). Anchored on the
 * session OWNER participant; the discovery query mirrors the Grid's `ST_DWithin`/
 * `ST_Distance` candidate query against `user_locations.geom` (zone-only — precise
 * coordinates never leave this layer). The service applies block/hidden/online/
 * thumbnail resolution and the zone bucketing on top of these rows.
 */
interface TonightFeedRepository {
    /**
     * Live sessions near [viewerUserId]: each row is one active, non-expired,
     * map-visible session whose OWNER passes the same discovery eligibility gates
     * as the Grid and is within [radiusMeters]. [intent] (when non-null) narrows to
     * matching `tonight_sessions.intent`. Ordered by a coarse km bucket (distance-independent
     * when the owner hides distance), a stable pseudo-random tiebreak, then session id;
     * capped at [limit]. The caller must have already verified the viewer has
     * a location (an empty result here can also mean "no eligible sessions").
     */
    suspend fun feedNear(
        viewerUserId: UUID,
        radiusMeters: Int,
        intent: String?,
        limit: Int,
        now: Instant,
        filters: DiscoveryFilters = DiscoveryFilters(),
        match: TonightFeedMatch = TonightFeedMatch(),
    ): List<TonightFeedRow>

    /**
     * T4b venue roster: sessions with a LIVE check-in at one of [venueIds], past their own
     * `visible_from` and under their 6-hour cap, whose every participant is still there (photo-verified,
     * not incognito or restricted, an own cell, never a travel point, reported at or after
     * [locationFreshSince] and within [presenceRadiusMeters] of the venue), and whose owner is
     * photo-verified. Every other owner gate of [feedNear] (eligibility, risk, incognito, travel
     * opt-out, map opt-in, verified-only, the looking-for [match]) is the same SQL. Rows carry
     * [TonightFeedRow.checkInVenueId]; callers must never map location from them. The default answers
     * nothing (fails closed).
     */
    suspend fun feedAtVenues(
        viewerUserId: UUID,
        venueIds: List<UUID>,
        limit: Int,
        now: Instant,
        match: TonightFeedMatch,
        presenceRadiusMeters: Double,
        locationFreshSince: Instant,
    ): List<TonightFeedRow> = emptyList()

    /**
     * T2: who [viewerUserId] is for the "looking for" match (their kinds, from their own profile and
     * partner link, never from the client), whether they are photo-verified, and what their own live
     * or scheduled session is looking for.
     */
    suspend fun viewerMatchContext(
        viewerUserId: UUID,
        now: Instant,
    ): TonightViewerMatch
}

/** T2: the viewer side of the match, all derived server-side. */
data class TonightViewerMatch(
    val viewerKinds: List<String> = emptyList(),
    val viewerPhotoVerified: Boolean = false,
    val ownLookingFor: List<String> = emptyList(),
)

/**
 * T2 feed match for [TonightFeedRepository.feedNear]. [apply] false ("Everyone") drops the looking-for
 * match; verified-only sessions are shown only when [viewer] is photo-verified either way. The default
 * is "Everyone" seen by an unverified viewer, so it fails closed on verified-only sessions.
 * [hiddenFromViewerIds] are the people hiding from the viewer ("Hide from people you know"): an owner's
 * partner among them never makes the owner a couple to this viewer.
 */
data class TonightFeedMatch(
    val apply: Boolean = false,
    val viewer: TonightViewerMatch = TonightViewerMatch(),
    val hiddenFromViewerIds: Set<UUID> = emptySet(),
)

/**
 * Server-internal feed row. Carries the OWNER identity, the cell-to-cell distance and the
 * coarse zone indices (0.02-degree grid) of the owner's EFFECTIVE location, plus the linked
 * partner (for `mode='together'`) as raw ids the service resolves. Precise coordinates are
 * NEVER read; the zone leaves the service only when the owner shows distance.
 */
data class TonightFeedRow(
    val sessionId: UUID,
    val mode: String,
    val intent: String,
    val hostMode: String,
    val note: String?,
    val photoMediaAssetId: UUID?,
    val ownerUserId: UUID,
    val ownerDisplayName: String,
    val ownerShowDistance: Boolean,
    val ownerDistanceMeters: Double,
    val ownerThumbnailMediaAssetId: UUID?,
    val ownerZoneX: Int,
    val ownerZoneY: Int,
    val partnerUserId: UUID?,
    val partnerDisplayName: String?,
    val partnerThumbnailMediaAssetId: UUID?,
    // The partner's own declared age and gender for the mini's marks; the repository fills them only
    // under the Grid's partner rule for a public partner (JdbcTonightFeedRepository.PARTNER_MARKS_SHOWN).
    val partnerAge: Int? = null,
    val partnerGender: String? = null,
    // T1: `zone` (default) or `city`; for `city`, where the session is placed (null for `zone`).
    val locationPrecision: String = "zone",
    val cityPoint: TonightCityPoint? = null,
    // T1: the linked partner of a together session hides distance or is incognito: list-only.
    val partnerHidesLocation: Boolean = false,
    // T2: when a session planned for later tonight goes live; null once it is live. Such a row is
    // list-only (no bubble, no zone) until then.
    val startsLaterAt: Instant? = null,
    // T4b: set only by [TonightFeedRepository.feedAtVenues] (the roster): the venue this row is
    // checked in at. Server-internal; never mapped to any DTO.
    val checkInVenueId: UUID? = null,
)

/**
 * T1 "Just my city" placement: a directory city's own point (with its [name]), or a coarse
 * 0.05-degree cell of the owner's public point (no name). Public reference points, never the owner's.
 */
data class TonightCityPoint(
    val latitude: Double,
    val longitude: Double,
    val name: String?,
)
