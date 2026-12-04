package com.pynapli.server.tonight

/**
 * The one "playing tonight" rule for a member's card (PLAYING_TONIGHT_SPEC, T2): the Grid tile's moon
 * badge, the Grid "Playing tonight" filter and the Swipe card's pill (S2-4b) all use it, so a card
 * never shows a session its viewer could not see elsewhere.
 *
 * A live session is an active, unpaused one, or a planned one from its start, until it expires. Like
 * the Tonight feed, only a session on the map (`map_visible`) whose owner is on the Grid counts, and
 * only for a member who is on the Grid themselves: a session kept off the map, or a member visible on
 * Swipe alone, shows no badge anywhere. A verified-only session counts only when [viewerVerified] holds
 * (default: the viewer bound to its one `?` is photo-verified, `profiles.face_photo_verified_at`). The
 * feed's looking-for match is not part of the badge (PLAYING_TONIGHT_SPEC open item). Per viewer:
 * never inside a shared, cross-viewer rank window or pool.
 */
internal object TonightBadgeSql {
    /**
     * EXISTS over the member whose id is the SQL expression [userId]. [tag] prefixes this fragment's own
     * aliases. Takes exactly the bind parameters of [viewerVerified] (one `?::uuid` by default).
     */
    fun liveSessionVisible(
        userId: String,
        tag: String,
        viewerVerified: String = viewerFacePhotoVerified("${tag}_viewer"),
    ): String =
        "EXISTS (SELECT 1 FROM tonight_session_participants ${tag}_tsp " +
            "JOIN tonight_sessions ${tag}_ts ON ${tag}_ts.id = ${tag}_tsp.session_id " +
            "WHERE ${tag}_tsp.user_id = $userId " +
            "AND ((${tag}_ts.status = 'active' AND ${tag}_ts.paused_at IS NULL) " +
            "OR (${tag}_ts.status = 'scheduled' AND ${tag}_ts.starts_at <= now())) " +
            "AND ${tag}_ts.expires_at > now() " +
            "AND ${tag}_ts.map_visible = true " +
            "AND EXISTS (SELECT 1 FROM discovery_settings ${tag}_ds WHERE ${tag}_ds.user_id = $userId AND ${tag}_ds.grid_visible = true) " +
            "AND EXISTS (SELECT 1 FROM tonight_session_participants ${tag}_own " +
            "JOIN discovery_settings ${tag}_ods ON ${tag}_ods.user_id = ${tag}_own.user_id " +
            "WHERE ${tag}_own.session_id = ${tag}_ts.id AND ${tag}_own.role = 'owner' AND ${tag}_ods.grid_visible = true) " +
            "AND (${tag}_ts.verified_only = false OR $viewerVerified))"

    /** The viewer bound to its one `?::uuid` is photo-verified (the T2 verified-only gate). */
    fun viewerFacePhotoVerified(tag: String): String =
        "EXISTS (SELECT 1 FROM profiles $tag WHERE $tag.user_id = ?::uuid AND $tag.face_photo_verified_at IS NOT NULL)"
}
