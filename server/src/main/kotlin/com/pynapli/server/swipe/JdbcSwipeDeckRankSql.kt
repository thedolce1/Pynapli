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
 *  - order (S2-3, coarsened in the S2-3 review, B1) is the relaxation rung, the rank tier (0 boosted,
 *    1 active with an approved public photo, 2 dormant 30+ days or photo-less: the Grid's
 *    GridActivitySql rule), the soft score, then the PUBLIC distance band (exactly the band the card's
 *    distance label shows; for someone who hides distance, the band of a keyed pseudo-random bucket),
 *    then a keyed tiebreak per viewer and UTC day ([rotationSeed], SwipeDeckRotation), then the id. So
 *    within one visible group (rung, tier, score, band) the order carries no information.
 *
 * Every sort key is a function of the viewer, the rotation day and that one candidate only. Likes do
 * not touch the order at all (S2-3 review, founder decision 2026-12-02): a member who liked the viewer
 * is placed exactly as if they had not, so the deck can never tell a Free member who liked them (Likes
 * You is a paid list). The one exception is disclosed by its sender (S2-3b, SwipeDeckPineapple): a live
 * Pineapple Like comes back as `pineapple_liked_at` and its note, never as a sort key, and the page
 * layout puts that card first with a visible badge.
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
 * Returns, in natural order: the first max([orderWindow], [limit]) unboosted rows (the first [limit] of
 * them are the page window, the rest the session's stored natural order), up to [boostedWindow]
 * boosted rows and, with [pineappleLikes], every strict (rung 0) candidate holding a live Pineapple Like
 * on the viewer (the newest [SwipeDeckPineapple.LOOKUP_LIMIT] among rung-0 candidates) with
 * `pineapple_liked_at` and its note.
 * SwipeDeckPlacement lays out the page (Pineapple front, then boost slots). The Pineapple columns are
 * never a sort key: the natural order is the same with or without them.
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
    // S2-3 review S3: how many unboosted rows of natural order to return (the stored list); >= limit.
    orderWindow: Int = limit,
    // S2-3 review S2: the relaxation rungs (empty = the strict pass only).
    relaxation: List<SwipeRelaxationStep> = emptyList(),
    // S2-3b: look up live Pineapple Likes on the viewer from the candidates (false on a Psync deck).
    pineappleLikes: Boolean = false,
    // S2-4a mutual match: "Who can like me" (always) and "Matches you" (unless Everyone). Required, so no
    // caller can rank without it. Never relaxed: the same in every rung.
    mutual: SwipeMutualMatch,
    // S2-4a "Who can like me": ids the reversed partner gate treats as hidden from the viewer's partner.
    // Always empty by design (contact blocks are never read for this gate; see SwipeDeckQueryAction).
    likerPartnerHidesFrom: Set<UUID>,
): List<DeckRankRow> {
    val widestFilters = relaxation.lastOrNull()?.filters ?: filters
    val widestRadius = (relaxation.map { it.radiusMeters } + radiusMeters).max()
    val paddedRadius = widestRadius + CoarseLocation.PREFILTER_PAD_METERS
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
                   ?::text AS rotation_seed
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            CROSS JOIN LATERAL (SELECT pynapli_location_cell(${viewerCenterGeomSql(browseCenter)}) AS geom) cell
            WHERE ul.user_id = ?
        ),
        -- S2-5: the viewer's live decisions, read ONCE (one scan of idx_swipe_actions_actor_active_recent)
        -- and anti-joined below, instead of a correlated probe per candidate. Empty for a null viewer.
        viewer_swiped AS MATERIALIZED (
            ${SwipeDeckViewerSql.liveDecisionTargets()}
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
                   p.verified_at IS NOT NULL AS verified,
                   ds.show_distance,
                   -- Cell-to-cell distance from the target's EFFECTIVE location: never a raw GPS
                   -- distance, never a traveller's home.
                   coarse.distance_meters,
                   coarse.membership_meters,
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
                   -- exactly the couple badge, CoupleVerifiedFilterSql: since RT-5 D1 the joint couple
                   -- selfie, which no longer implies the individual badge).
                   (CASE WHEN ?::boolean AND p.verified_at IS NOT NULL THEN 1 ELSE 0 END)
                   + (CASE WHEN ?::boolean AND (TRUE ${CoupleVerifiedFilterSql.predicate(user = "u", settings = "ds", viewerCount = partnerViewers.size)}) THEN 1 ELSE 0 END) AS soft_score,
                   -- S2-3 tier 2 (GridActivitySql.demoted): dormant 30+ days or no approved public photo.
                   ${GridActivitySql.demotedJoined(user = "u", lastActive = "tier_ula", photoOwner = "tier_photo")} AS demoted${levels.strictColumnsSql(partnerViewers.size)}
            ${deckCandidateJoinsSql()}
            WHERE (?::uuid IS NULL OR u.id <> ?::uuid)
              -- Everything a target needs to be dealt that does not depend on who is looking (S2-5: shared
              -- verbatim with the viewer-free candidate pool, JdbcSwipeCandidatePoolSql).
              AND ${deckCandidateEligibilitySql()}
              -- Below, the viewer-specific rules (never in the shared pool: a filter carrying one bypasses
              -- it, isSwipePoolEligible).
              -- "Verified couples only": exactly the couple-verified badge for this viewer. Also runs
              -- on the linked-only forced-id path, which reaches this query with linkedOnly cleared.
              -- Never relaxed.
              ${CoupleVerifiedFilterSql.predicate(user = "u", settings = "ds", viewerCount = partnerViewers.size)}
              -- "Linked" (linkedOnly): exactly whether the card shows this viewer a partner mini
              -- (LinkedPartnerFilterSql), the same rule as the Grid's.
              ${LinkedPartnerFilterSql.predicate(user = "u", settings = "ds", viewerCount = partnerViewers.size)}
              -- Partner filters + "No single men" (PartnerFilterSql): the same partner gate as Linked,
              -- for every viewer (both session partners on a Psync deck). Kept on the linked-only
              -- forced-id path too (only linkedOnly is cleared there). Never relaxed.
              ${PartnerFilterSql.predicates(user = "u", profile = "p", settings = "ds", viewerCount = partnerViewers.size)}
              -- S2-4a "Matches you", the viewer's side, exact for these viewers: a target counts as a couple
              -- only when their partner is shown (the partner-mini gate). Never relaxed.
              ${SwipeMutualMatchSql.exactViewerSideSql(viewerCount = partnerViewers.size)}
              -- S2-4a "Who can like me", exact for this viewer as the liker: a linked viewer counts as a
              -- couple toward a target only when their partner is shown to that target. Never relaxed.
              ${SwipeMutualMatchSql.exactLikesFromSql()}
              -- Already swiped (live decisions, pass recycling: SwipeDeckViewerSql), as one anti-join.
              AND NOT ${SwipeDeckViewerSql.stillSwiped("u.id")}
              AND (
                  ?::boolean = false
                  OR u.id <> ALL(?::uuid[])
              )
        ),
        -- S2-3b (Tinder's Super Like model): live Pineapple Likes ON the viewer FROM these candidates, so
        -- the page can deal them first with a visible badge and note. The sender chose to be seen, so
        -- nothing hidden is revealed. Ordinary likes are never read here. Joined to the candidates, so a
        -- Pineapple Like never brings in anyone the rank would not deal. Live exactly as for a match
        -- (targetHasActivePositiveSwipe): not rewound, and one sent in Travel mode only while that trip is
        -- active or within 24 h after it ended. Only candidates on the viewer's own filters and radius
        -- (rung 0), so the bound counts only cards that can be Pineapple cards. Newest first, bounded.
        -- Off (a bound FALSE) on a Psync deck. Served by idx_swipe_actions_target_pineapple_likes (V147:
        -- the viewer's live Pineapple Likes, newest first, the sender in the index).
        pineapple_likes AS (
            SELECT pk.actor_user_id AS user_id,
                   pk.created_at AS pineapple_liked_at,
                   pk.note_text AS pineapple_note
            FROM swipe_actions pk
            JOIN candidates pk_c ON pk_c.user_id = pk.actor_user_id
            LEFT JOIN travel_locations pk_tl ON pk_tl.id = pk.travel_location_id
            WHERE ${SwipeDeckViewerSql.livePineappleOnViewer()}
              -- Rung 0 only (the same expression as relax_level below; no binds).
              AND ${levels.relaxLevelSql("pk_c")} = 0
            ORDER BY pk.created_at DESC, pk.actor_user_id ASC
            LIMIT ?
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
            -- S2-3b: the Pineapple Like rides along on the viewer's own filters only (rung 0): a card the
            -- ladder relaxed in is never a Pineapple card. Not a sort key: the order below ignores it.
            SELECT r.*,
                   pynapli_public_distance_m(r.order_bucket::double precision) AS order_band,
                   CASE WHEN r.relax_level = 0 THEN pl.pineapple_liked_at END AS pineapple_liked_at,
                   CASE WHEN r.relax_level = 0 THEN pl.pineapple_note END AS pineapple_note
            FROM ranked r
            LEFT JOIN pineapple_likes pl ON pl.user_id = r.user_id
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
        )
        -- The unboosted natural order (page window, then the stored list), plus the best boosted
        -- candidates however far down they sit (MONETIZATION_SPEC "Boost"), plus every Pineapple card
        -- (S2-3b, bounded by pineapple_likes), for SwipeDeckPlacement.
        SELECT n.*
        FROM numbered n
        WHERE (NOT n.is_boosted AND n.group_rank <= ?)
           OR (n.is_boosted AND n.group_rank <= ?)
           OR n.pineapple_liked_at IS NOT NULL
        ORDER BY n.natural_rank ASC
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        val excludedIds = createArrayOf("uuid", excludedTargetUserIds.toTypedArray())
        // Bound in SQL order; the running index keeps added placeholders from shifting the rest.
        var index = 1
        // viewer_location: hidden-bucket seed, rotation seed, viewer.
        statement.setString(index++, hiddenBucketSeed)
        statement.setString(index++, rotationSeed)
        statement.setObject(index++, viewerUserId)
        // viewer_swiped (S2-5): whose live decisions exclude (none for a null viewer).
        statement.setNullableUuid(index++, userSpecificViewerId)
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
        // The viewer-free eligibility (the widest rung's filters and radius).
        index = bindDeckCandidateEligibility(statement, this, index, widestFilters, widestRadius, mutual)
        // Never relaxed: the same in every rung.
        index = CoupleVerifiedFilterSql.bind(statement, this, index, widestFilters.verifiedCouplesOnly, partnerViewers, hiddenFromViewerIds)
        index = LinkedPartnerFilterSql.bind(statement, this, index, widestFilters.linkedOnly, partnerViewers, hiddenFromViewerIds)
        index = PartnerFilterSql.bind(statement, this, index, widestFilters, partnerViewers, hiddenFromViewerIds)
        index = SwipeMutualMatchSql.bindExactViewerSide(statement, this, index, mutual, partnerViewers, hiddenFromViewerIds)
        index = SwipeMutualMatchSql.bindExactLikesFrom(statement, this, index, mutual, viewerUserId, likerPartnerHidesFrom)
        statement.setBoolean(index++, excludedTargetUserIds.isNotEmpty())
        statement.setArray(index++, excludedIds)
        // pineapple_likes (S2-3b): on or off, the viewer (the Pineapple Likes' target), the bound.
        statement.setBoolean(index++, pineappleLikes)
        statement.setObject(index++, viewerUserId)
        statement.setInt(index++, SwipeDeckPineapple.LOOKUP_LIMIT)
        // ranked: the hidden placement span (the viewer's own radius).
        statement.setInt(index++, radiusMeters)
        // WHERE: the natural-order window, the boosted window.
        statement.setInt(index++, maxOf(orderWindow, limit))
        statement.setInt(index++, boostedWindow)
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
internal class RelaxLevels(
    private val strictFilters: DiscoveryFilters,
    private val strictRadius: Int,
    relaxation: List<SwipeRelaxationStep>,
    // S2-5: false for the viewer-free candidate pool, which never serves a "Linked" filter
    // (isSwipePoolEligible), so the strict verified column there has no partner gate and no viewer binds.
    private val partnerGate: Boolean = true,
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
                       ${if (partnerGate) LinkedPartnerFilterSql.predicate(user = "u", settings = "ds", viewerCount = viewerCount) else ""}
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
        if (partnerGate) {
            index = LinkedPartnerFilterSql.bind(statement, connection, index, f.linkedOnly, partnerViewers, hiddenFromViewerIds)
        }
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
                if (radius < widestRadius) conditions += "$c.membership_meters <= $radius"
                if (looking(f) != looking(widestFilters)) conditions += "$c.strict_looking"
                if (lifestyle(f) != lifestyle(widestFilters)) conditions += "$c.strict_lifestyle"
                if (verifiedAndWho(f) != verifiedAndWho(widestFilters)) conditions += "$c.strict_verified"
                val condition = if (conditions.isEmpty()) "TRUE" else conditions.joinToString(" AND ")
                "WHEN $condition THEN $level"
            }
        return "(CASE ${branches.joinToString(" ")} ELSE ${levels.size - 1} END)"
    }
}

/** SEC-5 review #7: the deck's radius membership over the `coarse_cell` distance ([deckCandidateJoinsSql]). */
private val DECK_MEMBERSHIP_METERS_SQL: String =
    CoarseLocation.membershipFromDistanceSql(
        showDistance = "ds.show_distance",
        viewer = "v.geom",
        target = "COALESCE(target_travel.geom, ul.geom)",
        distance = "coarse_cell.distance_meters",
    )

/**
 * FROM and JOINs of a deck candidate row (S2-5: shared by [queryDeckRank] and the viewer-free candidate
 * pool, JdbcSwipeCandidatePoolSql). Needs `viewer_location v` (a `geom` column), `candidate_ids` and
 * `tier_photo_owners` CTEs. Aliases: `u` users, `p` profiles, `ds` discovery_settings, `ars`
 * account_risk_states, `target_travel` the candidate's active trip, `tier_photo` / `tier_ula` the tier
 * joins, `coarse.distance_meters` the cell-to-cell distance from the candidate's EFFECTIVE location. No binds.
 */
internal fun deckCandidateJoinsSql(): String =
    """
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
     AND pynapli_travel_held(target_travel.user_id)
    LEFT JOIN tier_photo_owners tier_photo ON tier_photo.user_id = u.id
    LEFT JOIN user_last_active tier_ula ON tier_ula.user_id = u.id
    CROSS JOIN LATERAL (
        SELECT pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) AS distance_meters
        OFFSET 0
    ) coarse_cell
    -- SEC-5 (#31): radius membership; a member hiding distance is judged from their coarse block. Built on the
    -- distance above (review #7), so the spheroid distance runs once per candidate, twice only when hidden.
    CROSS JOIN LATERAL (
        SELECT coarse_cell.distance_meters,
               $DECK_MEMBERSHIP_METERS_SQL AS membership_meters
        OFFSET 0
    ) coarse
    """.trimIndent()

/**
 * The deck's VIEWER-FREE eligibility over [deckCandidateJoinsSql]'s aliases (S2-5): status, visibility,
 * moderation, radius membership and every filter that reads only the candidate. Nothing here depends on
 * who is looking, so the uncached rank and the shared candidate pool apply exactly the same text. Starts
 * without a leading AND. Bind with [bindDeckCandidateEligibility].
 */
internal fun deckCandidateEligibilitySql(): String =
    """
    u.status = 'active'
    AND u.deleted_at IS NULL
    AND p.visibility_status = 'visible'
    AND ds.swipe_visible = true
    AND ds.incognito = false
    -- PROFILE_SETTINGS_SPEC "Visible while traveling".
    AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
    AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
    -- Radius membership (L-09): the effective location's cell within the (widest) radius step (SEC-5:
    -- the coarse block for a member hiding distance).
    AND coarse.membership_meters <= ?
    -- Below, the soft filters are the WIDEST rung's (the viewer's own on a strict pass);
    -- relax_level (ranked) says which rung each candidate first passes.
    AND (?::integer IS NULL OR p.display_age >= ?::integer)
    AND (?::integer IS NULL OR p.display_age <= ?::integer)
    AND (?::boolean = false OR p.verified_at IS NOT NULL)
    AND (?::boolean = false OR p.face_photo_verified_at IS NOT NULL)
    AND (?::boolean = false OR p.age_verified_at IS NOT NULL)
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
    -- S2-4a mutual match, the part that reads only the candidate and the viewer's kinds, liker kinds,
    -- liker-linked switch and looking-for (all in the S2-5 pool key): never relaxed. Supersets where a
    -- partner gate decides; exact per viewer in the rank (exactViewerSideSql, exactLikesFromSql).
    ${SwipeMutualMatchSql.eligibilitySql()}
    """.trimIndent()

/**
 * Binds [deckCandidateEligibilitySql] for [filters] (the widest rung's), [radiusMeters] and the S2-4a
 * [mutual] match; returns the next index.
 */
internal fun bindDeckCandidateEligibility(
    statement: java.sql.PreparedStatement,
    connection: Connection,
    startIndex: Int,
    filters: DiscoveryFilters,
    radiusMeters: Int,
    // S2-4a: the viewer's kinds, liker kinds / linked and looking-for (SwipeMutualMatchSql.eligibilitySql).
    mutual: SwipeMutualMatch,
): Int {
    val styles = connection.createArrayOf("text", filters.discoveryStyles.toTypedArray())
    val intents = connection.createArrayOf("text", filters.intents.toTypedArray())
    val logisticsTags = connection.createArrayOf("text", filters.logisticsTags.toTypedArray())
    val genders = connection.createArrayOf("text", filters.genders.toTypedArray())
    val orientations = connection.createArrayOf("text", filters.orientations.toTypedArray())
    var index = startIndex
    statement.setDouble(index++, radiusMeters.toDouble())
    statement.setObject(index++, filters.minimumAge)
    statement.setObject(index++, filters.minimumAge)
    statement.setObject(index++, filters.maximumAge)
    statement.setObject(index++, filters.maximumAge)
    statement.setBoolean(index++, filters.verifiedOnly)
    statement.setBoolean(index++, filters.facePhotoVerifiedOnly)
    statement.setBoolean(index++, filters.ageVerifiedOnly)
    statement.setArray(index++, styles)
    statement.setArray(index++, styles)
    statement.setArray(index++, intents)
    statement.setArray(index++, intents)
    index = LifestyleFilterSql.bind(statement, connection, index, filters.lifestyleTags, filters.boundaryItems)
    statement.setArray(index++, logisticsTags)
    statement.setArray(index++, logisticsTags)
    statement.setArray(index++, genders)
    statement.setArray(index++, genders)
    statement.setArray(index++, orientations)
    statement.setArray(index++, orientations)
    statement.setBoolean(index++, filters.withPhotosOnly)
    statement.setBoolean(index++, filters.hasPrivateAlbumOnly)
    index = SwipeMutualMatchSql.bindEligibility(statement, connection, index, mutual)
    return index
}

/** Per-viewer SQL fragments shared by the uncached rank and the shared-pool order (S2-5). */
internal object SwipeDeckViewerSql {
    /**
     * The viewer's live decisions (not rewound): `target_user_id`, `actor_user_id` and `recyclable` (a
     * solo pass past 30 days, SwipePassRecycling.recyclableRow). One bind: the viewer (null = none).
     * Reads the partial index idx_swipe_actions_actor_active_recent (actor, rewound_at IS NULL) once per
     * request, with no probes: whether a recyclable pass still excludes is decided by [stillSwiped] only
     * for the decisions that meet a candidate (S2-5 review: a heavy swiper's thousands of old passes
     * would otherwise pay three probes each on every page).
     */
    fun liveDecisionTargets(): String =
        """
        SELECT sa.target_user_id, sa.actor_user_id, ${SwipePassRecycling.recyclableRow("sa")} AS recyclable
        FROM swipe_actions sa
        WHERE sa.actor_user_id = ?::uuid
          AND sa.rewound_at IS NULL
        """.trimIndent()

    /**
     * `EXISTS` a live decision in `viewer_swiped` ([liveDecisionTargets]) on [candidateId] that still
     * excludes it: exactly SwipePassRecycling.stillExcludes. The pair probes name [candidateId] (the
     * outer row), so they run as a join filter on matched decisions only, never across the history.
     */
    fun stillSwiped(candidateId: String): String =
        """
        EXISTS (
            SELECT 1 FROM viewer_swiped vs
            WHERE vs.target_user_id = $candidateId
              AND (NOT vs.recyclable OR ${SwipePassRecycling.pairNeverRecycles("vs.actor_user_id", candidateId, "vsr")})
        )
        """.trimIndent()

    /**
     * WHERE body for a live Pineapple Like ON the viewer over `swipe_actions pk` LEFT JOIN
     * `travel_locations pk_tl ON pk_tl.id = pk.travel_location_id` (S2-3b): on/off, then the viewer. Live
     * exactly as for a match: not rewound, and one sent in Travel mode only while that trip is active or
     * within 24 h after it ended.
     */
    fun livePineappleOnViewer(): String =
        """
        ?::boolean
          AND pk.target_user_id = ?
          AND pk.action = 'pineapple_like'
          AND pk.rewound_at IS NULL
          AND (
              pk.travel_location_id IS NULL
              OR pk_tl.active_until IS NULL
              OR pk_tl.active_until > now() - INTERVAL '24 hours'
          )
        """.trimIndent()
}
