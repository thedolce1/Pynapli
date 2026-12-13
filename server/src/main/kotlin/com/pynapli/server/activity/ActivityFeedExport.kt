package com.pynapli.server.activity

import com.pynapli.server.account.IncomingActivityExport
import com.pynapli.server.account.IncomingActivityRows
import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * SEC-7 (#15): [IncomingActivityExport] read through the Activity feed itself ([ActivityService.listActivity]),
 * every tab, every page, so the export holds exactly the rows (and only the identities) the member's app
 * shows them. Each tab has its own reveal window in the app, so the export is the union of the tabs.
 * Fields are listed one by one: never a photo URL, a distance, presence or an internal session id.
 */
class ActivityFeedExport(
    private val activityService: ActivityService,
) : IncomingActivityExport {
    override suspend fun rowsFor(userId: UUID): IncomingActivityRows {
        val byId = LinkedHashMap<String, ActivityEventDto>()
        var moreLocked = false
        for (tab in ActivityFeedTab.entries) {
            var cursor: String? = null
            var pages = 0
            do {
                val page = activityService.listActivity(userId, limit = ACTIVITY_MAX_LIMIT, tabText = tab.value, cursorText = cursor)
                page.items.forEach { item -> byId.putIfAbsent(item.eventId, item) }
                moreLocked = moreLocked || page.hasGated
                cursor = page.nextCursor
                pages += 1
            } while (cursor != null && pages < MAX_PAGES_PER_TAB)
        }
        val rows = byId.values.sortedBy { it.occurredAt }.map { it.toExportRow() }
        return IncomingActivityRows(rows = JsonArray(rows), moreLockedOnPlan = moreLocked)
    }

    private fun ActivityEventDto.toExportRow() =
        buildJsonObject {
            put("type", type)
            put("actor_user_id", actorUserId)
            put("actor_display_name", actorDisplayName)
            put("pair_user_id", pairUserId)
            put("pair_display_name", pairDisplayName)
            put("count", count)
            put("occurred_at", occurredAt)
            put("note_text", noteText)
            put("album_request_status", albumRequestStatus)
            put("source", source)
        }

    private companion object {
        // Retention keeps at most 90 days of interest rows; this only bounds a runaway cursor.
        const val MAX_PAGES_PER_TAB = 200
    }
}
