package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.shared.activity.ActivityBadgeRules

internal object JdbcActivitySummarySql {
    /**
     * AC-2 badges (A16): each summary count column and the badge types it counts. Together they are exactly
     * ActivityBadgeRules.BADGE_EVENT_TYPES (ActivityBadgeParityTest), and badgeCount is their sum.
     */
    val BADGE_COUNT_COLUMNS: Map<String, Set<String>> =
        linkedMapOf(
            "flirt_count" to setOf(ActivityBadgeRules.FLIRT),
            "like_count" to setOf(ActivityBadgeRules.SWIPE_LIKE, ActivityBadgeRules.PINEAPPLE_LIKE, ActivityBadgeRules.INTRO_NOTE),
            "album_request_count" to setOf(ActivityBadgeRules.ALBUM_REQUEST),
            "partner_invite_count" to setOf(ActivityBadgeRules.PARTNER_CHAT_INVITE),
            "psync_invite_count" to setOf(ActivityBadgeRules.PSYNC_INVITE),
            "album_granted_count" to setOf(ActivityBadgeRules.ALBUM_GRANTED),
        )

    private fun sqlList(types: Set<String>): String = types.sorted().joinToString(", ") { "'$it'" }

    // An unseen badge row; the pending-only types (album request, Psync invite) only while still actionable.
    private const val BADGE_ROW = "seen_at IS NULL AND actionable"

    private val countColumns: String =
        BADGE_COUNT_COLUMNS.entries.joinToString(",\n") { (column, types) ->
            "COUNT(*) FILTER (WHERE event_type IN (${sqlList(types)}) AND $BADGE_ROW)::integer AS $column"
        }

    private val badgeTypes: String = sqlList(ActivityBadgeRules.BADGE_EVENT_TYPES)

    /**
     * AC-8 (A15): the badge types each client tab clears, for the newest unseen row per tab (latest_badge_tab): Flirts
     * holds the flirt and like columns, Requests the rest. Views never badge.
     */
    val FLIRTS_BADGE_TYPES: Set<String> = BADGE_COUNT_COLUMNS.getValue("flirt_count") + BADGE_COUNT_COLUMNS.getValue("like_count")
    val REQUESTS_BADGE_TYPES: Set<String> = ActivityBadgeRules.BADGE_EVENT_TYPES - FLIRTS_BADGE_TYPES

    private val revealedCountColumns: String =
        listOf("flirt_count", "like_count").joinToString(",\n") { column ->
            val types = BADGE_COUNT_COLUMNS.getValue(column)
            "COUNT(*) FILTER (WHERE event_type IN (${sqlList(types)}) AND $BADGE_ROW AND id = ANY (?::uuid[]))::integer AS revealed_$column"
        }

    val ACTIVITY_SUMMARY_QUERY =
        """
        WITH visible_events AS (
            SELECT ae.id,
                   ae.event_type,
                   ae.occurred_at,
                   ae.seen_at,
                   -- AC-2 badges (A16): pending-only badge types count only while still actionable.
                   CASE
                       WHEN ae.event_type = 'album_request' THEN COALESCE(album_request.status, 'pending') = 'pending'
                       WHEN ae.event_type = 'psync_invite' THEN psync_invite.pending IS NOT NULL
                       ELSE true
                   END AS actionable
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
            -- A Psync invite badges while the invitee has not answered and the invite has not lapsed. Guarded by
            -- the event type (only psync rows carry a sessionId, always a uuid the server wrote).
            LEFT JOIN LATERAL (
                SELECT true AS pending
                FROM psync_sessions ps
                JOIN psync_session_participants invitee
                  ON invitee.session_id = ps.id
                 AND invitee.user_id = ae.recipient_user_id
                 AND invitee.consent_status = 'pending'
                WHERE ae.event_type = 'psync_invite'
                  AND ps.id = (ae.metadata->>'sessionId')::uuid
                  AND ps.status IN ('invited', 'configuring')
                  AND ps.expires_at > now()
                LIMIT 1
            ) psync_invite ON true
            WHERE ae.recipient_user_id = ?
              AND ae.visibility_status = 'visible'
              AND ae.deleted_at IS NULL
              AND COALESCE(actor_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              -- "Hide from people you know": counts and the badge leave out anyone hiding from them.
              AND ${ContactBlockSql.actNotHiddenFromViewer("ae.actor_user_id", "ae.first_occurred_at")}
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks block
                  WHERE (
                      block.blocker_user_id = ae.recipient_user_id
                      AND block.blocked_user_id = ae.actor_user_id
                  )
                  OR (
                      block.blocker_user_id = ae.actor_user_id
                      AND block.blocked_user_id = ae.recipient_user_id
                  )
              )
              AND (
                  ae.event_type <> 'profile_view'
                  OR (
                      recipient_settings.show_in_viewed_lists = true
                      AND actor_settings.incognito = false
                      AND actor_settings.show_in_viewed_lists = true
                  )
              )
              -- Viewed Me shows the last 7 days only (plan G2-4, as Grindr): an older view row stays
              -- stored until the retention worker removes it at 30 days, but is never listed or counted.
              AND (ae.event_type <> 'profile_view' OR ae.occurred_at >= now() - interval '7 days')
        )
        SELECT COUNT(*) FILTER (WHERE event_type = 'profile_view')::integer AS profile_view_count,
        $countColumns,
        -- AC-2 badges (capped counts): the unseen flirts and likes inside a capped plan's reveal window (params 3, 4:
        -- the window's event ids; empty when nothing is capped). The rest of each count is gated and reaches the
        -- member as at most one (ActivityManagementActions).
        $revealedCountColumns,
        MAX(occurred_at) FILTER (WHERE event_type IN ($badgeTypes) AND $BADGE_ROW) AS latest_badge_occurred_at,
        -- AC-8 (A15): the newest unseen badge row per client tab; only which tab is newer leaves the server.
        MAX(occurred_at) FILTER (WHERE event_type IN (${sqlList(FLIRTS_BADGE_TYPES)}) AND $BADGE_ROW) AS latest_flirts_badge_at,
        MAX(occurred_at) FILTER (WHERE event_type IN (${sqlList(REQUESTS_BADGE_TYPES)}) AND $BADGE_ROW) AS latest_requests_badge_at
        FROM visible_events
        """.trimIndent()
}
