package com.pynapli.app.notifications

import android.content.Context
import android.content.Intent
import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.MainActivity
import com.pynapli.app.activity.ActivityTabUi
import org.json.JSONObject

object PynapliNotificationDeepLinks {
    const val EXTRA_TARGET = "pynapli.deep_link.target"
    const val EXTRA_ACTIVITY_TAB = "pynapli.deep_link.activity_tab"
    const val EXTRA_ACTIVITY_EVENT_ID = "pynapli.deep_link.activity_event_id"
    const val EXTRA_CONVERSATION_ID = "pynapli.deep_link.conversation_id"
    const val EXTRA_OPEN_ACTOR_PROFILE = "pynapli.deep_link.open_actor_profile"

    fun intentForNotification(
        context: Context,
        data: Map<String, String>,
    ): Intent {
        val payload = data["payload"].orEmpty().toJsonMap()
        val kind = data["kind"] ?: payload["kind"]
        // Matches open in Messages (new-matches rail). Pushes queued before the server switched match
        // pushes to the messages target still say target=activity, activityTab=matches.
        val target = if (kind == "match") AppDeepLinkStateHolder.TARGET_MESSAGES else data["target"] ?: payload["target"] ?: targetForKind(kind)
        val activityTab = data["activityTab"] ?: payload["activityTab"] ?: activityTabForKind(kind)
        val activityEventId = data["activityEventId"] ?: payload["activityEventId"]
        val conversationId =
            data["conversationId"]
                ?: payload["conversationId"]
                ?: if (kind == "message") data["subjectId"] else null

        return Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_TARGET, target)
            activityTab?.let { putExtra(EXTRA_ACTIVITY_TAB, it) }
            activityEventId?.let { putExtra(EXTRA_ACTIVITY_EVENT_ID, it) }
            conversationId?.let { putExtra(EXTRA_CONVERSATION_ID, it) }
            // "X shared their private album" opens their profile with the album ready to view.
            if (kind == "album_granted") (data["ownerUserId"] ?: payload["ownerUserId"])?.let { putExtra(EXTRA_OPEN_ACTOR_PROFILE, it) }
        }
    }

    /**
     * The "I'm OK" action on the member's own check-in reminder: opens the app on the safety sheet and
     * checks in. Only these two kinds carry it (a partner's notification is about someone else).
     */
    fun imOkIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_TARGET, AppDeepLinkStateHolder.TARGET_SAFETY_OK)
        }

    fun offersImOk(kind: String?): Boolean = kind == "safety_check_in_due" || kind == "safety_overdue_self"

    fun actorProfileToOpen(intent: Intent): String? = intent.getStringExtra(EXTRA_OPEN_ACTOR_PROFILE)

    fun targetFromIntent(intent: Intent): String? = intent.getStringExtra(EXTRA_TARGET)

    fun activityTabFromIntent(intent: Intent): ActivityTabUi? =
        when (intent.getStringExtra(EXTRA_ACTIVITY_TAB)) {
            ActivityTabUi.Views.apiValue -> ActivityTabUi.Views
            ActivityTabUi.Flirts.apiValue -> ActivityTabUi.Flirts
            ActivityTabUi.Requests.apiValue -> ActivityTabUi.Requests
            else -> null
        }

    fun activityEventIdFromIntent(intent: Intent): String? = intent.getStringExtra(EXTRA_ACTIVITY_EVENT_ID)

    fun conversationIdFromIntent(intent: Intent): String? = intent.getStringExtra(EXTRA_CONVERSATION_ID)

    fun targetForKind(kind: String?): String =
        when (kind) {
            // Matches now open in Messages (new-matches rail), not Activity.
            "message",
            "match",
            -> AppDeepLinkStateHolder.TARGET_MESSAGES
            "flirt",
            "like",
            "pineapple_like",
            "profile_view",
            "album_request",
            "partner_chat_invite",
            -> AppDeepLinkStateHolder.TARGET_ACTIVITY
            // Pushes queued before the server sent an explicit target still land in the right place.
            "tonight_invite",
            "tonight_reminder",
            "tonight_accepted",
            "tonight_declined",
            "tonight_ended",
            "tonight_check_in_proposed",
            "tonight_check_in_declined",
            -> AppDeepLinkStateHolder.TARGET_TONIGHT
            // P-3: the session pushes carry target=psync too; this is only the fallback.
            "psync_invite",
            "psync_deck_ready",
            "psync_partner_finished",
            "psync_results",
            -> AppDeepLinkStateHolder.TARGET_PSYNC
            // Safety check-in: Playing Tonight with the safety sheet open.
            "safety_check_in_due",
            "safety_overdue_self",
            "safety_partner_shared",
            "safety_partner_overdue",
            "safety_partner_ok",
            -> AppDeepLinkStateHolder.TARGET_SAFETY
            // Link invites are answered in the linked-partner panel; they never appear in Activity.
            "profile_link_invite",
            "profile_link_accepted",
            -> AppDeepLinkStateHolder.TARGET_PARTNER
            else -> AppDeepLinkStateHolder.TARGET_ACTIVITY
        }

    fun activityTabForKind(kind: String?): String? =
        when (kind) {
            "profile_view" -> ActivityTabUi.Views.apiValue
            // S2-6a: likes and Pineapple Likes land in the Flirts tab (Likes You).
            "flirt", "like", "pineapple_like" -> ActivityTabUi.Flirts.apiValue
            "album_request",
            "album_granted",
            "partner_chat_invite",
            "psync_invite",
            -> ActivityTabUi.Requests.apiValue
            else -> null
        }

    private fun String.toJsonMap(): Map<String, String> =
        runCatching {
            val json = JSONObject(this)
            buildMap {
                json.keys().forEach { key ->
                    put(key, json.optString(key))
                }
            }
        }.getOrDefault(emptyMap())
}
