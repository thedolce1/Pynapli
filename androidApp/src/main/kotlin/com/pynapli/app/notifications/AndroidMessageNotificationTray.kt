package com.pynapli.app.notifications

import android.app.NotificationManager
import android.content.Context

/**
 * MC-5 (M22): clears one chat's message notification from the tray. PynapliFirebaseMessagingService posts every
 * message push under the chat's tag ([PushNotificationRules.messageTrayTag]) and [MESSAGE_TRAY_ID], so cancelling that
 * pair removes exactly that chat's entry, whoever reads it (this device's open chat, or the chat ending).
 */
class AndroidMessageNotificationTray(
    context: Context,
) : MessageNotificationTray {
    private val appContext = context.applicationContext

    override fun clear(conversationId: String) {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(PushNotificationRules.messageTrayTag(conversationId), MESSAGE_TRAY_ID) }
    }

    /** MC-5: cancels every active message entry (tag `message:*`), and nothing of the other kinds. */
    override fun clearAll() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.activeNotifications
                .filter { PushNotificationRules.isMessageTrayTag(it.tag) }
                .forEach { manager.cancel(it.tag, it.id) }
        }
    }

    companion object {
        /** The id every per-chat message notification is posted with; the tag tells the chats apart. */
        const val MESSAGE_TRAY_ID = 7_301
    }
}
