package com.pynapli.server.tonight.checkin

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion (inside the deletion transaction): any venue check-in on a session the member takes
 * part in, or that they made, is deleted at once. (Ending their sessions in the same transaction would
 * drop it too, through V141's trigger; this does not rely on that.)
 */
internal fun Connection.deleteTonightCheckInsOf(userId: UUID) {
    prepareStatement(
        """
        DELETE FROM tonight_venue_check_ins ci
        WHERE ci.owner_user_id = ?
           OR EXISTS (
               SELECT 1 FROM tonight_session_participants p
               WHERE p.session_id = ci.session_id AND p.user_id = ?
           )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.executeUpdate()
    }
}

/**
 * A real gender change (S2-4c, GenderChangeConsequences), inside its transaction and BEFORE it ends the
 * member's live sessions: the check-in on each session it is about to end (one the member takes part in
 * that is proposed, scheduled or active) is deleted. Nothing else: a check-in on any other session,
 * someone else's included, is untouched (unlike [deleteTonightCheckInsOf], which is for account
 * deletion). V141's trigger would drop these with the status change; this does not rely on that.
 */
internal fun Connection.deleteTonightCheckInsOnLiveSessionsOf(userId: UUID) {
    prepareStatement(
        """
        DELETE FROM tonight_venue_check_ins ci
        WHERE ci.session_id IN (
            SELECT s.id
            FROM tonight_sessions s
            JOIN tonight_session_participants p ON p.session_id = s.id
            WHERE p.user_id = ?
              AND s.status IN ('proposed', 'scheduled', 'active')
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
}

/**
 * The data export's only venue section: the member's CURRENT check-in, if any (venue name, city and
 * times). There is nothing older to export: a check-in is deleted when it ends.
 */
internal const val TONIGHT_CHECK_IN_EXPORT_SQL =
    """
    SELECT v.name AS venue_name,
           v.city_name AS venue_city,
           ci.status,
           ci.checked_in_at,
           ci.visible_from,
           ci.hard_expires_at,
           ci.share_venue_with_partner,
           'deleted when you check out' AS retention
    FROM tonight_venue_check_ins ci
    JOIN tonight_venues v ON v.id = ci.venue_id
    WHERE ci.session_id IN (SELECT p.session_id FROM tonight_session_participants p WHERE p.user_id = ?)
    """
