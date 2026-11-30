package com.pynapli.server.safetycheckin

import java.sql.Connection
import java.util.UUID

/**
 * Account deletion (inside the deletion transaction): the member's nights, their sealed contact
 * addresses, links and unsent emails go at once (contacts' links answer "not available"), and so do
 * contacts' opt-outs from this member. Kept on purpose: `safety_global_opt_outs` (a contact's "never
 * email me", which names no member) and `safety_contact_reports` with their moderation rows (abuse
 * evidence, retained like other reports).
 */
internal fun Connection.deleteSafetyCheckInDataOf(userId: UUID) {
    prepareStatement("DELETE FROM safety_shares WHERE user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
    prepareStatement("DELETE FROM safety_contact_opt_outs WHERE user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
}
