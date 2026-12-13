package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.discovery.CoupleVerifiedFilterSql
import com.pynapli.server.swipe.SwipeAnswerableLikeSql

internal object JdbcActivityFeedSql {
    /** The Activity feed: what the recipient is shown. */
    val ACTIVITY_FEED_QUERY = feedQuery(revealWindow = false)

    /**
     * AC-2 (A2): a capped plan's reveal window, the newest interest rows of a tab. It reads the feed's rows
     * plus every row the recipient themself removed: dismissed (deleted_at), hidden by an unmatch
     * (visibility_status), an actor they blocked or hid. So no action of the recipient's ever frees a slot;
     * those rows keep it and are simply never shown. It leaves out only what the recipient doesn't control:
     * an actor who blocked them or hides from them, an actor's risk suppression, a deleted or inactive actor,
     * and rows past retention (by age, since a purged row looks like an unmatched one). The same binds as the
     * feed; ActivityFeedActions reads it with no cursor and no gate.
     */
    val REVEAL_WINDOW_QUERY = feedQuery(revealWindow = true)

    // Interest rows (Likes You, Flirts, Viewed Me, legacy Intro Notes): what a hide removes from the feed.
    private const val INTEREST_TYPES_SQL = "('flirt', 'swipe_like', 'pineapple_like', 'intro_note', 'profile_view')"

    private fun feedQuery(revealWindow: Boolean): String {
        val removedByRecipient =
            if (revealWindow) {
                // Retention (JdbcActivityRetentionRepository) by age: flirts 30 days, likes 90 (views: 7, below).
                """
                  AND (ae.event_type <> 'flirt' OR ae.occurred_at >= now() - interval '30 days')
                  AND (ae.event_type NOT IN ('swipe_like', 'pineapple_like', 'intro_note') OR ae.occurred_at >= now() - interval '90 days')
                """
            } else {
                """
                  AND ae.visibility_status = 'visible'
                  AND ae.deleted_at IS NULL
                  -- A profile the recipient hid (Safety "Hide") is out of their Likes You and Viewed Me too.
                  AND (
                      ae.event_type NOT IN $INTEREST_TYPES_SQL
                      OR NOT EXISTS (
                          SELECT 1 FROM user_hidden_profiles hidden
                          WHERE hidden.hider_user_id = ae.recipient_user_id
                            AND hidden.hidden_user_id = ae.actor_user_id
                      )
                  )
                  -- AC-6 (plan AC-9): a Requests row is listed only while still open (the summary reads the same rule).
                  AND ${ActivityRequestStateSql.requestRowLive()}
                  AND ${ActivityRequestStateSql.albumRequestShowable()}
                """
            }
        val recipientBlockedActor =
            if (revealWindow) {
                ""
            } else {
                """
                  OR (
                      block.blocker_user_id = ae.recipient_user_id
                      AND block.blocked_user_id = ae.actor_user_id
                  )
                """
            }
        return """
            WITH recipient_location AS (
                -- The recipient's effective location (travel point when travelling, else home).
                SELECT COALESCE(tl.own_geom, tl.geom, ul.own_geom) AS geom
                FROM user_locations ul
                LEFT JOIN travel_locations tl
                  ON tl.user_id = ul.user_id
                 AND tl.status = 'active'
                 AND tl.active_until IS NULL
                 AND pynapli_travel_held(tl.user_id)
                WHERE ul.user_id = ?
            )
            SELECT ae.id AS event_id,
                   ae.event_type,
                   ae.actor_user_id,
                   COALESCE(NULLIF(actor_profile.display_name, ''), 'New member') AS actor_display_name,
                   actor_photo.media_asset_id AS actor_profile_photo_media_asset_id,
                   ae.aggregate_count,
                   ae.occurred_at,
                   (ae.seen_at IS NOT NULL) AS seen,
                   ae.metadata->>'matchId' AS match_id,
                   -- P-8: a match row that is half of a Psync together match names the couple's group with the
                   -- target, only while the recipient is an active member of it and it is alive, so "Message"
                   -- opens the group instead of minting a 1:1 beside it.
                   COALESCE(
                       ae.metadata->>'conversationId',
                       CASE WHEN ae.event_type = 'match' THEN (
                           SELECT pg_act.conversation_id::text
                           FROM psync_match_conversations pg_act
                           JOIN conversations c ON c.id = pg_act.conversation_id
                           JOIN conversation_participants pg_act_me
                             ON pg_act_me.conversation_id = pg_act.conversation_id
                            AND pg_act_me.user_id = ae.recipient_user_id
                            AND pg_act_me.left_at IS NULL
                            AND pg_act_me.invitation_status = 'active'
                           WHERE (
                               (pg_act.target_user_id = ae.recipient_user_id
                                AND ae.actor_user_id IN (pg_act.partner_low_user_id, pg_act.partner_high_user_id))
                               OR (pg_act.target_user_id = ae.actor_user_id
                                   AND ae.recipient_user_id IN (pg_act.partner_low_user_id, pg_act.partner_high_user_id))
                           )
                             AND ${com.pynapli.server.messaging.PSYNC_GROUP_ALIVE_CLAUSE}
                           -- Several groups can hold the pair (a partner relinked and matched the target together
                           -- again): the newest live one the recipient is in, as the lookup resolves it.
                           ORDER BY pg_act.created_at DESC, pg_act.conversation_id DESC
                           LIMIT 1
                       ) END
                   ) AS conversation_id,
                   ae.metadata->>'sessionId' AS psync_session_id,
                   ae.metadata->>'source' AS source,
                   pair_profile.user_id AS pair_user_id,
                   NULLIF(pair_profile.display_name, '') AS pair_display_name,
                   ae.metadata->>'pairSessionId' AS pair_session_id,
                   album_request.status AS album_request_status,
                   like_note.note_text AS note_text,
                   -- P-3b R4 (likes only): the like can still be answered (the shared rule, L2: live, inside its
                   -- Travel 24-hour tail; liker in good standing; never unmatched; no block, hide or report
                   -- either way), and whether the pair already matched.
                   CASE WHEN ae.event_type IN ('swipe_like', 'pineapple_like') THEN
                       ${SwipeAnswerableLikeSql.answerableLikeExists(likerExpr = "ae.actor_user_id", likedExpr = "ae.recipient_user_id")}
                   END AS like_live,
                   CASE WHEN ae.event_type IN ('swipe_like', 'pineapple_like') THEN
                       EXISTS (
                           SELECT 1 FROM matches like_match
                           WHERE (like_match.user_a = ae.actor_user_id AND like_match.user_b = ae.recipient_user_id)
                              OR (like_match.user_a = ae.recipient_user_id AND like_match.user_b = ae.actor_user_id)
                       )
                   END AS like_matched,
                   actor_settings.show_distance AS actor_show_distance,
                   -- Location privacy (L-10/L-14): the public bucket of the cell-to-cell distance between
                   -- both people's effective locations, so it never moves with a few metres and never
                   -- reveals a traveller's home; nothing at all when the actor hides their distance.
                   CASE
                       WHEN actor_settings.show_distance = true
                            AND recipient_location.geom IS NOT NULL
                            AND actor_location.geom IS NOT NULL
                       THEN pynapli_public_distance_m(
                           pynapli_coarse_distance_m(recipient_location.geom, COALESCE(actor_travel.geom, actor_location.geom))
                       )::double precision
                       ELSE NULL
                   END AS distance_meters
            FROM activity_events ae
            JOIN users actor
              ON actor.id = ae.actor_user_id
             AND actor.status = 'active'
             AND actor.deleted_at IS NULL
            JOIN profiles actor_profile
              ON actor_profile.user_id = actor.id
             AND actor_profile.visibility_status = 'visible'
            JOIN discovery_settings actor_settings
              ON actor_settings.user_id = actor.id
            JOIN discovery_settings recipient_settings
              ON recipient_settings.user_id = ae.recipient_user_id
            LEFT JOIN account_risk_states actor_risk
              ON actor_risk.user_id = actor.id
            LEFT JOIN recipient_location ON true
            LEFT JOIN users pair_user
              ON pair_user.id = (ae.metadata->>'pairUserId')::uuid
             AND pair_user.status = 'active'
             AND pair_user.deleted_at IS NULL
             -- Unmatch (S2-1): a "liked you together" row never names a partner the recipient unmatched
             -- (or was unmatched by); the other partner's like still shows, on its own.
             AND NOT EXISTS (
                 SELECT 1 FROM swipe_unmatches pair_unmatch
                 WHERE pair_unmatch.user_a = LEAST(ae.recipient_user_id, pair_user.id)
                   AND pair_unmatch.user_b = GREATEST(ae.recipient_user_id, pair_user.id)
             )
             -- Psync P-5 L9a: "liked you together" says the two are a couple, so it names the pair only while
             -- BOTH partners' partner_visibility lets the recipient see their linked partner (the rule a card's
             -- partner mini follows). Checked from both sides on every row, so the two rows of one couple agree
             -- and neither folds: each like then shows on its own. A partner with no settings row reads as the
             -- column default ('public'), as everywhere else.
             AND ${CoupleVerifiedFilterSql.ownerShowsPartnerToViewer(settings = "actor_settings", owner = "actor.id", viewer = "ae.recipient_user_id")}
             AND NOT EXISTS (
                 SELECT 1 FROM discovery_settings pair_settings
                 WHERE pair_settings.user_id = pair_user.id
                   AND NOT ${CoupleVerifiedFilterSql.ownerShowsPartnerToViewer(settings = "pair_settings", owner = "pair_user.id", viewer = "ae.recipient_user_id")}
             )
            LEFT JOIN profiles pair_profile
              ON pair_profile.user_id = pair_user.id
             AND pair_profile.visibility_status = 'visible'
            LEFT JOIN user_locations actor_location ON actor_location.user_id = actor.id
            LEFT JOIN travel_locations actor_travel
              ON actor_travel.user_id = actor.id
             AND actor_travel.status = 'active'
             AND actor_travel.active_until IS NULL
             AND pynapli_travel_held(actor_travel.user_id)
            LEFT JOIN LATERAL (
                SELECT r.status
                FROM media_album_access_requests r
                JOIN media_albums a
                  ON a.id = r.album_id
                 AND a.owner_user_id = r.owner_user_id
                 AND a.kind = 'private'
                 AND a.deleted_at IS NULL
                WHERE ae.event_type = 'album_request'
                  AND r.owner_user_id = ae.recipient_user_id
                  AND r.requester_user_id = ae.actor_user_id
                ORDER BY r.requested_at DESC, r.id DESC
                LIMIT 1
            ) album_request ON true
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
                WHERE ma.owner_user_id = actor.id
                  AND ma.kind = 'profile'
                  AND ma.visibility_status = 'visible'
                  AND ma.deleted_at IS NULL
                  AND m.media_type = 'image'
                  AND m.processing_status = 'ready'
                  AND m.moderation_status = 'approved'
                  AND m.intended_album_kind = 'profile'
                ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
                LIMIT 1
            ) actor_photo ON true
            -- A Pineapple Like's optional note, read from the live like itself: a rewound like has none.
            LEFT JOIN LATERAL (
                SELECT sa.note_text
                FROM swipe_actions sa
                WHERE ae.event_type = 'pineapple_like'
                  AND sa.actor_user_id = ae.actor_user_id
                  AND sa.target_user_id = ae.recipient_user_id
                  AND sa.action = 'pineapple_like'
                  AND sa.rewound_at IS NULL
                ORDER BY sa.created_at DESC
                LIMIT 1
            ) like_note ON true
            WHERE ae.recipient_user_id = ?
              ${removedByRecipient.trim()}
              AND (? = true OR ae.event_type = ANY (?::text[]))
              -- AC-2: on a capped plan an interest row is read only inside the reveal window (empty arrays: no gate).
              AND (ae.event_type <> ALL (?::text[]) OR ae.id = ANY (?::uuid[]))
              AND (
                  ? = false
                  OR ae.occurred_at < ?
                  OR (ae.occurred_at = ? AND ae.id < ?)
              )
              AND COALESCE(actor_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- "Hide from people you know": nothing from someone hiding from the recipient.
              AND ${ContactBlockSql.actNotHiddenFromViewer("ae.actor_user_id", "ae.first_occurred_at")}
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks block
                  WHERE (
                      block.blocker_user_id = ae.actor_user_id
                      AND block.blocked_user_id = ae.recipient_user_id
                  )
                  ${recipientBlockedActor.trim()}
              )
              AND (
                  ae.event_type <> 'profile_view'
                  OR (
                      recipient_settings.show_in_viewed_lists = true
                      AND
                      actor_settings.incognito = false
                      AND actor_settings.show_in_viewed_lists = true
                  )
              )
              -- Viewed Me shows the last 7 days only (plan G2-4): the list, its gated "N more" count and
              -- the in-screen profileViewCount (JdbcActivitySummarySql) use the same window.
              AND (ae.event_type <> 'profile_view' OR ae.occurred_at >= now() - interval '7 days')
            ORDER BY ae.occurred_at DESC, ae.id DESC
            LIMIT ?
            """.trimIndent()
    }
}
