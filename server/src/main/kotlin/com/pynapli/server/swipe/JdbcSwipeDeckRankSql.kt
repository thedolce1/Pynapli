package com.pynapli.server.swipe

import com.pynapli.server.discovery.CoupleVerifiedFilterSql
import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.discovery.LifestyleFilterSql
import com.pynapli.server.discovery.LinkedPartnerFilterSql
import com.pynapli.server.discovery.PartnerFilterSql
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.grid.GridActivitySql
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.location.viewerCenterGeomSql
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * RANK phase of the Swipe deck. Location privacy (L-08..L-14) follows the Grid exactly:
 *  - everything is measured from the CENTRE OF THE VIEWER'S CELL at their effective location
 *    (travel point when travelling, else home), never from raw GPS;
 *  - membership is the cell-to-cell distance of the candidate's EFFECTIVE location within the
 *    radius step, so a traveller is matched only where they travel, and two people in one cell are
 *    always in or out together;
 *  - order (S2-3, coarsened in the S2-3 review, B1) is the relaxation rung, the rank tier (0 boosted,
 *    1 active with an approved public photo, 2 dormant 30+ days or photo-less: the Grid's
 *    GridActivitySql rule), the soft score, then the PUBLIC distance band (exactly the band the card's
 *    distance label shows; for someone who hides distance, the band of a keyed pseudo-random bucket),
 *    then a keyed tiebreak per viewer and UTC day ([rotationSeed], SwipeDeckRotation), then the id. So
 *    within one visible group (rung, tier, score, band) the order carries no information.
 *
 * Candidates come from two GiST-backed ST_DWithin lookups (home GPS, active travel point) padded
 * by [CoarseLocation.CELL_PAD_METERS], so the exact cell-to-cell test never misses anyone; or, with
 * [forcedTargetUserIds], from that id list (linked-only decks, and the later pages of a deck session,
 * which re-rank only the session's stored natural order: SwipeDeckQueryAction).
 *
 * Relaxation (S2-3 review S2): with [relaxation] (the ladder rungs, SwipeDeckRelaxation.steps) the
 * query filters by the widest rung and computes `relax_level`, the first rung (0 = the viewer's own
 * filters) each candidate passes, and orders by it first. One rank for the whole ladder.
 *
 * Returns, in natural order: the first [orderWindow] unboosted rows (the first [limit] of them are the
 * page window, the rest have `beyond_window` set: the session's stored natural order), up to
 * [boostedWindow] boosted rows, and up to [likerWindow] unboosted people past the page window who
 * liked or Pineapple-liked [likerViewerId] (`liker_priority`; never someone whose pass on them was
 * recycled, never someone already dealt to them since [likerSince]). SwipeDeckPlacement lays out the
 * page.
 */
internal fun Connection.queryDeckRank(
    viewerUserId: UUID,
    radiusMeters: Int,
    limit: Int,
    filters: DiscoveryFilters,
    excludedTargetUserIds: Set<UUID>,
    userSpecificViewerId: UUID?,
    forcedTargetUserIds: Set<UUID>? = null,
    boostedWindow: Int = limit,
    // People hiding from the viewer (contact blocks): never counted as a shown partner (linkedOnly).
    hiddenFromViewerIds: Set<UUID> = emptySet(),
    // A Psync deck's other partner: the partner rules (Linked, verified couples) must hold for both.
    coViewerUserId: UUID? = null,
    // G3-C "Browse a city": rank from the destination cell; only the viewer's centre moves.
    browseCenter: BrowseCenter? = null,
    // S2-3: the tiebreak seed (SwipeDeckRotation.seed: per viewer and UTC day, keyed).
    rotationSeed: String,
    // S2-3 review B1(c): the hidden-distance bucket seed, keyed (SwipeRankingKey) from the viewer's cell.
    hiddenBucketSeed: String,
    // S2-3: whose likes lift a card (the viewer); null = no lift (a Psync deck).
    likerViewerId: UUID? = if (coViewerUserId == null) viewerUserId else null,
    // S2-3: how many lifted-liker candidates past the page window to bring along.
    likerWindow: Int = limit,
    // S2-3 review S3: how many unboosted rows of natural order to return (the stored list); >= limit.
    orderWindow: Int = limit,
    // S2-3 review S2: the relaxation rungs (empty = the strict pass only).
    relaxation: List<SwipeRelaxationStep> = emptyList(),
    // S2-3 review B1(e): at most one lift a day: a liker dealt to the viewer since then is not lifted.
    likerSince: Instant? = null,
): List<DeckRankRow> {
    val widestFilters = relaxation.lastOrNull()?.filters ?: filters
    val widestRadius = (relaxation.map { it.radiusMeters } + radiusMeters).max()
    val paddedRadius = widestRadius + CoarseLocation.CELL_PAD_METERS
    val partnerViewers = listOfNotNull(viewerUserId, coViewerUserId)
    val levels = RelaxLevels(filters, radiusMeters, relaxation)
    val candidateSource =
        if (forcedTargetUserIds == null) {
            // G3-G: nearest-first and capped above 100 km, so the 250 and 500 km steps stay bounded.
            CoarseLocation.nearbyIdsSql(widestRadius)
        } else {
            "SELECT unnest(?::uuid[]) AS user_id"
        }
    val sql =
        """
        WITH viewer_location AS (
            -- Passport/travel mode (SWIPE_IMPLEMENTATION_SPEC L339-354): an active travel point
            -- overrides GPS. Snapped to the viewer's cell (L-10/L-14).
            -- Viewer-scoped values are bound here once, not per candidate.
            SELECT cell.geom,
                   -- S2-3 review B1(c): the hidden-distance bucket seed, keyed from the cell in Kotlin.
                   ?::text AS order_seed,
                   -- S2-3 rotation: the tiebreak is seeded per viewer and UTC day (keyed, from Kotlin).
                   ?::text AS rotation_seed,
                   -- S2-3 liker lift: whose likes count (NULL on a Psync deck) and since when a deal
                   -- spends the day's lift.
                   ?::uuid AS liker_viewer_id,
                   ?::timestamptz AS liker_since
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
            CROSS JOIN LATERAL (SELECT pynapli_location_cell(${viewerCenterGeomSql(browseCenter)}) AS geom) cell
            WHERE ul.user_id = ?
        ),
        candidate_ids AS (
$candidateSource
        ),
        -- S2-3 rank tiers (the Grid's, GridActivitySql): one approved-photo owner set for the
        -- candidates, hash-joined below with user_last_active, instead of an EXISTS per candidate.
        tier_photo_owners AS (
            ${GridActivitySql.approvedProfilePhotoOwners(candidates = "candidate_ids", tag = "tier_po")}
        ),
        -- S2-3 "they liked you" (review S4: one scan of the viewer's incoming likes, not a subquery per
        -- candidate): 2 = a live Pineapple Like, 1 = a live like (a travel like only within its 24 h
        -- tail, as for matching). Internal to the placement; never on the card. Not lifted, so absent:
        -- a liker whose pass the viewer made recycled (B1(d)), and a liker already dealt to the viewer
        -- today (B1(e), one lift a day).
        viewer_likers AS (
            SELECT lk.actor_user_id AS user_id,
                   MAX(CASE WHEN lk.action = 'pineapple_like' THEN 2 ELSE 1 END) AS liker_priority
            FROM viewer_location vlv
            JOIN swipe_actions lk ON lk.target_user_id = vlv.liker_viewer_id
            LEFT JOIN travel_locations lk_tl ON lk_tl.id = lk.travel_location_id
            WHERE lk.action IN ('like', 'pineapple_like')
              AND lk.rewound_at IS NULL
              AND (
                  lk.travel_location_id IS NULL
                  OR lk_tl.active_until IS NULL
                  OR lk_tl.active_until > now() - INTERVAL '24 hours'
              )
              AND NOT EXISTS (
                  SELECT 1 FROM swipe_actions rcy
                  WHERE rcy.actor_user_id = vlv.liker_viewer_id
                    AND rcy.target_user_id = lk.actor_user_id
                    AND rcy.rewound_at IS NULL
                    AND ${SwipePassRecycling.expiredPass("rcy", tag = "vlrp")}
              )
              AND NOT EXISTS (
                  SELECT 1 FROM swipe_deck_cards dealt
                  WHERE dealt.viewer_user_id = vlv.liker_viewer_id
                    AND dealt.target_user_id = lk.actor_user_id
                    AND dealt.dealt_at >= vlv.liker_since
              )
            GROUP BY lk.actor_user_id
        ),
        -- MATERIALIZED, and the distance behind an OFFSET 0 fence: the coarse distance is a spheroid
        -- ST_Distance and the costliest thing here. Left to the planner it is inlined into the
        -- radius test, the output column and the order key, and so computed three times a candidate.
        candidates AS MATERIALIZED (
            SELECT u.id AS user_id,
                   COALESCE(NULLIF(p.display_name, ''), 'New member') AS display_name,
                   p.display_age,
                   p.bio,
                   array_remove(ARRAY[p.experience_level], NULL) || COALESCE(p.lifestyle_tags, '{}'::text[]) || COALESCE(p.logistics_tags, '{}'::text[]) AS profile_tags,
                   p.verified_at IS NOT NULL AS verified,
                   ds.show_distance,
                   -- Cell-to-cell distance from the target's EFFECTIVE location: never a raw GPS
                   -- distance, never a traveller's home.
                   coarse.distance_meters,
                   EXISTS (
                       SELECT 1
                       FROM boost_activations ba
                       WHERE ba.user_id = u.id
                         AND ba.status = 'active'
                         AND ba.ends_at > now()
                   ) AS is_boosted,
                   -- SWIPE_IMPLEMENTATION_SPEC L348: "Visiting" pill for a target in travel mode.
                   target_travel.id IS NOT NULL AS visiting,
                   -- FILTERS_SPEC "Prefer verified": with verifiedPreferred on, +1 when the target is
                   -- photo-verified and +1 more when they are couple-verified for this viewer (S2-3:
                   -- exactly the couple badge, CoupleVerifiedFilterSql, which implies verified).
                   (CASE WHEN ?::boolean AND p.verified_at IS NOT NULL THEN 1 ELSE 0 END)
                   + (CASE WHEN ?::boolean AND (TRUE ${CoupleVerifiedFilterSql.predicate(user = "u", profile = "p", settings = "ds", viewerCount = partnerViewers.size)}) THEN 1 ELSE 0 END) AS soft_score,
                   -- S2-3 tier 2 (GridActivitySql.demoted): dormant 30+ days or no approved public photo.
                   ${GridActivitySql.demotedJoined(user = "u", lastActive = "tier_ula", photoOwner = "tier_photo")} AS demoted,
                   COALESCE(vl.liker_priority, 0) AS liker_priority${levels.strictColumnsSql(partnerViewers.size)}
            FROM viewer_location v
            JOIN candidate_ids c ON true
            JOIN user_locations ul ON ul.user_id = c.user_id
            JOIN users u ON u.id = ul.user_id
            JOIN profiles p ON p.user_id = u.id
            JOIN discovery_settings ds ON ds.user_id = u.id
            LEFT JOIN account_risk_states ars ON ars.user_id = u.id
            LEFT JOIN travel_locations target_travel
              ON target_travel.user_id = u.id
             AND target_travel.status = 'active'
             AND target_travel.active_until IS NULL
            LEFT JOIN tier_photo_owners tier_photo ON tier_photo.user_id = u.id
            LEFT JOIN user_last_active tier_ula ON tier_ula.user_id = u.id
            LEFT JOIN viewer_likers vl ON vl.user_id = u.id
            CROSS JOIN LATERAL (
                SELECT pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) AS distance_meters
                OFFSET 0
            ) coarse
            WHERE (?::uuid IS NULL OR u.id <> ?::uuid)
              AND u.status = 'active'
              AND u.deleted_at IS NULL
              AND p.visibility_status = 'visible'
              AND ds.swipe_visible = true
              AND ds.incognito = false
              -- PROFILE_SETTINGS_SPEC "Visible while traveling".
              AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
              AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- Radius membership (L-09): the effective location's cell within the (widest) radius step.
              AND coarse.distance_meters <= ?
              -- Below, the soft filters are the WIDEST rung's (the viewer's own on a strict pass);
              -- relax_level (ranked) says which rung each candidate first passes.
              AND (?::integer IS NULL OR p.display_age >= ?::integer)
              AND (?::integer IS NULL OR p.display_age <= ?::integer)
              AND (?::boolean = false OR p.verified_at IS NOT NULL)
              AND (?::boolean = false OR p.face_photo_verified_at IS NOT NULL)
              AND (?::boolean = false OR p.age_verified_at IS NOT NULL)
              -- "Verified couples only": exactly the couple-verified badge for this viewer. Also runs
              -- on the linked-only forced-id path, which reaches this query with linkedOnly cleared.
              -- Never relaxed.
              ${CoupleVerifiedFilterSql.predicate(user = "u", profile = "p", settings = "ds", viewerCount = partnerViewers.size)}
              AND (cardinality(?::text[]) = 0 OR p.discovery_style = ANY(?::text[]))
              AND (cardinality(?::text[]) = 0 OR (p.intents IS NOT NULL AND p.intents && ?::text[]))
              -- Lifestyle groups + boundaries (LifestyleFilterSql): same predicate on every surface.
              ${LifestyleFilterSql.predicates("p")}
              AND (cardinality(?::text[]) = 0 OR (p.logistics_tags IS NOT NULL AND p.logistics_tags && ?::text[]))
              -- Structured identity filters: hard match against the stored gender / orientation key.
              AND (cardinality(?::text[]) = 0 OR p.gender = ANY(?::text[]))
              AND (cardinality(?::text[]) = 0 OR p.orientation = ANY(?::text[]))
              -- FILTERS_SPEC L377 "Has photos": at least one approved, visible public photo.
              AND (
                  ?::boolean = false
                  OR EXISTS (
                      SELECT 1
                      FROM media_albums has_photo_ma
                      JOIN media_album_items has_photo_mai
                        ON has_photo_mai.album_id = has_photo_ma.id
                       AND has_photo_mai.removed_at IS NULL
                      JOIN media_assets has_photo_m
                        ON has_photo_m.id = has_photo_mai.media_asset_id
                       AND has_photo_m.owner_user_id = has_photo_ma.owner_user_id
                       AND has_photo_m.deleted_at IS NULL
                      WHERE has_photo_ma.owner_user_id = u.id
                        AND has_photo_ma.kind = 'profile'
                        AND has_photo_ma.visibility_status = 'visible'
                        AND has_photo_ma.deleted_at IS NULL
                        AND has_photo_m.media_type = 'image'
                        AND has_photo_m.processing_status = 'ready'
                        AND has_photo_m.moderation_status = 'approved'
                        AND has_photo_m.intended_album_kind = 'profile'
                  )
              )
              -- FILTERS_SPEC "Has private album": a visible private album with an approved photo.
              -- Discovery signal only; it grants no album access.
              AND (
                  ?::boolean = false
                  OR EXISTS (
                      SELECT 1
                      FROM media_albums has_private_ma
                      JOIN media_album_items has_private_mai
                        ON has_private_mai.album_id = has_private_ma.id
                       AND has_private_mai.removed_at IS NULL
                      JOIN media_assets has_private_m
                        ON has_private_m.id = has_private_mai.media_asset_id
                       AND has_private_m.owner_user_id = has_private_ma.owner_user_id
                       AND has_private_m.deleted_at IS NULL
                      WHERE has_private_ma.owner_user_id = u.id
                        AND has_private_ma.kind = 'private'
                        AND has_private_ma.visibility_status = 'visible'
                        AND has_private_ma.deleted_at IS NULL
                        AND has_private_m.media_type = 'image'
                        AND has_private_m.processing_status = 'ready'
                        AND has_private_m.moderation_status = 'approved'
                  )
              )
              -- "Linked" (linkedOnly): exactly whether the card shows this viewer a partner mini
              -- (LinkedPartnerFilterSql), the same rule as the Grid's.
              ${LinkedPartnerFilterSql.predicate(user = "u", settings = "ds", viewerCount = partnerViewers.size)}
              -- Partner filters + "No single men" (PartnerFilterSql): the same partner gate as Linked,
              -- for every viewer (both session partners on a Psync deck). Kept on the linked-only
              -- forced-id path too (only linkedOnly is cleared there). Never relaxed.
              ${PartnerFilterSql.predicates(user = "u", profile = "p", settings = "ds", viewerCount = partnerViewers.size)}
              -- Already swiped (live decisions only).
              AND (
                  ?::uuid IS NULL
                  OR NOT EXISTS (
                      SELECT 1 FROM swipe_actions sa
                      WHERE sa.actor_user_id = ?::uuid
                        AND sa.target_user_id = u.id
                        AND sa.rewound_at IS NULL
                        -- Pass recycling (S2-3): a pass over 30 days old no longer excludes.
                        ${SwipePassRecycling.stillExcludes("sa")}
                  )
              )
              AND (
                  ?::boolean = false
                  OR u.id <> ALL(?::uuid[])
              )
        ),
        ranked AS (
            SELECT c.*,
                   -- S2-3 rank tier, the Grid's: 0 boosted, 1 active with a photo, 2 dormant or photo-less.
                   CASE WHEN c.is_boosted THEN 0 WHEN c.demoted THEN 2 ELSE 1 END AS rank_tier,
                   -- S2-3 review S2: the first relaxation rung this candidate passes (0 = strict).
                   ${levels.relaxLevelSql("c")} AS relax_level,
                   -- L-08 placement bucket: whole-km coarse bucket, or for someone who hides distance a
                   -- pseudo-random one (seed keyed from the cell, B1(c)) that says nothing about where.
                   pynapli_order_bucket_m(c.show_distance, c.distance_meters, ?, v.order_seed, c.user_id) AS order_bucket,
                   pynapli_order_tiebreak(v.rotation_seed, c.user_id) AS order_tiebreak
            FROM candidates c
            CROSS JOIN viewer_location v
        ),
        banded AS (
            -- S2-3 review B1(a): order by the PUBLIC band, exactly what the card's distance label shows
            -- (a whole-km bucket always falls in the band of the distance it came from).
            SELECT r.*, pynapli_public_distance_m(r.order_bucket::double precision) AS order_band
            FROM ranked r
        ),
        numbered AS (
            SELECT b.*,
                   ROW_NUMBER() OVER (
                       ORDER BY b.relax_level ASC, b.rank_tier ASC, b.soft_score DESC, b.order_band ASC, b.order_tiebreak ASC, b.user_id ASC
                   ) AS natural_rank,
                   ROW_NUMBER() OVER (
                       PARTITION BY b.is_boosted
                       ORDER BY b.relax_level ASC, b.rank_tier ASC, b.soft_score DESC, b.order_band ASC, b.order_tiebreak ASC, b.user_id ASC
                   ) AS group_rank
            FROM banded b
        ),
        liker_numbered AS (
            SELECT n.*,
                   -- Lift candidates (unboosted likers past the page window): Pineapple Likes first.
                   ROW_NUMBER() OVER (
                       PARTITION BY (NOT n.is_boosted AND n.liker_priority > 0 AND n.group_rank > ?)
                       ORDER BY n.liker_priority DESC, n.natural_rank ASC
                   ) AS liker_rank
            FROM numbered n
        )
        -- The unboosted natural order (page window, then the stored list), plus the best boosted
        -- candidates however far down they sit (MONETIZATION_SPEC "Boost") and the best lift candidates
        -- (S2-3), for SwipeDeckPlacement to lay out.
        SELECT ln.*,
               (NOT ln.is_boosted AND ln.group_rank > ?) AS beyond_window
        FROM liker_numbered ln
        WHERE (NOT ln.is_boosted AND ln.group_rank <= ?)
           OR (ln.is_boosted AND ln.group_rank <= ?)
           OR (NOT ln.is_boosted AND ln.liker_priority > 0 AND ln.group_rank > ? AND ln.liker_rank <= ?)
        ORDER BY ln.natural_rank ASC
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        val styles = createArrayOf("text", widestFilters.discoveryStyles.toTypedArray())
        val intents = createArrayOf("text", widestFilters.intents.toTypedArray())
        val logisticsTags = createArrayOf("text", widestFilters.logisticsTags.toTypedArray())
        val genders = createArrayOf("text", widestFilters.genders.toTypedArray())
        val orientations = createArrayOf("text", widestFilters.orientations.toTypedArray())
        val excludedIds = createArrayOf("uuid", excludedTargetUserIds.toTypedArray())
        // Bound in SQL order; the running index keeps added placeholders from shifting the rest.
        var index = 1
        // viewer_location: hidden-bucket seed, rotation seed, liker viewer, liker day start, viewer.
        statement.setString(index++, hiddenBucketSeed)
        statement.setString(index++, rotationSeed)
        statement.setNullableUuid(index++, likerViewerId)
        if (likerSince == null) {
            statement.setNull(index++, java.sql.Types.TIMESTAMP)
        } else {
            statement.setTimestamp(index++, Timestamp.from(likerSince))
        }
        statement.setObject(index++, viewerUserId)
        if (forcedTargetUserIds == null) {
            // Index pre-filter radius (home GPS + travel point), padded by the cell slack.
            statement.setDouble(index++, paddedRadius)
            statement.setDouble(index++, paddedRadius)
        } else {
            statement.setArray(index++, createArrayOf("uuid", forcedTargetUserIds.toTypedArray()))
        }
        // Soft score: verified, then couple-verified for these viewers (the badge rule).
        statement.setBoolean(index++, filters.verifiedPreferred)
        statement.setBoolean(index++, filters.verifiedPreferred)
        index = CoupleVerifiedFilterSql.bind(statement, this, index, filters.verifiedPreferred, partnerViewers, hiddenFromViewerIds)
        // The strict-filter columns the relax level is computed from (none on a strict pass).
        index = levels.bindStrictColumns(statement, this, index, partnerViewers, hiddenFromViewerIds)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        // Exact cell-to-cell radius membership (the widest rung's radius).
        statement.setDouble(index++, widestRadius.toDouble())
        statement.setObject(index++, widestFilters.minimumAge)
        statement.setObject(index++, widestFilters.minimumAge)
        statement.setObject(index++, widestFilters.maximumAge)
        statement.setObject(index++, widestFilters.maximumAge)
        statement.setBoolean(index++, widestFilters.verifiedOnly)
        statement.setBoolean(index++, widestFilters.facePhotoVerifiedOnly)
        statement.setBoolean(index++, widestFilters.ageVerifiedOnly)
        // Never relaxed: the same in every rung.
        index = CoupleVerifiedFilterSql.bind(statement, this, index, widestFilters.verifiedCouplesOnly, partnerViewers, hiddenFromViewerIds)
        statement.setArray(index++, styles)
        statement.setArray(index++, styles)
        statement.setArray(index++, intents)
        statement.setArray(index++, intents)
        index = LifestyleFilterSql.bind(statement, this, index, widestFilters.lifestyleTags, widestFilters.boundaryItems)
        statement.setArray(index++, logisticsTags)
        statement.setArray(index++, logisticsTags)
        statement.setArray(index++, genders)
        statement.setArray(index++, genders)
        statement.setArray(index++, orientations)
        statement.setArray(index++, orientations)
        statement.setBoolean(index++, widestFilters.withPhotosOnly)
        statement.setBoolean(index++, widestFilters.hasPrivateAlbumOnly)
        index = LinkedPartnerFilterSql.bind(statement, this, index, widestFilters.linkedOnly, partnerViewers, hiddenFromViewerIds)
        index = PartnerFilterSql.bind(statement, this, index, widestFilters, partnerViewers, hiddenFromViewerIds)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setBoolean(index++, excludedTargetUserIds.isNotEmpty())
        statement.setArray(index++, excludedIds)
        // ranked: the hidden placement span (the viewer's own radius).
        statement.setInt(index++, radiusMeters)
        // liker_numbered: the page window.
        statement.setInt(index++, limit)
        // beyond_window: the page window.
        statement.setInt(index++, limit)
        // WHERE: the natural-order window, the boosted window, the page window, the liker window.
        statement.setInt(index++, maxOf(orderWindow, limit))
        statement.setInt(index++, boostedWindow)
        statement.setInt(index++, limit)
        statement.setInt(index++, likerWindow)
        statement.executeDeckRankRows()
    }
}

/**
 * S2-3 review S2: the relaxation ladder as one rank. Level 0 is the viewer's own filters and radius,
 * level k the k-th rung of [relaxation] (SwipeDeckRelaxation.steps, cumulative). The query filters by the
 * widest rung; a candidate's `relax_level` is the first level whose filters it passes.
 *
 * Every rung relaxes whole filter groups (age, looking-for, lifestyle, verified and Who, radius), so a
 * group's value at any level is either the viewer's own (strict) or the widest one (age has a middle
 * value, +-3 years). A level therefore needs, beyond the WHERE, only: the strict predicate of each group
 * it still holds strict (one boolean column per group, bound once), and its own age bounds and radius
 * (validated integers, inlined as literals: they need no binds and keep the 18..99 clamp exactly).
 */
private class RelaxLevels(
    private val strictFilters: DiscoveryFilters,
    private val strictRadius: Int,
    relaxation: List<SwipeRelaxationStep>,
) {
    private val levels: List<Pair<DiscoveryFilters, Int>> =
        if (relaxation.isEmpty()) emptyList() else listOf(strictFilters to strictRadius) + relaxation.map { it.filters to it.radiusMeters }

    private val widest = levels.lastOrNull()

    private fun looking(f: DiscoveryFilters): Any = listOf(f.intents, f.discoveryStyles)

    private fun lifestyle(f: DiscoveryFilters): Any = listOf(f.lifestyleTags, f.boundaryItems, f.logisticsTags)

    private fun verifiedAndWho(f: DiscoveryFilters): Any = listOf(f.verifiedOnly, f.facePhotoVerifiedOnly, f.ageVerifiedOnly, f.linkedOnly)

    /** `, <strict group booleans>` for the candidates select list; empty on a strict pass. */
    fun strictColumnsSql(viewerCount: Int): String {
        if (widest == null) return ""
        return """,
                   COALESCE((
                       TRUE
                       AND (cardinality(?::text[]) = 0 OR p.discovery_style = ANY(?::text[]))
                       AND (cardinality(?::text[]) = 0 OR (p.intents IS NOT NULL AND p.intents && ?::text[]))
                   ), false) AS strict_looking,
                   COALESCE((
                       TRUE
                       ${LifestyleFilterSql.predicates("p")}
                       AND (cardinality(?::text[]) = 0 OR (p.logistics_tags IS NOT NULL AND p.logistics_tags && ?::text[]))
                   ), false) AS strict_lifestyle,
                   COALESCE((
                       TRUE
                       AND (?::boolean = false OR p.verified_at IS NOT NULL)
                       AND (?::boolean = false OR p.face_photo_verified_at IS NOT NULL)
                       AND (?::boolean = false OR p.age_verified_at IS NOT NULL)
                       ${LinkedPartnerFilterSql.predicate(user = "u", settings = "ds", viewerCount = viewerCount)}
                   ), false) AS strict_verified"""
    }

    fun bindStrictColumns(
        statement: java.sql.PreparedStatement,
        connection: Connection,
        startIndex: Int,
        partnerViewers: List<UUID>,
        hiddenFromViewerIds: Set<UUID>,
    ): Int {
        if (widest == null) return startIndex
        var index = startIndex
        val f = strictFilters
        val styles = connection.createArrayOf("text", f.discoveryStyles.toTypedArray())
        val intents = connection.createArrayOf("text", f.intents.toTypedArray())
        val logistics = connection.createArrayOf("text", f.logisticsTags.toTypedArray())
        statement.setArray(index++, styles)
        statement.setArray(index++, styles)
        statement.setArray(index++, intents)
        statement.setArray(index++, intents)
        index = LifestyleFilterSql.bind(statement, connection, index, f.lifestyleTags, f.boundaryItems)
        statement.setArray(index++, logistics)
        statement.setArray(index++, logistics)
        statement.setBoolean(index++, f.verifiedOnly)
        statement.setBoolean(index++, f.facePhotoVerifiedOnly)
        statement.setBoolean(index++, f.ageVerifiedOnly)
        index = LinkedPartnerFilterSql.bind(statement, connection, index, f.linkedOnly, partnerViewers, hiddenFromViewerIds)
        return index
    }

    /** The `relax_level` expression over the candidates alias [c]; `0` on a strict pass. No binds. */
    fun relaxLevelSql(c: String): String {
        val (widestFilters, widestRadius) = widest ?: return "0"
        val branches =
            levels.dropLast(1).mapIndexed { level, (f, radius) ->
                val conditions = ArrayList<String>()
                if (f.minimumAge != widestFilters.minimumAge || f.maximumAge != widestFilters.maximumAge) {
                    val bounds =
                        listOfNotNull(
                            f.minimumAge?.let { "$c.display_age >= $it" },
                            f.maximumAge?.let { "$c.display_age <= $it" },
                        )
                    if (bounds.isNotEmpty()) conditions += "COALESCE(${bounds.joinToString(" AND ")}, false)"
                }
                if (radius < widestRadius) conditions += "$c.distance_meters <= $radius"
                if (looking(f) != looking(widestFilters)) conditions += "$c.strict_looking"
                if (lifestyle(f) != lifestyle(widestFilters)) conditions += "$c.strict_lifestyle"
                if (verifiedAndWho(f) != verifiedAndWho(widestFilters)) conditions += "$c.strict_verified"
                val condition = if (conditions.isEmpty()) "TRUE" else conditions.joinToString(" AND ")
                "WHEN $condition THEN $level"
            }
        return "(CASE ${branches.joinToString(" ")} ELSE ${levels.size - 1} END)"
    }
}
