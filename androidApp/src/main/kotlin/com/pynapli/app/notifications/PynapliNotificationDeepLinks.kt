package com.pynapli.app.notifications

import android.app.NotificationManager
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
    const val EXTRA_NOTIFICATION_ID = "pynapli.deep_link.notification_id"

    /** Tag the member's own check-in reminders (the "I'm OK" kinds) are posted under, so they can be cleared. */
    const val SAFETY_SELF_TAG = "pynapli.safety_self"

    /**
     * The tap Intent for a push's data map; the mapping itself is [PushNotificationRules.deepLinkFor]. It
     * addresses MainActivity directly (never a launcher alias): see [deepLinkForLaunch].
     */
    fun intentForNotification(
        context: Context,
        data: Map<String, String>,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putDeepLink(PushNotificationRules.deepLinkFor(data))
        }

    /**
     * The "I'm OK" action on the member's own check-in reminder: opens the app on the safety sheet and
     * checks in. Only these two kinds carry it (a partner's notification is about someone else).
     * [notificationId] is the reminder's own id, cleared once the check-in succeeds. It addresses
     * MainActivity directly (never a launcher alias): see [deepLinkForLaunch].
     */
    fun imOkIntent(
        context: Context,
        notificationId: Int,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_TARGET, AppDeepLinkStateHolder.TARGET_SAFETY_OK)
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
        }

    fun offersImOk(kind: String?): Boolean = kind == "safety_check_in_due" || kind == "safety_overdue_self"

    /**
     * Where a launch of MainActivity should land, or null for none.
     *
     * MainActivity is exported=false, so only this app's own PendingIntents ([intentForNotification],
     * [imOkIntent]) can address it by name. Other apps can only start the exported launcher aliases, and an
     * alias launch keeps the alias's ComponentName in the Intent. So our `pynapli.deep_link.*` extras are
     * honoured only when the Intent names MainActivity itself; on an alias launch they are ignored, whoever
     * set them.
     *
     * An alias launch may still be a tap on a notification the system drew from an older server's
     * notification block (the FCM SDK uses the package's launch Intent) and carry the raw FCM data. That
     * fallback is navigation only: [PushNotificationRules.deepLinkFromRawExtras] reads `kind` alone, never
     * a target, id or the "I'm OK" action.
     */
    fun deepLinkForLaunch(intent: Intent): PushDeepLink? {
        if (intent.component?.className == MainActivity::class.java.name) {
            val target = intent.getStringExtra(EXTRA_TARGET) ?: return null
            return PushDeepLink(
                target = target,
                activityTab = intent.getStringExtra(EXTRA_ACTIVITY_TAB),
                activityEventId = intent.getStringExtra(EXTRA_ACTIVITY_EVENT_ID),
                conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID),
                openActorUserId = intent.getStringExtra(EXTRA_OPEN_ACTOR_PROFILE),
            )
        }
        // A foreign Bundle can fail to unparcel; read the one key we use and nothing else.
        val kind = runCatching { intent.getStringExtra("kind") }.getOrNull() ?: return null
        return PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to kind))
    }

    /** The id of the reminder an own "I'm OK" tap came from, or null. Only trusted for a MainActivity Intent. */
    fun notificationIdFromIntent(intent: Intent): Int? =
        if (intent.component?.className == MainActivity::class.java.name && intent.hasExtra(EXTRA_NOTIFICATION_ID)) {
            intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        } else {
            null
        }

    /**
     * Clears the member's own check-in reminders (due and overdue) from the shade, [notificationId] first:
     * after a successful check-in they are stale, and an action tap never auto-cancels.
     */
    fun cancelOwnCheckInReminders(
        context: Context,
        notificationId: Int? = null,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        notificationId?.let { manager.cancel(SAFETY_SELF_TAG, it) }
        runCatching {
            manager.activeNotifications
                .filter { it.tag == SAFETY_SELF_TAG }
                .forEach { manager.cancel(SAFETY_SELF_TAG, it.id) }
        }
    }

    fun activityTabFor(apiValue: String?): ActivityTabUi? =
        when (apiValue) {
            ActivityTabUi.Views.apiValue -> ActivityTabUi.Views
            ActivityTabUi.Flirts.apiValue -> ActivityTabUi.Flirts
            ActivityTabUi.Requests.apiValue -> ActivityTabUi.Requests
            else -> null
        }

    private fun Intent.putDeepLink(link: PushDeepLink) {
        putExtra(EXTRA_TARGET, link.target)
        link.activityTab?.let { putExtra(EXTRA_ACTIVITY_TAB, it) }
        link.activityEventId?.let { putExtra(EXTRA_ACTIVITY_EVENT_ID, it) }
        link.conversationId?.let { putExtra(EXTRA_CONVERSATION_ID, it) }
        link.openActorUserId?.let { putExtra(EXTRA_OPEN_ACTOR_PROFILE, it) }
    }
}
