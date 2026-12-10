package com.pynapli.app.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * The app's one notification channel. Created at Application start (AC-6) as well as before each push is
 * drawn, so the manifest's `default_notification_channel_id` always names a channel that exists: a push
 * the FCM SDK draws itself (an older server's notification block) then lands here, not in FCM's
 * fallback "Miscellaneous" channel.
 */
object PynapliNotificationChannels {
    /** Keep in step with `com.google.firebase.messaging.default_notification_channel_id` in the manifest. */
    const val SOCIAL = "pynapli_social"

    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SOCIAL) != null) return
        val channel =
            NotificationChannel(
                SOCIAL,
                "Activity and messages",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Social activity, matches, and message notifications"
            }
        manager.createNotificationChannel(channel)
    }
}
