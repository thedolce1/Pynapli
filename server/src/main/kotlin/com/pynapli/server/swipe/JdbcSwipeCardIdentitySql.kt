package com.pynapli.server.swipe

import com.pynapli.server.grid.GridActivitySql
import com.pynapli.server.grid.announcedTripSoonSql
import com.pynapli.server.location.viewerCenterGeomSql
import com.pynapli.server.tonight.TonightBadgeSql
import com.pynapli.shared.profile.ProfileTaxonomies
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * S2-4b: who a dealt person is and why they fit, for the Swipe card. Per viewer, so it is hydrated
 * for the page only, never part of the shared candidate pool (S2-5) or the stored natural order. The
 * deck, Psync decks and the rewind path all fill cards from this one query.
 */
internal data class SwipeCardIdentity(
    /** One of [ProfileTaxonomies.genderKeys], else null (unset or legacy): as public as on the peek. */
    val gender: String? = null,
    /** The Grid's Fresh rule (GridActivitySql.fresh, plan G4). */
    val fresh: Boolean = false,
    /** The Grid tile's moon badge for this viewer (TonightBadgeSql); on Psync, for both partners. */
    val tonightActive: Boolean = false,
    /** The soonest announced trip into the viewer's own area (the Grid's Visiting soon rule); none on Psync. */
    val visitingFrom: LocalDate? = null,
    val visitingUntil: LocalDate? = null,
    /** What the profile peek shows of their tags (never boundaries); empty in a Psync snapshot (each deck read fills them, P-4). */
    val lifestyleTags: List<String> = emptyList(),
    val experienceLevel: String? = null,
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
)

/**
 * The identity of [userIds] as [viewerUserId] sees them. [coViewerUserId] is a Psync deck's other
 * partner: the card is one snapshot both partners see, so the Tonight pill needs a verified-only
 * session to be visible to BOTH (the stricter view), and neither tags (In common is per viewer) nor
 * visiting dates (the trip rule reads one viewer's area) are sent.
 *
 * Visiting dates follow the Grid's Visiting soon rank: an announced planned trip
 * ([announcedTripSoonSql]) whose destination is within [SWIPE_VISITING_SOON_RADIUS_METERS] of the
 * viewer's own cell (their Travel point when travelling, never a browsed city: Visiting soon is never
 * browsed), from someone the Grid would list there (Grid-visible, not incognito, visible while
 * travelling when travelling). A fixed radius, so the deck and a rewind agree.
 *
 * The tags are the stored profile columns, exactly what `GET /v1/profiles/{id}` returns this viewer:
 * the lifestyle age gate is on write (ProfileService.updateProfile: only an age-verified member can
 * save lifestyle terms or an experience level), and the peek has no read-side gate, so neither does
 * this. Callers only ask about people the deck already deals this viewer (blocks, hides, contact
 * blocks, incognito and visibility are deck exclusions).
 */
internal fun Connection.hydrateSwipeCardIdentity(
    viewerUserId: UUID,
    userIds: List<UUID>,
    coViewerUserId: UUID? = null,
): Map<UUID, SwipeCardIdentity> {
    if (userIds.isEmpty()) return emptyMap()
    val tonightViewerVerified =
        if (coViewerUserId == null) {
            TonightBadgeSql.viewerFacePhotoVerified("stn_viewer")
        } else {
            "(${TonightBadgeSql.viewerFacePhotoVerified("stn_viewer")} AND ${TonightBadgeSql.viewerFacePhotoVerified("stn_coviewer")})"
        }
    val tonightActive = TonightBadgeSql.liveSessionVisible(userId = "pc.user_id", tag = "stn", viewerVerified = tonightViewerVerified)
    val sql =
        """
        WITH viewer_location AS (
            -- The viewer's own cell (travel point when travelling), as the Grid's Visiting soon.
            SELECT pynapli_location_cell(${viewerCenterGeomSql(null)}) AS geom
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            WHERE ul.user_id = ?
        )
        SELECT pc.user_id,
               p.gender,
               COALESCE(${GridActivitySql.fresh(user = "u", tag = "sfresh")}, false) AS fresh,
               $tonightActive AS tonight_active,
               next_trip.starts_on AS visiting_from,
               next_trip.ends_on AS visiting_until,
               p.lifestyle_tags,
               p.experience_level,
               p.logistics_tags,
               p.intents
        FROM unnest(?::uuid[]) AS pc(user_id)
        JOIN users u ON u.id = pc.user_id
        JOIN profiles p ON p.user_id = pc.user_id
        JOIN discovery_settings ds ON ds.user_id = pc.user_id
        LEFT JOIN travel_locations target_travel
          ON target_travel.user_id = pc.user_id
         AND target_travel.status = 'active'
         AND target_travel.active_until IS NULL
         AND pynapli_travel_held(target_travel.user_id)
        LEFT JOIN LATERAL (
            SELECT t.starts_on, t.ends_on
            FROM travel_trips t
            JOIN viewer_location v ON true
            WHERE t.user_id = pc.user_id
              AND ${announcedTripSoonSql("t")}
              AND pynapli_coarse_distance_m(v.geom, ST_SetSRID(ST_MakePoint(t.longitude, t.latitude), 4326)::geography) <= ?
              -- Only someone the Grid's Visiting soon could list for this viewer.
              AND ds.grid_visible = true
              AND ds.incognito = false
              AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
            ORDER BY t.starts_on, t.id
            LIMIT 1
        ) next_trip ON true
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        var index = 1
        statement.setObject(index++, viewerUserId) // viewer_location
        statement.setObject(index++, viewerUserId) // Tonight verified-only gate
        if (coViewerUserId != null) statement.setObject(index++, coViewerUserId) // ...and the other partner's
        statement.setArray(index++, createArrayOf("uuid", userIds.toTypedArray()))
        statement.setDouble(index, SWIPE_VISITING_SOON_RADIUS_METERS.toDouble())
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val userId = rs.getObject("user_id", UUID::class.java)
                    // Psync: one snapshot for two viewers. Tags (In common) and visiting dates (the trip
                    // rule reads the initiator's area only) are per viewer, so neither is sent.
                    val perViewer = coViewerUserId == null
                    put(
                        userId,
                        SwipeCardIdentity(
                            gender = rs.getString("gender")?.takeIf { it in ProfileTaxonomies.genderKeys },
                            fresh = rs.getBoolean("fresh"),
                            tonightActive = rs.getBoolean("tonight_active"),
                            visitingFrom = if (perViewer) rs.getDate("visiting_from")?.toLocalDate() else null,
                            visitingUntil = if (perViewer) rs.getDate("visiting_until")?.toLocalDate() else null,
                            lifestyleTags = if (perViewer) rs.readStringArray("lifestyle_tags").cleanTags() else emptyList(),
                            experienceLevel = if (perViewer) rs.getString("experience_level")?.trim()?.takeIf { it.isNotEmpty() } else null,
                            logisticsTags = if (perViewer) rs.readStringArray("logistics_tags").cleanTags() else emptyList(),
                            intents = if (perViewer) rs.readStringArray("intents").cleanTags() else emptyList(),
                        ),
                    )
                }
            }
        }
    }
}

/** This card's fields from [identity] (S2-4b); a person missing from the hydration gets none. */
internal fun SwipeCardRecord.withIdentity(identity: SwipeCardIdentity?): SwipeCardRecord {
    val id = identity ?: SwipeCardIdentity()
    return copy(
        gender = id.gender,
        fresh = id.fresh,
        tonightActive = id.tonightActive,
        visitingFrom = id.visitingFrom,
        visitingUntil = id.visitingUntil,
        lifestyleTags = id.lifestyleTags,
        experienceLevel = id.experienceLevel,
        logisticsTags = id.logisticsTags,
        intents = id.intents,
    )
}

private fun List<String>.cleanTags(): List<String> = map { it.trim() }.filter { it.isNotEmpty() }.distinct()

/**
 * How near the viewer's cell an announced trip must land for "Visiting <dates>" on a Swipe card: the
 * default deck radius, a Grid radius step (never wider than the Grid's Visiting soon could reach).
 */
internal const val SWIPE_VISITING_SOON_RADIUS_METERS = 25_000
