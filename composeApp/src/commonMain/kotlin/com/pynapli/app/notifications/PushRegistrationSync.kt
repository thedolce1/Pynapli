package com.pynapli.app.notifications

import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/** True when the user wants at least one kind of push (messages, matches, activity). */
val AppSettings.anyPushCategoryEnabled: Boolean
    get() = messageNotifications || matchNotifications || activityNotifications

/**
 * When the device's push registration must follow the user: on sign-in/out, on every notification
 * setting change, and on demand (each app foreground, after the OS permission dialog). The platform
 * shell owns only the OS pieces: the token provider inside [coordinator] and the permission dialog.
 * Previously this lived in Android's MainActivity, which iOS would have had to copy.
 */
class PushRegistrationSync(
    private val coordinator: PushRegistrationCoordinator,
    private val authStateHolder: AuthStateHolder,
    private val appSettingsStateHolder: AppSettingsStateHolder,
    /**
     * True once the moment to ask has come ([NotificationAskTiming]: after the first Grid, not during
     * sign-up). Always true by default, for a shell that has no such timing.
     */
    private val askMomentReached: Flow<Boolean> = flowOf(true),
) {
    /** Re-registers whenever the signed-in user or the settings change. Runs until cancelled. */
    suspend fun followSessionAndSettings() {
        combine(authStateHolder.state, appSettingsStateHolder.state) { auth, settings ->
            Triple(auth.session?.userId, auth.isCheckingSession, settings.settings)
        }.distinctUntilChanged()
            .collectLatest { (userId, checkingSession, settings) ->
                // SEC-7 (#7): signed out for real (not the cold-start moment before the stored session is
                // restored): the next sign-in must register again and rebind the device to its new session.
                if (userId == null && !checkingSession) coordinator.forgetRegistration()
                coordinator.syncAuthenticatedDevice(userId, settings)
            }
    }

    /**
     * One sync with the current state. Call on every foreground: a rotated FCM token clears the stored
     * fingerprint but changes neither the user nor the settings, so [followSessionAndSettings] alone
     * would leave the server holding a dead token. Fingerprint-guarded, so a no-op when nothing changed.
     */
    suspend fun syncNow() {
        coordinator.syncAuthenticatedDevice(
            userId =
                authStateHolder.state.value.session
                    ?.userId,
            settings = appSettingsStateHolder.state.value.settings,
        )
    }

    /**
     * True while the user is signed in with at least one push category on and the ask moment has come
     * (never on the sign-up Location step, which is authenticated too): the moment it's worth asking
     * the OS for notification permission. The shell decides whether its OS needs a prompt at all.
     */
    val notificationPermissionWanted: Flow<Boolean> =
        combine(authStateHolder.state, appSettingsStateHolder.state, askMomentReached) { auth, settings, moment ->
            auth.authenticated && settings.settings.anyPushCategoryEnabled && moment
        }.distinctUntilChanged()
}
