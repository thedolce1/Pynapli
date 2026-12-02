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
import java.util.UUID

/**
 * RANK phase of the Swipe deck. Location privacy (L-08..L-14) follows the Grid exactly:
 *  - everything is measured from the CENTRE OF THE VIEWER'S CELL at their effective location
 *    (travel point when travelling, else home), never from raw GPS;
 *  - membership is the cell-to-cell distance of the candidate's EFFECTIVE location within the
 *    radius step, so a traveller is matched only where they travel, and two people in one cell are
 *    always in or out together;
 *  - order (S2-3) is the rank tier (0 boosted, 1 active with an approved public photo, 2 dormant 30+
 *    days or photo-less: the Grid's GridActivitySql rule, so the two surfaces agree), then the soft
 *    score, then the coarse km bucket (distance-independent for people who hide it, seeded by the
 *    viewer's cell), then a pseudo-random tiebreak seeded per viewer and UTC day ([rotationSeed],
 *    SwipeDeckRotation), then the id.
 *
 * Candidates come from two GiST-backed ST_DWithin lookups (home GPS, active travel point) padded
 * by [CoarseLocation.CELL_PAD_METERS], so the exact cell-to-cell test never misses anyone; or, with
 * [forcedTargetUserIds], from that id list (linked-only decks).
 *
 * Returns the first [limit] unboosted candidates in natural order (`group_rank`), plus up to
 * [boostedWindow] boosted candidates and up to [likerWindow] unboosted people who liked or
 * Pineapple-liked [likerViewerId] (`liker_priority`, Pineapple first) from anywhere in the radius
 * step, all in natural order; [SwipeDeckPlacement] then lays out the page.
 *
 * When [userSpecificViewerId] is null the query is exclusion-free (no self or already-swiped
 * filter). The order, the couple-verified score and the liker lift are per viewer, so such a window
 * is only ever cached for this viewer and day (JdbcSwipeDeckQueryActions).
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
    // S2-3: the tiebreak seed (SwipeDeckRotation.seed: per viewer and UTC day).
    rotationSeed: String = SwipeDeckRotation.seed(viewerUserId, coViewerUserId, java.time.LocalDate.now(java.time.ZoneOffset.UTC)),
    // S2-3: whose likes lift a card (the viewer); null = no lift (a Psync deck).
    likerViewerId: UUID? = if (coViewerUserId == null) viewerUserId else null,
    // S2-3: how many lifted-liker candidates beyond the window to bring along.
    likerWindow: Int = limit,
): List<DeckRankRow> {
    val paddedRadius = radiusMeters + CoarseLocation.CELL_PAD_METERS
    val partnerViewers = listOfNotNull(viewerUserId, coViewerUserId)
    val candidateSource =
        if (forcedTargetUserIds == null) {
            // G3-G: nearest-first and capped above 100 km, so the 250 and 500 km steps stay bounded.
            CoarseLocation.nearbyIdsSql(radiusMeters)
        } else {
            "SELECT unnest(?::uuid[]) AS user_id"
        }
    val sql =
        """
        WITH viewer_location AS (
            -- Passport/travel mode (SWIPE_IMPLEMENTATION_SPEC L339-354): an active travel point
            -- overrides GPS. Snapped to the viewer's cell (L-10/L-14).
            -- The order seed is built here once, not per candidate.
            SELECT cell.geom,
                   -- The hidden-distance bucket stays seeded by the cell (L-08, unchanged by S2-3).
                   'deck:' || ST_AsText(cell.geom::geometry) AS order_seed,
                   -- S2-3 rotation: the tiebreak is seeded per viewer and UTC day (bound from Kotlin).
                   ?::text AS rotation_seed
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
                   -- S2-3 "they liked you" lift: 2 = a live Pineapple Like on the viewer, 1 = a live like
                   -- (a travel like only within its 24 h tail, as for matching), 0 = none. Internal to the
                   -- placement; never on the card. NULL viewer (a Psync deck) = no lift.
                   COALESCE((
                       SELECT MAX(CASE WHEN lk.action = 'pineapple_like' THEN 2 ELSE 1 END)
                       FROM swipe_actions lk
                       LEFT JOIN travel_locations lk_tl ON lk_tl.id = lk.travel_location_id
                       WHERE lk.actor_user_id = u.id
                         AND lk.target_user_id = ?::uuid
                         AND lk.action IN ('like', 'pineapple_like')
                         AND lk.rewound_at IS NULL
                         AND (
                             lk.travel_location_id IS NULL
                             OR lk_tl.active_until IS NULL
                             OR lk_tl.active_until > now() - INTERVAL '24 hours'
                         )
                   ), 0) AS liker_priority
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
              -- Radius membership (L-09): the effective location's cell within the radius step.
              AND coarse.distance_meters <= ?
              AND (?::integer IS NULL OR p.display_age >= ?::integer)
              AND (?::integer IS NULL OR p.display_age <= ?::integer)
              AND (?::boolean = false OR p.verified_at IS NOT NULL)
              AND (?::boolean = false OR p.face_photo_verified_at IS NOT NULL)
              AND (?::boolean = false OR p.age_verified_at IS NOT NULL)
              -- "Verified couples only": exactly the couple-verified badge for this viewer. Also runs
              -- on the linked-only forced-id path, which reaches this query with linkedOnly cleared.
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
              -- forced-id path too (only linkedOnly is cleared there).
              ${PartnerFilterSql.predicates(user = "u", profile = "p", settings = "ds", viewerCount = partnerViewers.size)}
              -- Already swiped (live decisions only); skipped on the shared cached window.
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
                   -- L-08 order key: whole-km coarse bucket (distance-independent when hidden, seeded by
                   -- the cell) and a pseudo-random tiebreak seeded per viewer and UTC day (S2-3), so the
                   -- same people are not on top for everyone forever, and stable within the day.
                   pynapli_order_bucket_m(c.show_distance, c.distance_meters, ?, v.order_seed, c.user_id) AS order_bucket,
                   pynapli_order_tiebreak(v.rotation_seed, c.user_id) AS order_tiebreak
            FROM candidates c
            CROSS JOIN viewer_location v
        ),
        numbered AS (
            SELECT r.*,
                   ROW_NUMBER() OVER (
                       ORDER BY r.rank_tier ASC, r.soft_score DESC, r.order_bucket ASC, r.order_tiebreak ASC, r.user_id ASC
                   ) AS natural_rank,
                   ROW_NUMBER() OVER (
                       PARTITION BY r.is_boosted
                       ORDER BY r.rank_tier ASC, r.soft_score DESC, r.order_bucket ASC, r.order_tiebreak ASC, r.user_id ASC
                   ) AS group_rank,
                   -- Lifted-liker candidates (unboosted likers): Pineapple Likes first, then natural order.
                   ROW_NUMBER() OVER (
                       PARTITION BY (NOT r.is_boosted AND r.liker_priority > 0)
                       ORDER BY r.liker_priority DESC, r.rank_tier ASC, r.soft_score DESC, r.order_bucket ASC, r.order_tiebreak ASC, r.user_id ASC
                   ) AS liker_rank
            FROM ranked r
        )
        -- The unboosted window in natural order, plus the best boosted candidates however far down they
        -- sit (MONETIZATION_SPEC "Boost") and the best likers (S2-3), for SwipeDeckPlacement to lay out.
        SELECT n.*
        FROM numbered n
        WHERE (NOT n.is_boosted AND n.group_rank <= ?)
           OR (n.is_boosted AND n.group_rank <= ?)
           OR (NOT n.is_boosted AND n.liker_priority > 0 AND n.liker_rank <= ?)
        ORDER BY n.natural_rank ASC
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        val styles = createArrayOf("text", filters.discoveryStyles.toTypedArray())
        val intents = createArrayOf("text", filters.intents.toTypedArray())
        val logisticsTags = createArrayOf("text", filters.logisticsTags.toTypedArray())
        val genders = createArrayOf("text", filters.genders.toTypedArray())
        val orientations = createArrayOf("text", filters.orientations.toTypedArray())
        val excludedIds = createArrayOf("uuid", excludedTargetUserIds.toTypedArray())
        // Bound in SQL order; the running index keeps added placeholders from shifting the rest.
        var index = 1
        statement.setString(index++, rotationSeed)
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
        // Liker lift.
        statement.setNullableUuid(index++, likerViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        // Exact cell-to-cell radius membership.
        statement.setDouble(index++, radiusMeters.toDouble())
        statement.setObject(index++, filters.minimumAge)
        statement.setObject(index++, filters.minimumAge)
        statement.setObject(index++, filters.maximumAge)
        statement.setObject(index++, filters.maximumAge)
        statement.setBoolean(index++, filters.verifiedOnly)
        statement.setBoolean(index++, filters.facePhotoVerifiedOnly)
        statement.setBoolean(index++, filters.ageVerifiedOnly)
        index = CoupleVerifiedFilterSql.bind(statement, this, index, filters.verifiedCouplesOnly, partnerViewers, hiddenFromViewerIds)
        statement.setArray(index++, styles)
        statement.setArray(index++, styles)
        statement.setArray(index++, intents)
        statement.setArray(index++, intents)
        index = LifestyleFilterSql.bind(statement, this, index, filters.lifestyleTags, filters.boundaryItems)
        statement.setArray(index++, logisticsTags)
        statement.setArray(index++, logisticsTags)
        statement.setArray(index++, genders)
        statement.setArray(index++, genders)
        statement.setArray(index++, orientations)
        statement.setArray(index++, orientations)
        statement.setBoolean(index++, filters.withPhotosOnly)
        statement.setBoolean(index++, filters.hasPrivateAlbumOnly)
        index = LinkedPartnerFilterSql.bind(statement, this, index, filters.linkedOnly, partnerViewers, hiddenFromViewerIds)
        index = PartnerFilterSql.bind(statement, this, index, filters, partnerViewers, hiddenFromViewerIds)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setNullableUuid(index++, userSpecificViewerId)
        statement.setBoolean(index++, excludedTargetUserIds.isNotEmpty())
        statement.setArray(index++, excludedIds)
        // Order key: radius (hidden placement span).
        statement.setInt(index++, radiusMeters)
        // The window, and how many boosted candidates beyond it to bring along.
        statement.setInt(index++, limit)
        statement.setInt(index++, boostedWindow)
        statement.setInt(index++, likerWindow)
        statement.executeDeckRankRows()
    }
}
