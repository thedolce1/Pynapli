package com.pynapli.server.tonight.venues

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion (inside the deletion transaction). Accounts are soft-deleted, so the suggestions
 * FK's ON DELETE SET NULL never fires: the member's undecided suggestions are deleted here (their own
 * free text), and any other row still naming them is detached.
 *
 * Closure reports hold only a keyed token, never the member id. With [reportTokens] (K3) the member's
 * token is recomputed for every venue that has reports, and their reports are deleted with the
 * venue's count decremented. Without the key (tools, older tests) the reports are left to the 90-day
 * sweep.
 */
internal fun Connection.eraseTonightVenueDataOf(
    userId: UUID,
    reportTokens: TonightVenueReportTokens?,
) {
    prepareStatement("DELETE FROM tonight_venue_suggestions WHERE suggested_by_user_id = ? AND status = 'pending'").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
    prepareStatement("UPDATE tonight_venue_suggestions SET suggested_by_user_id = NULL WHERE suggested_by_user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
    val tokens = reportTokens ?: return
    val venueIds =
        prepareStatement("SELECT DISTINCT venue_id FROM tonight_venue_closure_reports").use { statement ->
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }
    venueIds.forEach { venueId ->
        val deleted =
            prepareStatement("DELETE FROM tonight_venue_closure_reports WHERE venue_id = ? AND reporter_token = ?").use { statement ->
                statement.setObject(1, venueId)
                statement.setString(2, tokens.reporterToken(userId, venueId))
                statement.executeUpdate()
            }
        if (deleted > 0) {
            prepareStatement(
                "UPDATE tonight_venues SET closed_report_count = GREATEST(0, closed_report_count - ?) WHERE id = ?",
            ).use { statement ->
                statement.setInt(1, deleted)
                statement.setObject(2, venueId)
                statement.executeUpdate()
            }
        }
    }
}
