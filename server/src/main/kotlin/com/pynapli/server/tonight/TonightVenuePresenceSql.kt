package com.pynapli.server.tonight

/**
 * T4b SQL fragments shared by the venue roster (the feed's venue mode), the roster gate and the
 * anonymous crowd, so who may be listed at a venue, who may read the roster and who is counted can
 * never drift (PLAYING_TONIGHT_SPEC "T4b venue check-in", privacy review 2026-11-30).
 */
internal object TonightVenuePresenceSql {
    /**
     * The session [session] (a `tonight_sessions` alias) could be listed: on the map, and its OWNER
     * passes the feed's own listing gates (active account, visible profile, photo-verified,
     * grid-visible, not incognito, not risk-restricted, the travel opt-out, a stored location). No
     * placeholders.
     */
    fun ownerListable(session: String): String =
        """
        $session.map_visible = true
        AND EXISTS (
            SELECT 1
            FROM tonight_session_participants listed_tsp
            JOIN users listed_user ON listed_user.id = listed_tsp.user_id
            JOIN profiles listed_profile ON listed_profile.user_id = listed_user.id
            JOIN discovery_settings listed_ds ON listed_ds.user_id = listed_user.id
            JOIN user_locations listed_ul ON listed_ul.user_id = listed_user.id
            LEFT JOIN account_risk_states listed_risk ON listed_risk.user_id = listed_user.id
            WHERE listed_tsp.session_id = $session.id
              AND listed_tsp.role = 'owner'
              AND listed_user.status = 'active'
              AND listed_user.deleted_at IS NULL
              AND listed_profile.visibility_status = 'visible'
              AND listed_profile.face_photo_verified_at IS NOT NULL
              AND listed_ds.grid_visible = true
              AND listed_ds.incognito = false
              AND COALESCE(listed_risk.tier, 'clean') NOT IN ('friction', 'quarantine', 'terminate')
              AND (
                  listed_ds.visible_while_traveling = true
                  OR NOT EXISTS (
                      SELECT 1 FROM travel_locations listed_tl
                      WHERE listed_tl.user_id = listed_user.id
                        AND listed_tl.status = 'active'
                        AND listed_tl.active_until IS NULL
                        AND pynapli_travel_held(listed_tl.user_id)
                  )
              )
        )
        """.trimIndent()

    /**
     * Every participant of the check-in [checkIn] (a `tonight_venue_check_ins` alias) is there now: an
     * active account, photo-verified, not incognito, not risk-restricted, and a device-reported own cell
     * (never `travel` or `manual_city`) reported at or after the first placeholder and within the second
     * placeholder's metres of [venue] (a `tonight_venues` alias). Placeholders: fresh-since, radius.
     */
    fun everyParticipantPresent(
        checkIn: String,
        venue: String,
    ): String =
        """
        NOT EXISTS (
            SELECT 1
            FROM tonight_session_participants present_sp
            LEFT JOIN users present_user ON present_user.id = present_sp.user_id
            LEFT JOIN user_locations present_ul ON present_ul.user_id = present_sp.user_id
            LEFT JOIN profiles present_profile ON present_profile.user_id = present_sp.user_id
            LEFT JOIN discovery_settings present_ds ON present_ds.user_id = present_sp.user_id
            LEFT JOIN account_risk_states present_risk ON present_risk.user_id = present_sp.user_id
            WHERE present_sp.session_id = $checkIn.session_id
              AND (
                  present_user.id IS NULL
                  OR present_user.status <> 'active'
                  OR present_user.deleted_at IS NOT NULL
                  OR present_ul.user_id IS NULL
                  OR present_ul.location_source IN ('travel', 'manual_city')
                  OR present_ul.updated_at < ?
                  OR NOT ST_DWithin(present_ul.own_geom, $venue.geom, ?)
                  OR present_profile.face_photo_verified_at IS NULL
                  OR COALESCE(present_ds.incognito, false)
                  OR COALESCE(present_risk.tier, 'clean') IN ('friction', 'quarantine', 'terminate')
              )
        )
        """.trimIndent()
}
