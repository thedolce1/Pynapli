package com.pynapli.server.tonight

import com.pynapli.server.db.withConnection
import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.discovery.LifestyleFilterSql
import com.pynapli.server.discovery.LinkedPartnerFilterSql
import com.pynapli.server.distance.CoarseLocation
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * JDBC reader for the Playing Tonight feed (PT-3). The candidate query mirrors the
 * Grid's discovery query: a `viewer_location` CTE (travel point overrides real GPS),
 * `ST_DWithin`/`ST_Distance` against `user_locations.geom`, the same owner
 * eligibility gates, and the same profile-photo LATERAL for thumbnails. It anchors
 * each row on the session OWNER participant and resolves the linked partner for
 * `mode='together'` via a second participant + profile-photo LATERAL.
 *
 * Per-viewer block/hidden filtering and zone/distance/online resolution happen in
 * [TonightFeedService] (same split the Grid uses). No location ever leaves here in
 * precise form (L-11): the owner's EFFECTIVE location (travel point when travelling) is
 * only ever read as a cell-to-cell distance from the viewer's cell and as a coarse zone
 * index on a [ZONE_DEGREES] grid derived from the owner's cell; radius membership is cell-to-cell too.
 */
class JdbcTonightFeedRepository(
    private val dataSource: DataSource,
) : TonightFeedRepository {
    override suspend fun feedNear(
        viewerUserId: UUID,
        radiusMeters: Int,
        intent: String?,
        limit: Int,
        now: Instant,
        filters: DiscoveryFilters,
        match: TonightFeedMatch,
    ): List<TonightFeedRow> =
        dataSource.withConnection { connection ->
            connection.prepareStatement(FEED_SQL).use { statement ->
                // The pre-filter is widened by how far a "Just my city" placement can sit from the
                // owner's own point; exact membership (by the placed point) runs after it.
                val paddedRadius = radiusMeters + CoarseLocation.CELL_PAD_METERS + CITY_PREFILTER_PAD_METERS
                var index = 1
                statement.setObject(index++, viewerUserId) // viewer_location CTE
                statement.setInt(index++, radiusMeters) // order bucket: hidden placement span
                statement.setTimestamp(index++, Timestamp.from(now)) // ts.expires_at > ?
                statement.setObject(index++, viewerUserId) // owner.id <> ?
                // RADIUS_WHERE_SQL, in order.
                statement.setDouble(index++, paddedRadius) // index pre-filter, home
                statement.setDouble(index++, paddedRadius) // index pre-filter, travel point
                statement.setDouble(index++, radiusMeters.toDouble()) // exact cell-to-cell radius
                index = bindFiltersAndMatch(statement, connection, index, viewerUserId, intent, filters, match)
                statement.setInt(index++, limit)
                statement.executeQuery().use { rs -> rs.toRows(now) }
            }
        }

    override suspend fun feedAtVenues(
        viewerUserId: UUID,
        venueIds: List<UUID>,
        limit: Int,
        now: Instant,
        match: TonightFeedMatch,
        presenceRadiusMeters: Double,
        locationFreshSince: Instant,
    ): List<TonightFeedRow> {
        if (venueIds.isEmpty()) return emptyList()
        return dataSource.withConnection { connection ->
            connection.prepareStatement(VENUE_SQL).use { statement ->
                var index = 1
                statement.setObject(index++, viewerUserId) // viewer_location CTE (distances are never mapped)
                statement.setInt(index++, VENUE_ORDER_SPAN_METERS) // order bucket span (order only)
                statement.setTimestamp(index++, Timestamp.from(now)) // ts.expires_at > ?
                statement.setObject(index++, viewerUserId) // owner.id <> ?
                // VENUE_WHERE_SQL, in order.
                statement.setArray(index++, connection.createArrayOf("uuid", venueIds.toTypedArray()))
                statement.setTimestamp(index++, Timestamp.from(now)) // ci.visible_from <= ?
                statement.setTimestamp(index++, Timestamp.from(now)) // ci.hard_expires_at > ?
                // Every participant is still there, by a fresh own cell.
                statement.setTimestamp(index++, Timestamp.from(locationFreshSince))
                statement.setDouble(index++, presenceRadiusMeters)
                index = bindFiltersAndMatch(statement, connection, index, viewerUserId, null, DiscoveryFilters(), match)
                statement.setInt(index++, limit)
                statement.executeQuery().use { rs -> rs.toRows(now) }
            }
        }
    }

    /** Intent, orientation, lifestyle and the T2 match: identical binds for the feed and venue modes. */
    private fun bindFiltersAndMatch(
        statement: java.sql.PreparedStatement,
        connection: java.sql.Connection,
        startIndex: Int,
        viewerUserId: UUID,
        intent: String?,
        filters: DiscoveryFilters,
        match: TonightFeedMatch,
    ): Int {
        var index = startIndex
        statement.setString(index++, intent) // intent filter sentinel
        statement.setString(index++, intent) // intent filter value
        val orientations = connection.createArrayOf("text", filters.orientations.toTypedArray())
        statement.setArray(index++, orientations)
        statement.setArray(index++, orientations)
        index = LifestyleFilterSql.bind(statement, connection, index, filters.lifestyleTags, filters.boundaryItems)
        // T2: verified only, then the looking-for match (MATCH_SQL, in order).
        statement.setBoolean(index++, match.viewer.viewerPhotoVerified)
        statement.setBoolean(index++, match.apply)
        statement.setArray(index++, connection.createArrayOf("text", match.viewer.viewerKinds.toTypedArray()))
        val ownLookingFor = connection.createArrayOf("text", match.viewer.ownLookingFor.toTypedArray())
        statement.setArray(index++, ownLookingFor)
        index =
            LinkedPartnerFilterSql.bindVisiblePartner(
                statement,
                connection,
                index,
                listOf(viewerUserId),
                match.hiddenFromViewerIds,
            )
        statement.setArray(index++, ownLookingFor)
        return index
    }

    private fun java.sql.ResultSet.toRows(now: Instant): List<TonightFeedRow> {
        val rs = this
        return buildList {
            while (rs.next()) {
                add(
                    TonightFeedRow(
                        sessionId = rs.getObject("session_id", UUID::class.java),
                        mode = rs.getString("mode"),
                        intent = rs.getString("intent"),
                        hostMode = rs.getString("host_mode"),
                        note = rs.getString("note"),
                        photoMediaAssetId = rs.getObject("photo_media_asset_id", UUID::class.java),
                        ownerUserId = rs.getObject("owner_user_id", UUID::class.java),
                        ownerDisplayName = rs.getString("owner_display_name"),
                        ownerShowDistance = rs.getBoolean("owner_show_distance"),
                        ownerDistanceMeters = rs.getDouble("owner_distance_meters"),
                        ownerThumbnailMediaAssetId =
                            rs.getObject("owner_thumbnail_media_asset_id", UUID::class.java),
                        ownerZoneX = rs.getInt("owner_zone_x"),
                        ownerZoneY = rs.getInt("owner_zone_y"),
                        partnerUserId = rs.getObject("partner_user_id", UUID::class.java),
                        partnerDisplayName = rs.getString("partner_display_name"),
                        partnerThumbnailMediaAssetId =
                            rs.getObject("partner_thumbnail_media_asset_id", UUID::class.java),
                        partnerAge = rs.getObject("partner_age") as? Int,
                        partnerGender = rs.getString("partner_gender"),
                        locationPrecision = rs.getString("location_precision"),
                        cityPoint = rs.cityPointOrNull(),
                        partnerHidesLocation = rs.getBoolean("partner_hides_location"),
                        startsLaterAt = rs.startsLaterAt(now),
                        checkInVenueId = rs.getObject("check_in_venue_id", UUID::class.java),
                    ),
                )
            }
        }
    }

    override suspend fun viewerMatchContext(
        viewerUserId: UUID,
        now: Instant,
    ): TonightViewerMatch =
        dataSource.withConnection { connection ->
            connection.prepareStatement(VIEWER_MATCH_SQL).use { statement ->
                statement.setTimestamp(1, Timestamp.from(now)) // own session expires_at > ?
                statement.setObject(2, viewerUserId) // me
                statement.executeQuery().use { rs ->
                    if (!rs.next()) {
                        TonightViewerMatch()
                    } else {
                        TonightViewerMatch(
                            viewerKinds = rs.tonightTextList("viewer_kinds"),
                            viewerPhotoVerified = rs.getBoolean("photo_verified"),
                            ownLookingFor = rs.tonightTextList("own_looking_for"),
                        )
                    }
                }
            }
        }

    /** T2: a scheduled session whose start is still ahead of [now] is a "Later" row; else null (live). */
    private fun java.sql.ResultSet.startsLaterAt(now: Instant): Instant? {
        if (getString("session_status") != TONIGHT_STATUS_SCHEDULED) return null
        val startsAt = getTimestamp("session_starts_at")?.toInstant() ?: return null
        return startsAt.takeIf { it.isAfter(now) }
    }

    /**
     * T1: where a `city`-precision session is placed, or null for a `zone` session. The directory city
     * nearest the owner's PUBLIC point when one is within [CITY_MATCH_DEGREES]; otherwise the coarse
     * [CITY_FALLBACK_CELL_DEGREES] cell of that point (the G3-F public-point rule for a trip pin).
     */
    private fun java.sql.ResultSet.cityPointOrNull(): TonightCityPoint? {
        if (getString("location_precision") != "city") return null
        val cityLatitude = getDouble("city_latitude").takeUnless { wasNull() }
        val cityLongitude = getDouble("city_longitude").takeUnless { wasNull() }
        if (cityLatitude != null && cityLongitude != null) {
            return TonightCityPoint(cityLatitude, cityLongitude, getString("city_name"))
        }
        val coarseLatitude = getDouble("coarse_latitude").takeUnless { wasNull() } ?: return null
        val coarseLongitude = getDouble("coarse_longitude").takeUnless { wasNull() } ?: return null
        return TonightCityPoint(coarseLatitude, coarseLongitude, null)
    }

    companion object {
        /** T1: a directory city within this many degrees (~50 km) places a city-precision session. */
        const val CITY_MATCH_DEGREES: Double = 0.5

        /** T1: failing that, the session sits at this coarse cell (~5 km) of the owner's public point. */
        const val CITY_FALLBACK_CELL_DEGREES: Double = 0.05

        /**
         * T1: the most a city placement can sit from the owner's own point (a [CITY_MATCH_DEGREES] box
         * is ~56 km north-south and less east-west), plus slack. Widens only the index pre-filter.
         */
        const val CITY_PREFILTER_PAD_METERS: Double = 80_000.0

        /**
         * Zone grid for the Tonight map: 0.02 degree (~2.2 km north-south), two location cells per
         * axis. Documentation only: the zone is computed in SQL by `pynapli_tonight_zone_x/_y` (V116)
         * from the owner's cell, as floor(cell hundredths / 2) on integers. A cell centre on a zone
         * edge (even hundredths) belongs to the zone east / north of that edge, negatives included.
         */
        const val ZONE_DEGREES: Double = 0.02

        // Profile-photo LATERAL identical to the Grid's hydration block (same album/
        // asset gates + ordering), parameterized on the candidate user id column.
        private fun profilePhotoLateral(ownerColumn: String): String =
            """
            SELECT mai.media_asset_id
            FROM media_albums ma
            JOIN media_album_items mai
              ON mai.album_id = ma.id
             AND mai.removed_at IS NULL
            JOIN media_assets m
              ON m.id = mai.media_asset_id
             AND m.owner_user_id = ma.owner_user_id
             AND m.deleted_at IS NULL
            WHERE ma.owner_user_id = $ownerColumn
              AND ma.kind = 'profile'
              AND ma.visibility_status = 'visible'
              AND ma.deleted_at IS NULL
              AND m.media_type = 'image'
              AND m.processing_status = 'ready'
              AND m.moderation_status = 'approved'
              AND m.intended_album_kind = 'profile'
            ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
            LIMIT 1
            """.trimIndent()

        /**
         * T2 verified-only and looking-for match, at the END of the feed WHERE (so binding stays
         * append-only and bubbles, grouped from the returned rows, can never say more than the list).
         * Placeholders, in order: viewer photo-verified; apply-match switch; viewer kinds; the viewer's
         * own looking-for; the owner-partner gate ([TonightKindSql.ownerKinds]: hidden-from array, then
         * six viewer ids); the viewer's own looking-for again. Declared before [SQL], which inlines it.
         */
        private val MATCH_SQL =
            """
            -- T2 "verified only": only a photo-verified viewer sees the session (row, bubble, count).
            AND (ts.verified_only = false OR ?::boolean)
            -- T2 "looking for" (default "Matches you"; showEveryone drops it): the session looks for
            -- anyone or for someone like the viewer, AND, when the viewer's own live or scheduled
            -- session looks for someone, the owner is one of those.
            AND (
                ?::boolean = false
                OR (
                    (cardinality(ts.looking_for) = 0 OR ts.looking_for && ?::text[])
                    AND (
                        cardinality(?::text[]) = 0
                        OR ${TonightKindSql.ownerKinds(session = "ts", user = "owner_user", profile = "owner_profile", settings = "owner_ds")}
                            && ?::text[]
                    )
                )
            )
            """.trimIndent()

        /**
         * T2: the viewer's own kinds (couple when they have an active linked partner, else their
         * gender's single kinds), photo verification, and their own live or scheduled session's
         * looking-for. Placeholders: now, then the viewer id.
         */
        private val VIEWER_MATCH_SQL =
            """
            SELECT CASE
                       WHEN EXISTS (
                           SELECT 1
                           FROM user_profile_links l
                           JOIN users lu
                             ON lu.id = CASE WHEN l.user_id = me.id THEN l.linked_user_id ELSE l.user_id END
                           WHERE (l.user_id = me.id OR l.linked_user_id = me.id)
                             AND l.status = 'active'
                             AND l.unlinked_at IS NULL
                             AND lu.status = 'active'
                             AND lu.deleted_at IS NULL
                       ) THEN ARRAY['couple']::text[]
                       ELSE ${TonightKindSql.singleKinds("vp")}
                   END AS viewer_kinds,
                   COALESCE(vp.face_photo_verified_at IS NOT NULL, false) AS photo_verified,
                   COALESCE(
                       (
                           SELECT s.looking_for
                           FROM tonight_sessions s
                           JOIN tonight_session_participants p ON p.session_id = s.id
                           WHERE p.user_id = me.id
                             AND s.status IN ('active', 'scheduled')
                             AND s.expires_at > ?
                           ORDER BY s.created_at DESC
                           LIMIT 1
                       ),
                       ARRAY[]::text[]
                   ) AS own_looking_for
            FROM (SELECT ?::uuid AS id) me
            LEFT JOIN profiles vp ON vp.user_id = me.id
            """.trimIndent()

        /** T4b: the roster/crowd query's order-bucket span; rows there carry no distance at all. */
        private const val VENUE_ORDER_SPAN_METERS = 1_000

        /**
         * T4b: a session whose owner's PUBLIC point is within this distance of an active venue is always
         * placed as "Just my city", whether or not anyone checks in (privacy review 2026-11-30), so the
         * placement near a club never marks a check-in.
         */
        const val VENUE_CITY_PLACEMENT_METERS: Double = 3_000.0

        /**
         * Whether the row is placed as "Just my city" (the `placement` lateral): its own precision, a
         * check-in row (check-in also writes `city` for the rest of the session), or an active venue
         * near the owner's public point. Used in the city-point lateral, both coarse-cell CASEs, the
         * placed CASE and the returned precision.
         */
        private const val CITY_PLACED = "placement.city_placed"

        /**
         * Inside the partner lateral: the partner's age and gender marks may show (GRID_IMPLEMENTATION_SPEC
         * "Partner marks"). No placeholders, so the feed's positional binds are unchanged; fails closed on
         * a missing settings row (NULL is not true).
         */
        private val PARTNER_MARKS_SHOWN =
            """
            (
                partner_user.status = 'active'
                AND partner_user.deleted_at IS NULL
                AND partner_profile.visibility_status = 'visible'
                AND partner_ds.incognito = false
                AND COALESCE(partner_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
                AND owner_ds.partner_visibility = 'public'
                AND EXISTS (
                    SELECT 1
                    FROM user_profile_links marks_upl
                    WHERE marks_upl.user_id = owner_user.id
                      AND marks_upl.linked_user_id = partner_user.id
                      AND marks_upl.status = 'active'
                      AND marks_upl.unlinked_at IS NULL
                )
            )
            """.trimIndent()

        /** The feed: within the viewer's radius. Placeholders: padded radius twice, exact radius. */
        private val RADIUS_WHERE_SQL =
            """
            -- Index-friendly padded pre-filter, then exact cell-to-cell membership of where the
            -- session is PLACED (a traveller is never matched by their home; a "Just my city"
            -- session only by its city point).
            AND (
                ST_DWithin(v.geom, owner_ul.geom, ?)
                OR (owner_travel.geom IS NOT NULL AND ST_DWithin(v.geom, owner_travel.geom, ?))
            )
            AND pynapli_coarse_distance_m(v.geom, placed.geom) <= ?
            """.trimIndent()

        /**
         * T4b roster: instead of the radius, a LIVE check-in at one of the venues, past its own
         * visibility delay and cap, on a live unpaused session whose owner is photo-verified, and every
         * participant still there ([TonightVenuePresenceSql.everyParticipantPresent]: a fresh own cell,
         * never a travel point, near the venue). Every other owner gate of the feed stays.
         * Placeholders: venue ids, now, now, fresh-since, presence radius.
         */
        private val VENUE_WHERE_SQL =
            """
            AND ci.venue_id = ANY(?::uuid[])
            AND ci.status = 'live'
            AND ci.visible_from <= ?
            AND ci.hard_expires_at > ?
            AND ts.status = 'active'
            AND ts.paused_at IS NULL
            AND owner_profile.face_photo_verified_at IS NOT NULL
            AND EXISTS (
                SELECT 1
                FROM tonight_venues tv
                WHERE tv.id = ci.venue_id
                  AND tv.status = 'active'
                  AND ${TonightVenuePresenceSql.everyParticipantPresent(checkIn = "ci", venue = "tv")}
            )
            """.trimIndent()

        private fun feedSql(venueMode: Boolean): String =
            """
            WITH viewer_location AS (
                -- Passport/travel mode: an active travel_locations row overrides the
                -- viewer's real GPS for discovery, snapped to the viewer's cell (as the Grid).
                SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom
                FROM user_locations ul
                LEFT JOIN travel_locations tl
                  ON tl.user_id = ul.user_id
                 AND tl.status = 'active'
                 AND tl.active_until IS NULL
                 AND pynapli_travel_held(tl.user_id)
                WHERE ul.user_id = ?
            )
            SELECT ts.id AS session_id,
                   ts.mode,
                   ts.intent,
                   ts.host_mode,
                   ts.note,
                   -- PLAYING_TONIGHT_SPEC: surface the optional session photo ONLY once it is
                   -- moderation-approved + processed. A pending/held/rejected/deleted photo is
                   -- nulled so the session "continues without photo" (Edge Cases) and no
                   -- unreviewed image is ever shown publicly.
                   (
                       SELECT m.id
                       FROM media_assets m
                       WHERE m.id = ts.photo_media_asset_id
                         AND m.deleted_at IS NULL
                         AND m.processing_status = 'ready'
                         AND m.moderation_status = 'approved'
                         -- Public surface: only a profile photo (pre-screened), never a private-album,
                         -- chat or verification asset the owner happens to own.
                         AND m.intended_album_kind = 'profile'
                   ) AS photo_media_asset_id,
                   owner_user.id AS owner_user_id,
                   COALESCE(NULLIF(owner_profile.display_name, ''), 'New member') AS owner_display_name,
                   owner_ds.show_distance AS owner_show_distance,
                   -- Distance, order and radius membership are measured from where the session is
                   -- PLACED: the owner's public point for a zone session, the city point for a "Just my
                   -- city" one (privacy review 2026-11-30), so a city row never measures the real cell.
                   pynapli_coarse_distance_m(v.geom, placed.geom) AS owner_distance_meters,
                   -- Zones come from the owner's CELL in integer arithmetic (V116), never the raw point.
                   pynapli_tonight_zone_x(COALESCE(owner_travel.geom, owner_ul.geom)) AS owner_zone_x,
                   pynapli_tonight_zone_y(COALESCE(owner_travel.geom, owner_ul.geom)) AS owner_zone_y,
                   -- A couple whose partner hides location orders like a hidden-distance owner: the
                   -- owner's distance would place the co-located partner.
                   pynapli_order_bucket_m(
                       owner_ds.show_distance AND NOT couple.partner_hides_location,
                       pynapli_coarse_distance_m(v.geom, placed.geom),
                       ?,
                       'tonight:' || ST_AsText(v.geom::geometry),
                       owner_user.id
                   ) AS order_bucket,
                   pynapli_order_tiebreak('tonight:' || ST_AsText(v.geom::geometry), owner_user.id) AS order_tiebreak,
                   owner_photo.media_asset_id AS owner_thumbnail_media_asset_id,
                   partner.partner_user_id,
                   partner.partner_display_name,
                   partner.partner_thumbnail_media_asset_id,
                   partner.partner_age,
                   partner.partner_gender,
                   couple.partner_hides_location,
                   -- T4b: a session near a venue or checked in is placed as "Just my city"; nothing else
                   -- about the venue.
                   CASE WHEN $CITY_PLACED THEN 'city' ELSE ts.location_precision END AS location_precision,
                   -- T4b: the venue id leaves only the roster/crowd mode (never mapped to any DTO).
                   ${if (venueMode) "ci.venue_id" else "NULL::uuid"} AS check_in_venue_id,
                   -- T2: a 'scheduled' row whose start is still ahead is a list-only "Later" row.
                   ts.status AS session_status,
                   COALESCE(ts.starts_at, ts.created_at) AS session_starts_at,
                   -- T1 "Just my city": the nearest directory city to the owner's PUBLIC point, else
                   -- that point's coarse 0.05-degree cell. Computed only for city-precision sessions.
                   city_point.city_latitude,
                   city_point.city_longitude,
                   city_point.city_name,
                   CASE WHEN $CITY_PLACED
                        THEN round(ST_Y(owner_point.g) / $CITY_FALLBACK_CELL_DEGREES) * $CITY_FALLBACK_CELL_DEGREES + 0.0
                   END AS coarse_latitude,
                   CASE WHEN $CITY_PLACED
                        THEN round(ST_X(owner_point.g) / $CITY_FALLBACK_CELL_DEGREES) * $CITY_FALLBACK_CELL_DEGREES + 0.0
                   END AS coarse_longitude
            FROM tonight_sessions ts
            CROSS JOIN viewer_location v
            JOIN tonight_session_participants owner_tsp
              ON owner_tsp.session_id = ts.id
             AND owner_tsp.role = 'owner'
            JOIN users owner_user ON owner_user.id = owner_tsp.user_id
            JOIN profiles owner_profile ON owner_profile.user_id = owner_user.id
            JOIN discovery_settings owner_ds ON owner_ds.user_id = owner_user.id
            JOIN user_locations owner_ul ON owner_ul.user_id = owner_user.id
            LEFT JOIN travel_locations owner_travel
              ON owner_travel.user_id = owner_user.id
             AND owner_travel.status = 'active'
             AND owner_travel.active_until IS NULL
             AND pynapli_travel_held(owner_travel.user_id)
            LEFT JOIN account_risk_states owner_risk ON owner_risk.user_id = owner_user.id
            -- T4b: the session's venue check-in, if any (at most one: session_id is its key). Before the
            -- city-point lateral, whose condition reads it.
            LEFT JOIN tonight_venue_check_ins ci ON ci.session_id = ts.id
            -- The owner's PUBLIC effective point (travel public point, else the public cell): the only
            -- point any Tonight placement is derived from.
            CROSS JOIN LATERAL (
                SELECT COALESCE(owner_travel.geom, owner_ul.geom)::geometry AS g
            ) owner_point
            -- T4b: "Just my city" by choice, by a check-in, or because the owner's public point (the same
            -- one as above, as geography, so the partial GiST index on active venues serves it) is
            -- within $VENUE_CITY_PLACEMENT_METERS m of an active venue, check-in or not.
            CROSS JOIN LATERAL (
                SELECT (
                    ts.location_precision = 'city'
                    OR ci.session_id IS NOT NULL
                    OR EXISTS (
                        SELECT 1
                        FROM tonight_venues tv
                        WHERE tv.status = 'active'
                          AND ST_DWithin(tv.geom, COALESCE(owner_travel.geom, owner_ul.geom), $VENUE_CITY_PLACEMENT_METERS)
                    )
                ) AS city_placed
            ) placement
            LEFT JOIN LATERAL (
                SELECT tp.latitude AS city_latitude,
                       tp.longitude AS city_longitude,
                       tp.name AS city_name
                FROM travel_places tp
                WHERE tp.kind = 'city'
                  AND tp.latitude BETWEEN ST_Y(owner_point.g) - $CITY_MATCH_DEGREES AND ST_Y(owner_point.g) + $CITY_MATCH_DEGREES
                  AND tp.longitude BETWEEN ST_X(owner_point.g) - $CITY_MATCH_DEGREES AND ST_X(owner_point.g) + $CITY_MATCH_DEGREES
                ORDER BY (tp.latitude - ST_Y(owner_point.g)) * (tp.latitude - ST_Y(owner_point.g))
                       + ((tp.longitude - ST_X(owner_point.g)) * cos(radians(ST_Y(owner_point.g))))
                       * ((tp.longitude - ST_X(owner_point.g)) * cos(radians(ST_Y(owner_point.g)))),
                         tp.name ASC
                LIMIT 1
            ) city_point ON $CITY_PLACED
            -- Where the session is placed: the city point's cell for "Just my city", else the owner's
            -- public effective point. Everything others observe about the row is measured from it.
            CROSS JOIN LATERAL (
                SELECT CASE
                           WHEN $CITY_PLACED THEN pynapli_location_cell(
                               ST_SetSRID(
                                   ST_MakePoint(
                                       COALESCE(
                                           city_point.city_longitude,
                                           round(ST_X(owner_point.g) / $CITY_FALLBACK_CELL_DEGREES) * $CITY_FALLBACK_CELL_DEGREES + 0.0
                                       ),
                                       COALESCE(
                                           city_point.city_latitude,
                                           round(ST_Y(owner_point.g) / $CITY_FALLBACK_CELL_DEGREES) * $CITY_FALLBACK_CELL_DEGREES + 0.0
                                       )
                                   ),
                                   4326
                               )::geography
                           )
                           ELSE COALESCE(owner_travel.geom, owner_ul.geom)
                       END AS geom
            ) placed
            LEFT JOIN LATERAL (
                ${profilePhotoLateral("owner_user.id")}
            ) owner_photo ON true
            LEFT JOIN LATERAL (
                -- Partner is only relevant for together sessions; resolve the other
                -- participant (role='partner') + their display name + photo. The
                -- partner may be blocked/hidden by the viewer — that is nulled out in
                -- the service, not filtered here (the session row still shows).
                SELECT partner_user.id AS partner_user_id,
                       COALESCE(NULLIF(partner_profile.display_name, ''), 'New member') AS partner_display_name,
                       partner_photo.media_asset_id AS partner_thumbnail_media_asset_id,
                       -- T1: a together session is list-only when EITHER partner hides distance or is
                       -- incognito (no settings row counts as hiding: fail closed).
                       COALESCE((NOT partner_ds.show_distance) OR partner_ds.incognito, true) AS partner_hides_location,
                       -- The partner's own declared age and gender for the mini's marks (as on the Grid),
                       -- only where the Grid itself would show this partner on the owner's card to
                       -- anyone: the owner's active linked partner, profile visible, not incognito,
                       -- not quarantined, and the owner shows their partner publicly. Verified-only and
                       -- matches-only owners show no marks here (that viewer check needs binds this
                       -- query does not carry). Blocks, hides and contact blocks drop the whole mini in
                       -- TonightRowVisibility.
                       CASE WHEN $PARTNER_MARKS_SHOWN THEN partner_profile.display_age END AS partner_age,
                       CASE WHEN $PARTNER_MARKS_SHOWN THEN partner_profile.gender END AS partner_gender
                FROM tonight_session_participants partner_tsp
                JOIN users partner_user ON partner_user.id = partner_tsp.user_id
                JOIN profiles partner_profile ON partner_profile.user_id = partner_user.id
                LEFT JOIN discovery_settings partner_ds ON partner_ds.user_id = partner_user.id
                LEFT JOIN account_risk_states partner_risk ON partner_risk.user_id = partner_user.id
                LEFT JOIN LATERAL (
                    ${profilePhotoLateral("partner_user.id")}
                ) partner_photo ON true
                WHERE partner_tsp.session_id = ts.id
                  AND partner_tsp.role = 'partner'
                  -- A suspended, banned or deleted partner is never shown on someone's session.
                  AND partner_user.status = 'active'
                  AND partner_user.deleted_at IS NULL
                ORDER BY partner_user.id ASC
                LIMIT 1
            ) partner ON ts.mode = 'together'
            -- T1: a together session whose partner hides distance, is incognito, or could not be
            -- resolved at all (no partner row: fail closed) is list-only with no distance.
            CROSS JOIN LATERAL (
                SELECT CASE
                           WHEN ts.mode = 'together' THEN COALESCE(partner.partner_hides_location, true)
                           ELSE false
                       END AS partner_hides_location
            ) couple
            -- Live sessions, plus T2 sessions planned for later tonight (listed as "Later" rows, and
            -- live from their start even before the worker flips them).
            WHERE (
                (ts.status = 'active' AND ts.paused_at IS NULL)
                OR ts.status = 'scheduled'
            )
              AND ts.expires_at > ?
              AND ts.map_visible = true
              AND owner_user.id <> ?
              AND owner_user.status = 'active'
              AND owner_user.deleted_at IS NULL
              AND owner_profile.visibility_status = 'visible'
              AND owner_ds.grid_visible = true
              AND owner_ds.incognito = false
              AND COALESCE(owner_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- Same travel opt-out the Grid honours.
              AND (owner_travel.id IS NULL OR owner_ds.visible_while_traveling = true)
              ${if (venueMode) VENUE_WHERE_SQL else RADIUS_WHERE_SQL}
              AND (?::text IS NULL OR ts.intent = ?::text)
              -- The session OWNER's own orientation, lifestyle and boundaries (same predicates as
              -- Grid and Swipe); a linked partner's values never stand in for the owner's.
              AND (cardinality(?::text[]) = 0 OR owner_profile.orientation = ANY(?::text[]))
              ${LifestyleFilterSql.predicates("owner_profile")}
              $MATCH_SQL
            -- L-08 ordering: coarse km bucket (distance-independent for owners who hide it),
            -- then a stable pseudo-random tiebreak; never exact distance. T2: live rows first, so
            -- "Later" rows never push live rows (and the bubbles built from them) past the LIMIT.
            -- (A due row the worker hasn't flipped yet sorts with the Later rows for at most one tick.)
            ORDER BY (ts.status = 'scheduled') ASC, order_bucket ASC, order_tiebreak ASC, ts.id ASC
            LIMIT ?
            """.trimIndent()

        // After every fragment above (companion vals initialise in order).
        private val FEED_SQL = feedSql(venueMode = false)
        private val VENUE_SQL = feedSql(venueMode = true)
    }
}
