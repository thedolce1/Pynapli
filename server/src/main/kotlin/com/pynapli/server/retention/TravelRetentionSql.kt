package com.pynapli.server.retention

/**
 * SEC-7 (#12): removing Travel points, shared by the retention job (30 days after they ended) and account
 * deletion (all of the member's). Each statement takes the `WHERE` fragment (over alias `tl`) naming the
 * points it applies to, and [batched] adds a trailing `LIMIT ?` bind.
 *
 * A Travel point a Swipe like still points at is scrubbed, not deleted: the FK sets the like's
 * `travel_location_id` to NULL on delete, and a like with no Travel point counts as live forever
 * (SwipeLiveLikeSql), which would bring back a Travel-mode like that died 24 h after its trip. The
 * scrubbed row keeps only what that rule reads (status, active_until) and no place at all.
 */
internal object TravelRetentionSql {
    /**
     * SEC-7 review: clears the place a Psync session shows ("Las Vegas, Nevada") when it was dealt around one
     * of the points in [where]. The session row stays for the recap, so without this the city outlived the
     * point. Runs before [scrubReferencedPoints] / [deleteUnreferencedPoints], while the session still points
     * at the Travel point.
     */
    fun clearPsyncLocationLabels(
        where: String,
        batched: Boolean = false,
    ): String =
        """
        UPDATE psync_sessions
        SET location_label = NULL
        WHERE id IN (
            SELECT ps.id FROM psync_sessions ps
            JOIN travel_locations tl ON tl.id = ps.travel_location_id
            WHERE $where
              AND ps.location_label IS NOT NULL
            ${if (batched) "LIMIT ?" else ""}
        )
        """.trimIndent()

    /** Scrubs the place from the points in [where] that a like still references. */
    fun scrubReferencedPoints(
        where: String,
        batched: Boolean = false,
    ): String =
        """
        UPDATE travel_locations
        SET city = 'Travel',
            region = NULL,
            country = NULL,
            geom = ST_GeogFromText('SRID=4326;POINT(0 0)'),
            own_geom = NULL,
            location_scrubbed_at = now()
        WHERE id IN (
            SELECT tl.id FROM travel_locations tl
            WHERE $where
              AND tl.location_scrubbed_at IS NULL
              AND EXISTS (SELECT 1 FROM swipe_actions sa WHERE sa.travel_location_id = tl.id)
            ${if (batched) "LIMIT ?" else ""}
        )
        """.trimIndent()

    /** Deletes the points in [where] that no like references. */
    fun deleteUnreferencedPoints(
        where: String,
        batched: Boolean = false,
    ): String =
        """
        DELETE FROM travel_locations
        WHERE id IN (
            SELECT tl.id FROM travel_locations tl
            WHERE $where
              AND NOT EXISTS (SELECT 1 FROM swipe_actions sa WHERE sa.travel_location_id = tl.id)
            ${if (batched) "LIMIT ?" else ""}
        )
        """.trimIndent()

    /** A Travel point that ended more than the bound number of seconds ago (never the live one). */
    const val ENDED_BEFORE_GRACE =
        "tl.active_until IS NOT NULL AND tl.active_until < now() - make_interval(secs => ?)"
}
