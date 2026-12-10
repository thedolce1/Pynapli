package com.pynapli.app.notifications

/**
 * AC-6 (A24): when MainActivity last started, for PynapliFirebaseMessagingService, which can't reach
 * the activity-owned AndroidAppGraph. Set in the same onStart/onStop lines as
 * AndroidAppGraph.appInForeground, which is also the window the in-app banner and realtime sockets run
 * in. One field, not a flag plus a time, so the FCM thread never reads a torn pair.
 *
 * [foregroundSinceElapsedMillis] is SystemClock.elapsedRealtime() at onStart, null while stopped. A cold
 * process (a push to a killed app) starts null, so those pushes always draw. The service hands it to
 * PushNotificationRules.suppressWhileForeground, which still draws banner kinds for
 * PushNotificationRules.FOREGROUND_GRACE_MILLIS after the resume (the banner's own quiet window).
 */
object AppForegroundSignal {
    @Volatile
    var foregroundSinceElapsedMillis: Long? = null
}
