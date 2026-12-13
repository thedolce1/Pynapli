package com.pynapli.server.account

import kotlinx.serialization.json.JsonArray
import java.util.UUID

/**
 * SEC-7 (#15): the data export's incoming activity (who viewed, liked or flirted with the member, requests,
 * matches) exactly as the app would show it to them: the Activity feed's own read, so incognito and hidden
 * viewers, blocks either way, "Hide from people you know", risk suppression, the 7-day Viewed Me window and
 * the plan's reveal limit all apply. A row the plan keeps locked is not in [rows] at all, so it carries no
 * identity; [moreLockedOnPlan] only says that such rows exist. Required by the archiver, so a dropped
 * wiring fails the build instead of exporting raw rows.
 */
fun interface IncomingActivityExport {
    suspend fun rowsFor(userId: UUID): IncomingActivityRows
}

data class IncomingActivityRows(
    val rows: JsonArray,
    val moreLockedOnPlan: Boolean,
)
