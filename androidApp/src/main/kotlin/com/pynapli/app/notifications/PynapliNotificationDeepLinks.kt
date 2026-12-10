package com.pynapli.app.notifications

import android.content.Context
import android.content.Intent
import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.MainActivity
import com.pynapli.app.activity.ActivityTabUi

object PynapliNotificationDeepLinks {
    const val EXTRA_TARGET = "pynapli.deep_link.target"
    const val EXTRA_ACTIVITY_TAB = "pynapli.deep_link.activity_tab"
    const val EXTRA_ACTIVITY_EVENT_ID = "pynapli.deep_link.activity_event_id"
    const val EXTRA_CONVERSATION_ID = "pynapli.deep_link.conversation_id"
    const val EXTRA_OPEN_ACTOR_PROFILE = "pynapli.deep_link.open_actor_profile"

    /** The tap Intent for a push's data map; the mapping itself is [PushNotificationRules.deepLinkFor]. */
    fun intentForNotification(
        context: Context,
        data: Map<String, String>,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putDeepLink(PushNotificationRules.deepLinkFor(data))
        }

    /**
     * AC-6 (A4) fallback: a notification the system drew from an older server's notification block
     * launches the app with the raw FCM data as extras (`kind`, `payload`, ...) and no [EXTRA_TARGET].
     * When that is what [intent] holds, its deep-link extras are filled in from them, in place, and true
     * is returned. A plain launcher start (no `kind` extra) is left alone.
     */
    fun adoptRawPushExtras(intent: Intent): Boolean {
        if (targetFromIntent(intent) != null) return false
        val extras = intent.extras ?: return false
        val raw =
            buildMap {
                for (key in extras.keySet()) {
                    // Only the string data keys FCM copies over; google.* and other extras are skipped.
                    intent.getStringExtra(key)?.let { put(key, it) }
                }
            }
        val link = PushNotificationRules.deepLinkFromRawExtras(raw) ?: return false
        intent.putDeepLink(link)
        return true
    }

    private fun Intent.putDeepLink(link: PushDeepLink) {
        putExtra(EXTRA_TARGET, link.target)
        link.activityTab?.let { putExtra(EXTRA_ACTIVITY_TAB, it) }
        link.activityEventId?.let { putExtra(EXTRA_ACTIVITY_EVENT_ID, it) }
        link.conversationId?.let { putExtra(EXTRA_CONVERSATION_ID, it) }
        link.openActorUserId?.let { putExtra(EXTRA_OPEN_ACTOR_PROFILE, it) }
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
}
