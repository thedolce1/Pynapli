package com.pynapli.server.grid

import java.sql.Connection
import java.util.UUID

/**
 * Cheap HYDRATE phase: resolves the profile photo + linked-partner mini block
 * for ONLY the small set of page user ids that survived cursor slicing. The
 * photo LATERAL and the linked-partner LATERAL are byte-for-byte the same as the
 * original single-query hydration block, so card fields are identical. The
 * per-viewer block check inside the linked-partner block is preserved (it is a
 * privacy rule on which partner is exposed, not a candidate-set exclusion).
 */
internal fun Connection.hydrateGridCards(
    viewerUserId: UUID,
    userIds: List<UUID>,
): Map<UUID, GridHydration> {
    if (userIds.isEmpty()) return emptyMap()
    val sql =
        """
        SELECT pc.user_id,
               profile_photo.media_asset_id AS thumbnail_media_asset_id,
               linked_partner.linked_partner_user_id,
               linked_partner.linked_partner_display_name,
               linked_partner.linked_partner_thumbnail_media_asset_id,
               linked_partner.linked_partner_age,
               linked_partner.linked_partner_gender,
               COALESCE(linked_partner.linked_partner_verified, false) AS linked_partner_verified,
               -- Photo verification (TRUST_AND_SAFETY_SPEC): the owner's badge, and with a verified
               -- visible partner, the couple badge.
               EXISTS (
                   SELECT 1 FROM profiles vp
                   WHERE vp.user_id = pc.user_id AND vp.verified_at IS NOT NULL
               ) AS verified,
               -- PLAYING_TONIGHT_SPEC: a live session is the only Tonight signal. Per-tile signal only.
               -- T2: a session planned for later counts only from its start (never a "later" badge),
               -- and a verified-only session only for a photo-verified viewer (no hint otherwise).
               EXISTS (
                   SELECT 1
                   FROM tonight_session_participants tsp
                   JOIN tonight_sessions ts ON ts.id = tsp.session_id
                   WHERE tsp.user_id = pc.user_id
                     AND (
                         (ts.status = 'active' AND ts.paused_at IS NULL)
                         OR (ts.status = 'scheduled' AND ts.starts_at <= now())
                     )
                     AND ts.expires_at > now()
                     AND (
                         ts.verified_only = false
                         OR EXISTS (
                             SELECT 1 FROM profiles tv
                             WHERE tv.user_id = ?::uuid AND tv.face_photo_verified_at IS NOT NULL
                         )
                     )
               ) AS tonight_active,
               -- Plan G4 "New" marker: the same Fresh rule as the freshOnly filter.
               COALESCE(${GridActivitySql.fresh(user = "hu", tag = "hfresh")}, false) AS fresh,
               -- Plan G11: only ever bucketed in Kotlin (GridActiveAgo); never returned as a time.
               ${GridActivitySql.lastActiveAt(user = "hu", tag = "hlast")} AS last_active_at,
               -- The member hides their activity (incognito, the only such setting today): no key.
               COALESCE(hds.incognito, true) AS activity_hidden
        FROM unnest(?::uuid[]) AS pc(user_id)
        LEFT JOIN users hu ON hu.id = pc.user_id
        LEFT JOIN discovery_settings hds ON hds.user_id = pc.user_id
        LEFT JOIN LATERAL (
            SELECT mai.media_asset_id
            FROM media_albums ma
            JOIN media_album_items mai
              ON mai.album_id = ma.id
             AND mai.removed_at IS NULL
            JOIN media_assets m
              ON m.id = mai.media_asset_id
             AND m.owner_user_id = ma.owner_user_id
             AND m.deleted_at IS NULL
            WHERE ma.owner_user_id = pc.user_id
              AND ma.kind = 'profile'
              AND ma.visibility_status = 'visible'
              AND ma.deleted_at IS NULL
              AND m.media_type = 'image'
              AND m.processing_status = 'ready'
              AND m.moderation_status = 'approved'
              AND m.intended_album_kind = 'profile'
            ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
            LIMIT 1
        ) profile_photo ON true
        LEFT JOIN LATERAL (
            SELECT upl.linked_user_id AS linked_partner_user_id,
                   COALESCE(NULLIF(linked_profile.display_name, ''), 'New member') AS linked_partner_display_name,
                   linked_partner_photo.media_asset_id AS linked_partner_thumbnail_media_asset_id,
                   (linked_profile.verified_at IS NOT NULL) AS linked_partner_verified,
                   -- Plan G2-3: the partner's own declared age and gender, only with this gated row.
                   linked_profile.display_age AS linked_partner_age,
                   linked_profile.gender AS linked_partner_gender
            FROM user_profile_links upl
            JOIN users linked_user
              ON linked_user.id = upl.linked_user_id
            JOIN profiles linked_profile
              ON linked_profile.user_id = linked_user.id
            JOIN discovery_settings linked_ds
              ON linked_ds.user_id = linked_user.id
            -- Owner's discovery settings drive the partner-visibility gate (the partner
            -- mini belongs to pc.user_id, the card owner).
            JOIN discovery_settings owner_ds
              ON owner_ds.user_id = pc.user_id
            LEFT JOIN account_risk_states linked_risk
              ON linked_risk.user_id = linked_user.id
            LEFT JOIN LATERAL (
                SELECT mai.media_asset_id
                FROM media_albums ma
                JOIN media_album_items mai
                  ON mai.album_id = ma.id
                 AND mai.removed_at IS NULL
                JOIN media_assets m
                  ON m.id = mai.media_asset_id
                 AND m.owner_user_id = ma.owner_user_id
                 AND m.deleted_at IS NULL
                WHERE ma.owner_user_id = linked_user.id
                  AND ma.kind = 'profile'
                  AND ma.visibility_status = 'visible'
                  AND ma.deleted_at IS NULL
                  AND m.media_type = 'image'
                  AND m.processing_status = 'ready'
                  AND m.moderation_status = 'approved'
                  AND m.intended_album_kind = 'profile'
                ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
                LIMIT 1
            ) linked_partner_photo ON true
            WHERE upl.user_id = pc.user_id
              AND upl.status = 'active'
              AND upl.unlinked_at IS NULL
              AND linked_user.status = 'active'
              AND linked_user.deleted_at IS NULL
              AND linked_profile.visibility_status = 'visible'
              AND linked_ds.incognito = false
              AND COALESCE(linked_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks ub
                  WHERE (ub.blocker_user_id = ? AND ub.blocked_user_id = linked_user.id)
                     OR (ub.blocker_user_id = linked_user.id AND ub.blocked_user_id = ?)
              )
              -- Owner-controlled partner visibility (PROFILE_SETTINGS_SPEC). 'hidden'
              -- falls through to no row; viewer = the grid querier.
              AND (
                  owner_ds.partner_visibility = 'public'
                  OR (
                      owner_ds.partner_visibility = 'verified_only'
                      AND EXISTS (
                          SELECT 1 FROM profiles vp
                          WHERE vp.user_id = ? AND vp.verified_at IS NOT NULL
                      )
                  )
                  OR (
                      owner_ds.partner_visibility = 'matches_only'
                      AND EXISTS (
                          SELECT 1 FROM matches mm
                          WHERE LEAST(mm.user_a, mm.user_b) = LEAST(?::uuid, pc.user_id)
                            AND GREATEST(mm.user_a, mm.user_b) = GREATEST(?::uuid, pc.user_id)
                      )
                  )
              )
            ORDER BY upl.accepted_at DESC NULLS LAST, upl.created_at DESC, upl.id ASC
            LIMIT 1
        ) linked_partner ON true
        """.trimIndent()

    return prepareStatement(sql).use { statement ->
        val ids = createArrayOf("uuid", userIds.toTypedArray())
        statement.setObject(1, viewerUserId) // T2 Tonight verified-only gate (in the SELECT list)
        statement.setArray(2, ids)
        statement.setObject(3, viewerUserId) // partner block check (blocker side)
        statement.setObject(4, viewerUserId) // partner block check (blocked side)
        statement.setObject(5, viewerUserId) // verified_only gate
        statement.setObject(6, viewerUserId) // matches_only gate (LEAST)
        statement.setObject(7, viewerUserId) // matches_only gate (GREATEST)
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val userId = rs.getObject("user_id", UUID::class.java)
                    put(
                        userId,
                        GridHydration(
                            thumbnailMediaAssetId = rs.getObject("thumbnail_media_asset_id", UUID::class.java),
                            linkedPartnerUserId = rs.getObject("linked_partner_user_id", UUID::class.java),
                            linkedPartnerDisplayName = rs.getString("linked_partner_display_name"),
                            linkedPartnerThumbnailMediaAssetId =
                                rs.getObject(
                                    "linked_partner_thumbnail_media_asset_id",
                                    UUID::class.java,
                                ),
                            linkedPartnerAge = rs.getObject("linked_partner_age") as? Int,
                            linkedPartnerGender = rs.getString("linked_partner_gender"),
                            tonightActive = rs.getBoolean("tonight_active"),
                            verified = rs.getBoolean("verified"),
                            linkedPartnerVerified = rs.getBoolean("linked_partner_verified"),
                            fresh = rs.getBoolean("fresh"),
                            lastActiveAt = rs.getTimestamp("last_active_at")?.toInstant(),
                            activityHidden = rs.getBoolean("activity_hidden"),
                        ),
                    )
                }
            }
        }
    }
}
