package com.pynapli.app.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.pynapli.app.R

/**
 * Draws every Android push. AC-6 (A4): the server sends Android pushes data-only and HIGH, so this runs
 * whether the app is in front, backgrounded or killed, and it alone decides the channel, the icon, the
 * copy (discreet alias included) and the deep-link target. Nothing here logs the payload.
 */
class PynapliFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        AndroidPushRegistrationStore(applicationContext).clear()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (!mayDraw(message.data)) return
        // MC-5 (M22): a message is posted under its chat's tag with one fixed id, so two chats show two entries, a
        // chat's newer push replaces its older one, and opening the chat clears it (AndroidMessageNotificationTray).
        val messageTag = PushNotificationRules.trayTagFor(message.data)
        draw(
            data = message.data,
            messageTag = messageTag,
            fallbackKey = message.data["notificationId"] ?: message.messageId ?: message.sentTime.toString(),
            legacyTitle = message.notification?.title,
            legacyBody = message.notification?.body,
        )
    }

    /**
     * MC-5: FCM deleted pushes it held for this device (more than 100 waited while it was offline, or it stayed offline
     * about a month). Which ones is unknown, so one kind-neutral "New notifications" entry opens the Messages tab, under
     * one fixed tag a second drop replaces, reading any chat clears, and sign-out clears. Gated like every push (it is
     * skipped while the app is in front). Untested here: androidApp has no test source set; the data, tag and copy are
     * PushNotificationRules' (PushNotificationRulesTest).
     */
    override fun onDeletedMessages() {
        val data = PushNotificationRules.missedNotificationsData()
        if (!mayDraw(data)) return
        draw(
            data = data,
            messageTag = PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG,
            fallbackKey = PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG,
        )
    }

    /** Whether a push with [data] may be drawn at all: permission, a signed-in registration, not banner-covered. */
    private fun mayDraw(data: Map<String, String>): Boolean {
        if (!canShowNotifications()) return false
        // SEC-7 (#6, defence in depth): only while this install holds a registration made by a signed-in
        // session. Signing out forgets it (PushRegistrationCoordinator), so a push that still reaches a
        // signed-out phone (a lost unregister, a server bug) is never drawn for whoever holds it.
        if (AndroidPushRegistrationStore(applicationContext).currentSnapshot() == null) return false
        // A24: the in-app banner already announces social and Activity pushes while the app is in front
        // (but not in the first seconds after a resume, when the banner stays quiet).
        return !PushNotificationRules.suppressWhileForeground(
            kind = data["kind"],
            foregroundSinceMillis = AppForegroundSignal.foregroundSinceElapsedMillis,
            nowMillis = SystemClock.elapsedRealtime(),
            data = data,
        )
    }

    private fun draw(
        data: Map<String, String>,
        messageTag: String?,
        fallbackKey: String,
        legacyTitle: String? = null,
        legacyBody: String? = null,
    ) {
        val kind = data["kind"]
        val notificationManager = getSystemService(NotificationManager::class.java)
        PynapliNotificationChannels.ensure(this)

        val launchIntent =
            PynapliNotificationDeepLinks.intentForNotification(
                context = this,
                data = data,
            )
        // A PendingIntent's identity ignores extras, so each chat keeps its own request code: one shared code would
        // make every message entry open the last chat.
        val requestCode = (messageTag ?: fallbackKey).hashCode()
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                requestCode,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val discreetLabel = discreetAliasLabel()
        val copy =
            PushNotificationRules.copyFor(
                data = data,
                legacyTitle = legacyTitle,
                legacyBody = legacyBody,
                discreetLabel = discreetLabel,
            )
        val builder =
            notificationBuilder()
                .setSmallIcon(if (discreetLabel != null) R.drawable.ic_notification_discreet else R.drawable.ic_notification)
                .setContentTitle(copy.title)
                .setContentText(copy.body)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_SOCIAL)
        // Safety check-in reminder: a one-tap "I'm OK" that opens the app and checks in. Android pushes are
        // data-only (AC-6), so this action is there whether the app is in front, backgrounded or killed.
        // An action tap does not auto-cancel, so the reminder is posted under a tag and MainActivity clears it
        // (and every other own check-in reminder) once the check-in succeeds.
        val offersImOk = PynapliNotificationDeepLinks.offersImOk(kind)
        if (offersImOk) {
            val imOk =
                PendingIntent.getActivity(
                    this,
                    requestCode + 1,
                    PynapliNotificationDeepLinks.imOkIntent(this, notificationId = requestCode),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(Notification.Action.Builder(null, "I'm OK", imOk).build())
        }
        val notification = builder.build()

        when {
            offersImOk -> notificationManager.notify(PynapliNotificationDeepLinks.SAFETY_SELF_TAG, requestCode, notification)
            messageTag != null -> notificationManager.notify(messageTag, AndroidMessageNotificationTray.MESSAGE_TRAY_ID, notification)
            else -> notificationManager.notify(null, requestCode, notification)
        }
    }

    private fun notificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, PynapliNotificationChannels.SOCIAL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_DEFAULT)
        }

    /**
     * The discreet launcher alias's label ("Calculator") when the member has switched to it, else null.
     * Read from PackageManager, the alias switch's own source of truth (MainActivity.applyLauncherIcon),
     * so it holds in a cold process woken only for this push. DEPRECATION: getActivityInfo(ComponentName, Int)
     * is deprecated on API 33 for the flags overload, which minSdk 23 lacks.
     */
    @Suppress("DEPRECATION")
    private fun discreetAliasLabel(): String? {
        val alias = ComponentName(this, "$packageName.DiscreetLauncherAlias")
        val enabled =
            runCatching {
                packageManager.getComponentEnabledSetting(alias) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }.getOrDefault(false)
        if (!enabled) return null
        val label = runCatching { packageManager.getActivityInfo(alias, 0).loadLabel(packageManager).toString() }.getOrNull()
        return label?.takeIf { it.isNotBlank() } ?: DISCREET_FALLBACK_LABEL
    }

    private fun canShowNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private companion object {
        /** Matches the DiscreetLauncherAlias label in the manifest. */
        const val DISCREET_FALLBACK_LABEL = "Calculator"
    }
}
