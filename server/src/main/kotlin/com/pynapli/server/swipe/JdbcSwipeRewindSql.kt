package com.pynapli.server.swipe

import com.pynapli.server.distance.CoarseLocation
import java.sql.Connection
import java.util.UUID

internal fun Connection.findLatestRewindableAction(
    viewerUserId: UUID,
    radiusMeters: Int,
    // S2-4a "Who can like me": whom the viewer's linked partner hides from (the reversed partner gate).
    likerPartnerHidesFrom: Set<UUID> = emptySet(),
): SwipeRewindCandidateRecord? =
    findLatestRewindableActionRow(viewerUserId, radiusMeters, likerPartnerHidesFrom)?.let { candidate ->
        // S2-4b: a rewound card carries the same identity fields as a dealt one, from the same query.
        val identity = hydrateSwipeCardIdentity(viewerUserId, listOf(candidate.targetUserId))
        candidate.copy(card = candidate.card.withIdentity(identity[candidate.targetUserId]))
    }

private fun Connection.findLatestRewindableActionRow(
    viewerUserId: UUID,
    radiusMeters: Int,
    likerPartnerHidesFrom: Set<UUID>,
): SwipeRewindCandidateRecord? =
    prepareStatement(
        """
        WITH viewer_location AS (
            -- Travel-mode override for rewindable-action discovery; an
            -- action recorded in travel mode is still rewindable while
            -- the user is in that travel city.
            -- Snapped to the viewer's cell, like the deck (L-10/L-14).
            SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom,
                   ul.user_id AS viewer_id
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            WHERE ul.user_id = ?
        ),
        -- Rewind bound (S2-1): only the viewer's single most recent SOLO decision can come back,
        -- rewound or not (likes delivered from a Psync session are left out of "most recent", so a
        -- session never blocks rewinding the last solo swipe; they are never rewindable themselves).
        -- Once it is rewound nothing older can be (Tinder: one step back), and if it fails any rule below (over 24 hours old, delivered from Psync, matched, reported, unmatched, the person
        -- no longer eligible) there is nothing to rewind rather than an older decision.
        latest_action AS (
            SELECT la.id
            FROM swipe_actions la
            WHERE la.actor_user_id = (SELECT viewer_id FROM viewer_location LIMIT 1)
              AND la.psync_session_id IS NULL
            ORDER BY la.created_at DESC, la.id DESC
            LIMIT 1
        )
        SELECT sa.id AS action_id,
               sa.target_user_id,
               sa.action,
               sa.consumed_inventory_id,
               sa.note_text IS NOT NULL AS had_note,
               COALESCE(NULLIF(p.display_name, ''), 'New member') AS display_name,
               p.display_age,
               p.bio,
               p.verified_at IS NOT NULL AS verified,
               target_travel.id IS NOT NULL AS visiting,
               profile_photos.thumbnail_media_asset_id,
               profile_photos.media_asset_ids AS profile_photo_ids,
               linked_partner.linked_partner_user_id,
               linked_partner.linked_partner_display_name,
               linked_partner.linked_partner_thumbnail_media_asset_id,
               linked_partner.linked_partner_age,
               linked_partner.linked_partner_gender,
               COALESCE(linked_partner.linked_partner_verified, false) AS linked_partner_verified,
               ds.show_distance,
               -- Cell-to-cell distance from the target's effective location, as on the dealt card;
               -- the card shows none when the owner hides it.
               pynapli_coarse_distance_m(v.geom, COALESCE(target_travel.geom, ul.geom)) AS distance_meters
        FROM swipe_actions sa
        JOIN viewer_location v ON true
        JOIN users u
          ON u.id = sa.target_user_id
        JOIN user_locations ul
          ON ul.user_id = u.id
        JOIN profiles p
          ON p.user_id = u.id
        JOIN discovery_settings ds
          ON ds.user_id = u.id
        -- Target-side travel must mirror queryDeck so a Liked visiting
        -- card remains rewindable and keeps its destination distance.
        LEFT JOIN travel_locations target_travel
          ON target_travel.user_id = u.id
         AND target_travel.status = 'active'
         AND target_travel.active_until IS NULL
         AND pynapli_travel_held(target_travel.user_id)
        LEFT JOIN account_risk_states ars
          ON ars.user_id = u.id
        LEFT JOIN LATERAL (
            SELECT (array_agg(media_asset_id ORDER BY rn))[1] AS thumbnail_media_asset_id,
                   array_agg(media_asset_id ORDER BY rn) AS media_asset_ids
            FROM (
                SELECT mai.media_asset_id,
                       ROW_NUMBER() OVER (
                           ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
                       ) AS rn
                FROM media_albums ma
                JOIN media_album_items mai
                  ON mai.album_id = ma.id
                 AND mai.removed_at IS NULL
                JOIN media_assets m
                  ON m.id = mai.media_asset_id
                 AND m.owner_user_id = ma.owner_user_id
                 AND m.deleted_at IS NULL
                WHERE ma.owner_user_id = u.id
                  AND ma.kind = 'profile'
                  AND ma.visibility_status = 'visible'
                  AND ma.deleted_at IS NULL
                  AND m.media_type = 'image'
                  AND m.processing_status = 'ready'
                  AND m.moderation_status = 'approved'
                  AND m.intended_album_kind = 'profile'
            ) ranked
            WHERE rn <= 5
        ) profile_photos ON true
        LEFT JOIN LATERAL (
            SELECT upl.linked_user_id AS linked_partner_user_id,
                   COALESCE(NULLIF(linked_profile.display_name, ''), 'New member') AS linked_partner_display_name,
                   linked_partner_photo.media_asset_id AS linked_partner_thumbnail_media_asset_id,
                   -- RT-5 D1: the link's joint couple selfie, not the partner's own badge.
                   (upl.couple_verified_at IS NOT NULL) AS linked_partner_verified,
                   -- As on the dealt card: the partner's own age and gender, only with this gated row.
                   linked_profile.display_age AS linked_partner_age,
                   linked_profile.gender AS linked_partner_gender
            FROM user_profile_links upl
            JOIN users linked_user
              ON linked_user.id = upl.linked_user_id
            JOIN profiles linked_profile
              ON linked_profile.user_id = linked_user.id
            JOIN discovery_settings linked_ds
              ON linked_ds.user_id = linked_user.id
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
            WHERE upl.user_id = u.id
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
              -- Owner-controlled partner visibility, as on the dealt card (JdbcSwipeDeckHydrationSql);
              -- the viewer is the actor. 'hidden' falls through to no row.
              AND (
                  ds.partner_visibility = 'public'
                  OR (
                      ds.partner_visibility = 'verified_only'
                      AND EXISTS (
                          SELECT 1 FROM profiles vp
                          WHERE vp.user_id = sa.actor_user_id AND vp.verified_at IS NOT NULL
                      )
                  )
                  OR (
                      ds.partner_visibility = 'matches_only'
                      AND EXISTS (
                          SELECT 1 FROM matches mm
                          WHERE LEAST(mm.user_a, mm.user_b) = LEAST(sa.actor_user_id, u.id)
                            AND GREATEST(mm.user_a, mm.user_b) = GREATEST(sa.actor_user_id, u.id)
                      )
                  )
              )
            ORDER BY upl.accepted_at DESC NULLS LAST, upl.created_at DESC, upl.id ASC
            LIMIT 1
        ) linked_partner ON true
        WHERE sa.actor_user_id = ?
          AND sa.id = (SELECT id FROM latest_action)
          AND sa.rewound_at IS NULL
          AND sa.action IN ('like', 'pass', 'pineapple_like')
          AND sa.created_at > now() - INTERVAL '24 hours'
          AND sa.psync_session_id IS NULL
          ${SwipeUnmatchSql.notUnmatchedClause("sa.actor_user_id", "sa.target_user_id")}
          AND u.status = 'active'
          AND u.deleted_at IS NULL
          AND p.visibility_status = 'visible'
          AND ds.swipe_visible = true
          AND ds.incognito = false
          AND (target_travel.id IS NULL OR ds.visible_while_traveling = true)
          AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
          -- S2-4a "Who can like me": a rewind re-deals the card, and it never re-deals someone the deck
          -- would not deal: a pass or a like toward someone whose rule excludes the viewer (as that person
          -- may know them) has nothing to rewind, whether or not that person likes the viewer.
          AND ${SwipeMutualMatchSql.likesFromAdmitsSql(settings = "ds", targetId = "u.id", actorId = "sa.actor_user_id")}
          AND (
              ST_DWithin(v.geom, ul.geom, ?)
              OR (target_travel.geom IS NOT NULL AND ST_DWithin(v.geom, target_travel.geom, ?))
          )
          AND pynapli_membership_distance_m(ds.show_distance, v.geom, COALESCE(target_travel.geom, ul.geom)) <= $radiusMeters
          AND NOT EXISTS (
              SELECT 1
              FROM user_blocks ub
              WHERE (ub.blocker_user_id = ? AND ub.blocked_user_id = u.id)
                 OR (ub.blocker_user_id = u.id AND ub.blocked_user_id = ?)
          )
          AND NOT EXISTS (
              SELECT 1
              FROM user_hidden_profiles uhp
              WHERE uhp.hider_user_id = ?
                AND uhp.hidden_user_id = u.id
          )
          AND NOT EXISTS (
              SELECT 1
              FROM matches m
              WHERE (m.user_a = sa.actor_user_id AND m.user_b = sa.target_user_id)
                 OR (m.user_a = sa.target_user_id AND m.user_b = sa.actor_user_id)
          )
          AND NOT EXISTS (
              SELECT 1
              FROM safety_reports sr
              WHERE sr.reporter_user_id = sa.actor_user_id
                AND sr.reported_user_id = sa.target_user_id
          )
        ORDER BY sa.created_at DESC, sa.id DESC
        LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, viewerUserId)
        statement.setObject(3, viewerUserId)
        statement.setObject(4, viewerUserId)
        // "Who can like me" (likesFromAdmitsSql's one placeholder): the viewer's partner's hidden-from set.
        statement.setArray(5, createArrayOf("uuid", likerPartnerHidesFrom.toTypedArray()))
        statement.setDouble(6, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setDouble(7, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setObject(8, viewerUserId)
        statement.setObject(9, viewerUserId)
        statement.setObject(10, viewerUserId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                SwipeRewindCandidateRecord(
                    actionId = rs.getObject("action_id", UUID::class.java),
                    targetUserId = rs.getObject("target_user_id", UUID::class.java),
                    action = rs.getString("action"),
                    consumedInventoryId = rs.getObject("consumed_inventory_id", UUID::class.java),
                    hadNote = rs.getBoolean("had_note"),
                    card =
                        SwipeCardRecord(
                            userId = rs.getObject("target_user_id", UUID::class.java),
                            displayName = rs.getString("display_name"),
                            displayAge = rs.getInt("display_age").takeUnless { rs.wasNull() },
                            thumbnailMediaAssetId = rs.getObject("thumbnail_media_asset_id", UUID::class.java),
                            showDistance = rs.getBoolean("show_distance"),
                            distanceMeters = rs.getDouble("distance_meters"),
                            linkedPartnerUserId = rs.getObject("linked_partner_user_id", UUID::class.java),
                            linkedPartnerDisplayName = rs.getString("linked_partner_display_name"),
                            linkedPartnerThumbnailMediaAssetId =
                                rs.getObject(
                                    "linked_partner_thumbnail_media_asset_id",
                                    UUID::class.java,
                                ),
                            bio = rs.getString("bio"),
                            verified = rs.getBoolean("verified"),
                            linkedPartnerVerified = rs.getBoolean("linked_partner_verified"),
                            linkedPartnerAge = rs.getObject("linked_partner_age") as? Int,
                            linkedPartnerGender = rs.getString("linked_partner_gender"),
                            visiting = rs.getBoolean("visiting"),
                        ),
                )
            }
        }
    }
