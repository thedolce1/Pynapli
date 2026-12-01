package com.pynapli.server.safetycheckin

import java.sql.Connection
import java.util.UUID

/** Account deletion (inside the deletion transaction): the member's nights go at once. */
internal fun Connection.deleteSafetyCheckInDataOf(userId: UUID) {
    prepareStatement("DELETE FROM safety_shares WHERE user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeUpdate()
    }
}
