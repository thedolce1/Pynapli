package com.pynapli.server.tonight.venues

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion (inside the deletion transaction). Accounts are soft-deleted, so the suggestions
 * FK's ON DELETE SET NULL never fires: the member's undecided suggestions are deleted here (their own
 * free text), and any other row still naming them is detached. Closure reports hold only a keyed
 * token, never the member id; they are deleted when an admin decides the venue.
 */
internal fun Connection.eraseTonightVenueDataOf(userId: UUID) {
    prepareStatement("DELETE FROM tonight_venue_suggestions WHERE suggested_by_user_id = ? AND status = 'pending'").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
    prepareStatement("UPDATE tonight_venue_suggestions SET suggested_by_user_id = NULL WHERE suggested_by_user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
}
