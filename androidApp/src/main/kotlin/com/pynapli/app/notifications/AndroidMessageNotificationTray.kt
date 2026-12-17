package com.pynapli.app.notifications

import android.app.NotificationManager
import android.content.Context

/**
 * MC-5 (M22): the Android tray. PynapliFirebaseMessagingService posts every message push under the chat's tag
 * ([PushNotificationRules.messageTrayTag]) and [MESSAGE_TRAY_ID], so cancelling that pair removes exactly that chat's
 * entry, whoever reads it (this device's open chat, or the chat ending). The missed-notifications entry shares the id
 * under its own tag.
 */
class AndroidMessageNotificationTray(
    context: Context,
) : MessageNotificationTray {
    private val appContext = context.applicationContext

    override fun clear(conversationId: String) {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.cancel(PushNotificationRules.messageTrayTag(conversationId), MESSAGE_TRAY_ID)
            manager.cancel(PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG, MESSAGE_TRAY_ID)
        }
    }

    /** MC-5: sign-out cancels every notification this app posted, whatever its kind, tag or id. */
    override fun clearAccountNotifications() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancelAll() }
    }

    companion object {
        /** The id every tagged tray entry is posted with (each chat's, and the missed one); the tag tells them apart. */
        const val MESSAGE_TRAY_ID = 7_301
    }
}
