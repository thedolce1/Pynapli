package com.pynapli.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.pynapli.app.appcheck.AndroidFirebaseAppCheckTokenProvider
import com.pynapli.app.appsettings.ApiNotificationPreferencesGateway
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.appsettings.LocalAppSettingsRepository
import com.pynapli.app.appsettings.ServerBackedAppSettingsRepository
import com.pynapli.app.auth.AndroidGoogleSignInProvider
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.auth.DevLoginCredentials
import com.pynapli.app.billing.AndroidPlayBillingPurchaseGateway
import com.pynapli.app.debug.DebugQaFlags
import com.pynapli.app.grid.SqlDelightGridSnapshotStore
import com.pynapli.app.grid.sqlDelightGridFilterStore
import com.pynapli.app.media.PickedMediaRouter
import com.pynapli.app.notifications.AndroidFirebasePushTokenProvider
import com.pynapli.app.notifications.AndroidMessageNotificationTray
import com.pynapli.app.notifications.AndroidPushRegistrationStore
import com.pynapli.app.notifications.ApiPushDeviceRegistrationRepository
import com.pynapli.app.notifications.NotificationAskTiming
import com.pynapli.app.notifications.PushRegistrationCoordinator
import com.pynapli.app.notifications.PushRegistrationSync
import com.pynapli.app.onboarding.ApiOnboardingProfileRepository
import com.pynapli.app.onboarding.OnboardingStateHolder
import com.pynapli.app.store.DevStorePurchaseGateway
import com.pynapli.app.store.StorePurchaseGateway
import com.pynapli.app.swipe.ApiSwipeRepository
import com.pynapli.app.swipe.DebugFaultInjectingSwipeRepository
import com.pynapli.app.swipe.SqlDelightSwipeActionQueueStore
import com.pynapli.app.swipe.sqlDelightSwipeFilterStore
import com.pynapli.shared.auth.AuthRepository
import com.pynapli.shared.auth.SessionInvalidationBus
import com.pynapli.shared.auth.SessionMutationLock
import com.pynapli.shared.auth.SqlDelightSessionStore
import com.pynapli.shared.auth.StoredSessionRefresher
import com.pynapli.shared.network.KtorPynapliApiClient
import com.pynapli.shared.network.SessionRefresherHolder
import com.pynapli.shared.network.androidRealtimeStreams
import com.pynapli.shared.settings.SqlDelightAppSettingsStore
import com.pynapli.shared.settings.SqlDelightOnboardingProgressStore
import com.pynapli.shared.settings.SqlDelightPendingSignupStore
import com.pynapli.shared.settings.SqlDelightUnderageStopStore
import com.pynapli.shared.settings.deleteRetiredLocationConsentKeys
import com.pynapli.shared.storage.AndroidPynapliDatabaseFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.util.Locale
import java.util.TimeZone

class AndroidAppGraph(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val database = AndroidPynapliDatabaseFactory(context.applicationContext).createDatabase()
    private val sessionStore = SqlDelightSessionStore(database)
    private val pynapliConfig = AndroidRuntimeConfig.pynapliConfig

    // The HTTP client needs a refresher to recover from the 15-minute access-token TTL, but the
    // refresher needs the client to call /v1/auth/refresh. The holder breaks that cycle: install it
    // now, point it at the real implementation once the client exists.
    private val sessionRefresher = SessionRefresherHolder()

    // Terminal mid-session invalidation (revoked session / suspended account) flows from the
    // refresher to the auth state holder through this bus, dropping the app back to sign-in.
    private val sessionInvalidationBus = SessionInvalidationBus()

    // One lock for this store, shared by the refresher and AuthRepository: sign-out waits for a
    // refresh in flight rather than being overwritten by it.
    private val sessionLock = SessionMutationLock()
    private val apiClient =
        KtorPynapliApiClient(
            config = pynapliConfig,
            accessTokenProvider = sessionStore,
            appCheckTokenProvider = AndroidFirebaseAppCheckTokenProvider(appContext),
            sessionRefresher = sessionRefresher,
        ).also { client ->
            sessionRefresher.delegate =
                StoredSessionRefresher(
                    authApi = client,
                    sessionStore = sessionStore,
                    invalidationBus = sessionInvalidationBus,
                    lock = sessionLock,
                )
        }
    private val authRepository =
        AuthRepository(
            apiClient = apiClient,
            sessionStore = sessionStore,
            sessionLock = sessionLock,
        )
    private val playBillingPurchaseGateway =
        AndroidPlayBillingPurchaseGateway(
            context = appContext,
            apiClient = apiClient,
            packageNameProvider = { appContext.packageName },
        )
    private val storePurchaseGateway: StorePurchaseGateway =
        if (DebugQaFlags.isDebuggable(appContext)) {
            DevStorePurchaseGateway(apiClient)
        } else {
            playBillingPurchaseGateway
        }

    init {
        // G2-2 ticket 7: debug builds log one line per settled Grid refresh with how its tile images
        // were served (memory / disk / network counts only; no URL, id or key). Release builds never set it.
        if (DebugQaFlags.isDebuggable(appContext)) {
            com.pynapli.app.media.ImageLoadStats.grid.sink = { line -> android.util.Log.d("PynapliGridImages", line) }
        }
    }

    val deepLinkStateHolder = AppDeepLinkStateHolder()

    // MC-5 (M22): one chat's entry goes once the chat is read or ends; every message entry goes on sign-out.
    private val messageNotificationTray = AndroidMessageNotificationTray(appContext)

    val pushRegistrationCoordinator =
        PushRegistrationCoordinator(
            tokenProvider = AndroidFirebasePushTokenProvider(appContext),
            repository = ApiPushDeviceRegistrationRepository(apiClient),
            registrationStore = AndroidPushRegistrationStore(appContext),
            platform = "android",
            appVersion = BuildConfig.VERSION_NAME,
            localeProvider = { Locale.getDefault().toLanguageTag() },
            timezoneProvider = { TimeZone.getDefault().id },
            notificationsAllowed = {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            },
            messageNotificationTray = messageNotificationTray,
        )

    // "Continue with Google": one instance for sign-in and Settings > Sign-in methods. Hidden unless
    // the build carries a server client id and the server's social config says Google is on.
    private val socialSignInProvider =
        AndroidGoogleSignInProvider(
            context = appContext,
            serverClientId = BuildConfig.PYNAPLI_GOOGLE_SERVER_CLIENT_ID,
        )

    val authStateHolder =
        AuthStateHolder(
            authRepository = authRepository,
            platform = "android",
            appVersion = BuildConfig.VERSION_NAME,
            deviceId = stableInstallId(appContext),
            beforeLogout = { pushRegistrationCoordinator.unregisterCurrentDevice() },
            sessionInvalidations = sessionInvalidationBus.events,
            socialSignInProvider = socialSignInProvider,
        )

    val appSettingsStateHolder =
        AppSettingsStateHolder(
            repository =
                ServerBackedAppSettingsRepository(
                    localRepository =
                        LocalAppSettingsRepository(
                            store = SqlDelightAppSettingsStore(database),
                        ),
                    notificationPreferencesGateway = ApiNotificationPreferencesGateway(apiClient),
                    timezoneProvider = { TimeZone.getDefault().id },
                    remoteSyncEnabled = { authStateHolder.state.value.authenticated },
                ),
        )

    val onboardingStateHolder =
        OnboardingStateHolder(
            authStateHolder = authStateHolder,
            profileRepository = ApiOnboardingProfileRepository(apiClient),
            // Dedicated store: onboarding progress must not share the AppSettings
            // blob that the server-backed settings sync read-merge-saves.
            progressStore = SqlDelightOnboardingProgressStore(database),
            // A sign-up waiting for its code: encrypted with the session tokens' Keystore cipher.
            pendingSignupStore = SqlDelightPendingSignupStore(database),
            // The 18+ stop sticks for a day on this device (a time only, nothing personal).
            underageStopStore = SqlDelightUnderageStopStore(database),
        )

    /** All realtime WebSocket streams, sharing one client and connection pool. */
    private val realtimeStreams = androidRealtimeStreams(pynapliConfig.websocketBaseUrl, sessionStore)

    // Realtime convenience channel for an open Psync session (refetch on partner-side changes).
    // Not part of the common graph: the per-viewer PsyncStateHolder is built in PynapliApp, so the
    // shell only needs to hand the client through.
    val psyncStreamClient =
        realtimeStreams.psync

    /**
     * Everything downstream of the API client, built once in commonMain. This block used to be
     * ~140 lines duplicated in WebAppGraph; the two drifted (Playing Tonight and Psync were
     * Android-only purely because the web shell had not been updated). Only genuinely
     * platform-owned pieces are passed in below.
     */
    private val common =
        PynapliCommonGraph(
            apiClient = apiClient,
            gridSnapshotStore = SqlDelightGridSnapshotStore(database),
            // Bound to the signed-in account: another account never restores these filters.
            gridFilterStore =
                sqlDelightGridFilterStore(database) {
                    authStateHolder.state.value.session
                        ?.userId
                },
            swipeQueueStore = SqlDelightSwipeActionQueueStore(database),
            // S2-6b: the Swipe filters, bound to the signed-in account like the Grid's.
            swipeFilterStore =
                sqlDelightSwipeFilterStore(database) {
                    authStateHolder.state.value.session
                        ?.userId
                },
            // Debug builds inject swipe failures for the connected QA (android-swipe-queue-qa.ps1).
            swipeRepository =
                DebugFaultInjectingSwipeRepository(
                    context = appContext,
                    delegate = ApiSwipeRepository(apiClient),
                ),
            storePurchaseGateway = storePurchaseGateway,
            presenceStreamClient =
                realtimeStreams.presence,
            activityStreamClient =
                realtimeStreams.activity,
            messageStreamClient =
                realtimeStreams.message,
            socialSignInProvider = socialSignInProvider,
            // MC-5 (M22): a chat read or ended here clears its tray notification.
            messageNotificationTray = messageNotificationTray,
        )

    /** Routes a picked photo to its album, the open conversation, or a verification selfie. */
    val pickedMediaRouter by lazy {
        PickedMediaRouter(
            pynapliAppGraph.mediaAlbumsStateHolder,
            pynapliAppGraph.conversationStateHolder,
            pynapliAppGraph.photoVerificationStateHolder,
            pynapliAppGraph.coupleVerificationStateHolder,
        )
    }

    /** Set by MainActivity's onStart/onStop, so Grid time only counts while the app is in front. */
    val appInForeground = MutableStateFlow(false)

    /**
     * AC-2 badges (A10): onStart/onStop. Gates the in-app polls (AppEffects) and the Grid liveness refresh; on
     * stop it also closes an open view-once photo (PynapliCommonGraph.setAppVisible).
     */
    fun setAppVisible(visible: Boolean) = common.setAppVisible(visible)

    /** MC-VO: onPause (the shade, recents, another window in front): an open view-once photo closes at once. */
    fun onAppLostFocus() = common.onAppLostFocus()

    /** After the first Grid (a short dwell) or the first conversation, never during sign-up. */
    val notificationAskTiming =
        NotificationAskTiming(
            gridOnScreen = common.gridStateHolder.onScreen,
            conversationOpen = common.conversationStateHolder.state.map { it.visible },
            appInForeground = appInForeground,
            // Reset on sign-out, so the next account's sign-up never inherits a reached moment.
            signedIn = authStateHolder.state.map { it.authenticated },
        )

    /** Keeps the device's push registration in step with the session and settings. */
    val pushRegistrationSync =
        PushRegistrationSync(
            pushRegistrationCoordinator,
            authStateHolder,
            appSettingsStateHolder,
            askMomentReached = notificationAskTiming.ready,
        )

    /** The object MainActivity hands to `PynapliApp`: every common holder plus this shell's pieces. */
    val pynapliAppGraph: PynapliAppGraph =
        common.appGraph(
            authStateHolder = authStateHolder,
            appSettingsStateHolder = appSettingsStateHolder,
            deepLinkStateHolder = deepLinkStateHolder,
            onboardingStateHolder = onboardingStateHolder,
            psyncStreamClient = psyncStreamClient,
        )

    init {
        // The retired location-sharing consent record held account ids; nothing reads it now.
        runCatching { database.deleteRetiredLocationConsentKeys() }
    }

    /** Starts grid presence, activity and messages realtime; see [PynapliCommonGraph.startRealtime]. */
    fun startRealtime(scope: CoroutineScope): List<Job> = common.startRealtime(scope)

    fun attachBillingActivity(activity: Activity) {
        playBillingPurchaseGateway.attachActivity(activity)
    }

    /** Credential Manager shows its account picker over the foreground Activity. */
    fun attachSignInActivity(activity: Activity) {
        socialSignInProvider.attachActivity(activity)
    }

    fun detachSignInActivity(activity: Activity) {
        socialSignInProvider.detachActivity(activity)
    }

    /** Confirms purchases finished while the app was away; see StorePurchaseGateway.syncUnfinishedPurchases. */
    suspend fun syncUnfinishedPurchases(): Boolean = playBillingPurchaseGateway.syncUnfinishedPurchases()

    /** Refetches every surface after the app was away; see [PynapliCommonGraph.onAppForegrounded]. */
    suspend fun onAppForegrounded() = common.onAppForegrounded(signedIn = authStateHolder.state.value.authenticated)

    fun detachBillingActivity(activity: Activity) {
        playBillingPurchaseGateway.detachActivity(activity)
    }

    /** Non-null only in debug builds (per-build-type `DevLoginDefaults.kt`). */
    val devLoginCredentials: DevLoginCredentials? = devLoginDefaults()

    val testerDiagnosticLabel: String? = AndroidRuntimeConfig.testerDiagnosticLabel
}
