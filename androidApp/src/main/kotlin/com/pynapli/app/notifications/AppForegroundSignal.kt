package com.pynapli.app.notifications

/**
 * AC-6 (A24): whether MainActivity is started, for PynapliFirebaseMessagingService, which can't reach
 * the activity-owned AndroidAppGraph. Set in the same onStart/onStop lines as
 * AndroidAppGraph.appInForeground, which is also the window the in-app banner and realtime sockets run
 * in. A cold process (a push to a killed app) starts false, so those pushes always draw.
 */
object AppForegroundSignal {
    @Volatile
    var inForeground: Boolean = false
}
