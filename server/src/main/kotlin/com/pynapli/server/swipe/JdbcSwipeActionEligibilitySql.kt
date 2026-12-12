package com.pynapli.server.swipe

import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.location.viewerCenterGeomSql
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

internal fun Connection.isSwipeActionTargetEligible(
    viewerUserId: UUID,
    targetUserId: UUID,
    radiusMeters: Int,
): Boolean =
    prepareStatement(
        """
        WITH viewer_location AS (
            -- Travel-mode override for viewer side; target-side travel
            -- must mirror queryDeck so dealt visiting cards remain
            -- actionable.
            SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom,
                   ul.user_id AS viewer_id
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            WHERE ul.user_id = ?
        )
        SELECT EXISTS (
            SELECT 1
            FROM viewer_location v
            JOIN user_locations target_location
              ON target_location.user_id = ?
            JOIN users target
              ON target.id = target_location.user_id
            JOIN profiles target_profile
              ON target_profile.user_id = target.id
            JOIN discovery_settings target_settings
              ON target_settings.user_id = target.id
            LEFT JOIN travel_locations target_travel
              ON target_travel.user_id = target.id
             AND target_travel.status = 'active'
             AND target_travel.active_until IS NULL
             AND pynapli_travel_held(target_travel.user_id)
            LEFT JOIN account_risk_states target_risk
              ON target_risk.user_id = target.id
            WHERE target.id = ?
              -- The shared rule (SwipeTargetEligibilitySql), also read by Psync.
              AND ${SwipeTargetEligibilitySql.accountStandingSql(user = "target", risk = "target_risk")}
              AND ${SwipeTargetEligibilitySql.swipeVisibilitySql(profile = "target_profile", settings = "target_settings", travel = "target_travel")}
              -- Index pre-filter padded by the cell slack, then the deck's exact membership: the
              -- effective location's cell within the radius step.
              AND (
                  ST_DWithin(v.geom, target_location.geom, ?)
                  OR (target_travel.geom IS NOT NULL AND ST_DWithin(v.geom, target_travel.geom, ?))
              )
              AND pynapli_membership_distance_m(target_settings.show_distance, v.geom, COALESCE(target_travel.geom, target_location.geom)) <= $radiusMeters
              AND NOT EXISTS (
                  SELECT 1 FROM swipe_actions sa
                  WHERE sa.actor_user_id = ?
                    AND sa.target_user_id = target.id
                    AND sa.rewound_at IS NULL
                    -- Pass recycling (S2-3): an expired pass no longer excludes.
                    ${SwipePassRecycling.stillExcludes("sa")}
              )
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_hidden_profiles uhp
                  WHERE uhp.hider_user_id = ?
                    AND uhp.hidden_user_id = target.id
              )
              -- Blocks either way (audit #23): this standalone check used to leave them to its
              -- callers. Read from the viewer CTE so the positional binds are unchanged.
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks ub
                  WHERE (ub.blocker_user_id = v.viewer_id AND ub.blocked_user_id = target.id)
                     OR (ub.blocker_user_id = target.id AND ub.blocked_user_id = v.viewer_id)
              )
              ${SwipeUnmatchSql.notUnmatchedClause("v.viewer_id", "target.id")}
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, targetUserId)
        statement.setObject(3, targetUserId)
        statement.setDouble(4, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setDouble(5, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setObject(6, viewerUserId)
        statement.setObject(7, viewerUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

internal fun Connection.checkSwipeActionPreconditions(
    sessionId: UUID,
    cardTokenHash: String,
    viewerUserId: UUID,
    targetUserId: UUID,
    radiusMeters: Int,
    now: Instant,
    // G3-C: the browse centre the card was dealt from (inlined, so the positional binds are unchanged).
    browseCenter: BrowseCenter? = null,
    // S2-4a "Who can like me": whom the viewer's linked partner hides from (the reversed partner gate).
    likerPartnerHidesFrom: Set<UUID> = emptySet(),
): SwipeActionPreconditionCheck =
    prepareStatement(
        """
        WITH viewer_location AS (
            -- Travel-mode override for the action-precondition radius
            -- check; if the viewer Liked someone in their travel city
            -- then jumped home, this query still uses the travel point
            -- so the action remains within-radius for the original deck. A G3-C browse centre, when
            -- the deck was dealt from one, comes first; the travel id still says whether the viewer
            -- is in Travel mode (likes keep their travel window only from Travel mode).
            SELECT pynapli_location_cell(${viewerCenterGeomSql(browseCenter)}) AS geom,
                   tl.id AS travel_location_id,
                   ul.user_id AS viewer_id
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            WHERE ul.user_id = ?
        )
        SELECT
            -- The dealt card: NULL when there is none (or it is past the window), true while unused,
            -- false once a swipe was recorded on it (another device got there first: S2-1).
            (
                SELECT c.action_recorded_at IS NULL
                FROM swipe_deck_sessions s
                JOIN swipe_deck_cards c
                  ON c.deck_session_id = s.id
                WHERE s.id = ?
                  AND s.viewer_user_id = ?
                  AND c.viewer_user_id = ?
                  AND c.target_user_id = ?
                  AND c.card_token_hash = ?
                    -- Stale deck recovery (S2-1): a card stays actionable for the token codec's
                    -- acceptance window after its session was dealt, not just the 30-minute session.
                    -- The bind is the window's start (now - SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW).
                    AND s.generated_at > ?
                LIMIT 1
            ) AS deck_card_unused,
            (
                SELECT travel_location_id
                FROM viewer_location
                LIMIT 1
            ) AS viewer_travel_location_id,
            EXISTS (
                SELECT 1
                FROM viewer_location v
                JOIN user_locations target_location
                  ON target_location.user_id = ?
                JOIN users target
                  ON target.id = target_location.user_id
                JOIN profiles target_profile
                  ON target_profile.user_id = target.id
                JOIN discovery_settings target_settings
                  ON target_settings.user_id = target.id
                LEFT JOIN travel_locations target_travel
                  ON target_travel.user_id = target.id
                 AND target_travel.status = 'active'
                 AND target_travel.active_until IS NULL
                 AND pynapli_travel_held(target_travel.user_id)
                LEFT JOIN account_risk_states target_risk
                  ON target_risk.user_id = target.id
                WHERE target.id = ?
                  -- The shared rule (SwipeTargetEligibilitySql), also read by Psync.
                  AND ${SwipeTargetEligibilitySql.accountStandingSql(user = "target", risk = "target_risk")}
                  AND ${SwipeTargetEligibilitySql.swipeVisibilitySql(profile = "target_profile", settings = "target_settings", travel = "target_travel")}
                  AND (
                      ST_DWithin(v.geom, target_location.geom, ?)
                      OR (target_travel.geom IS NOT NULL AND ST_DWithin(v.geom, target_travel.geom, ?))
                  )
                  AND pynapli_membership_distance_m(target_settings.show_distance, v.geom, COALESCE(target_travel.geom, target_location.geom)) <= $radiusMeters
                  AND NOT EXISTS (
                      SELECT 1 FROM swipe_actions sa
                      WHERE sa.actor_user_id = ?
                        AND sa.target_user_id = target.id
                        AND sa.rewound_at IS NULL
                        -- Pass recycling (S2-3): an expired pass no longer excludes.
                        ${SwipePassRecycling.stillExcludes("sa")}
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM user_blocks ub
                      WHERE (ub.blocker_user_id = ? AND ub.blocked_user_id = target.id)
                         OR (ub.blocker_user_id = target.id AND ub.blocked_user_id = ?)
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM user_hidden_profiles uhp
                      WHERE uhp.hider_user_id = ?
                        AND uhp.hidden_user_id = target.id
                  )
                  ${SwipeUnmatchSql.notUnmatchedClause("v.viewer_id", "target.id")}
            ) AS target_eligible,
            -- S2-4a "Who can like me": the target admits the viewer's kinds as the target may know them
            -- (derived here, live; a linked viewer is a couple only when their partner is shown to the
            -- target), the deck's rule exactly. No exemption for a target who already likes the viewer:
            -- that like is answered from Likes You (like-back), and an exemption here would make the
            -- answers below an oracle for "did they like me". Read for likes only (a pass is never refused
            -- for it); a "no" answers INVALID_SWIPE_TARGET exactly like target_eligible, before reach and
            -- inventory.
            EXISTS (
                SELECT 1
                FROM viewer_location v
                JOIN discovery_settings target_settings
                  ON target_settings.user_id = ?
                WHERE ${SwipeMutualMatchSql.likesFromAdmitsSql(settings = "target_settings", targetId = "target_settings.user_id", actorId = "v.viewer_id")}
            ) AS target_admits_like,
            -- "Allow notes with Pineapple Likes": only decides whether a note may ride along.
            COALESCE(
                (SELECT allow_intro_notes FROM discovery_settings WHERE user_id = ?),
                false
            ) AS target_accepts_notes
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, sessionId)
        statement.setObject(3, viewerUserId)
        statement.setObject(4, viewerUserId)
        statement.setObject(5, targetUserId)
        statement.setString(6, cardTokenHash)
        statement.setTimestamp(7, Timestamp.from(now.minus(SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW)))
        statement.setObject(8, targetUserId)
        statement.setObject(9, targetUserId)
        statement.setDouble(10, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setDouble(11, radiusMeters + CoarseLocation.PREFILTER_PAD_METERS)
        statement.setObject(12, viewerUserId)
        statement.setObject(13, viewerUserId)
        statement.setObject(14, viewerUserId)
        statement.setObject(15, viewerUserId)
        // In SQL order (both 16 and 18 are the target; keep them pinned if either column moves): 16 is
        // target_admits_like's settings row, 17 its liker-partner array (the one placeholder of
        // SwipeMutualMatchSql.likesFromAdmitsSql), 18 target_accepts_notes' settings row.
        statement.setObject(16, targetUserId)
        statement.setArray(17, createArrayOf("uuid", likerPartnerHidesFrom.toTypedArray()))
        statement.setObject(18, targetUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            val cardUnused = rs.getObject("deck_card_unused") as? Boolean
            SwipeActionPreconditionCheck(
                deckCardActionable = cardUnused == true,
                deckCardAlreadyUsed = cardUnused == false,
                targetEligible = rs.getBoolean("target_eligible"),
                viewerTravelLocationId = rs.getObject("viewer_travel_location_id", UUID::class.java),
                targetAcceptsNotes = rs.getBoolean("target_accepts_notes"),
                targetAdmitsLike = rs.getBoolean("target_admits_like"),
            )
        }
    }

internal fun Connection.targetAcceptsPineappleLikeNotes(targetUserId: UUID): Boolean =
    prepareStatement("SELECT allow_intro_notes FROM discovery_settings WHERE user_id = ?").use { statement ->
        statement.setObject(1, targetUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
