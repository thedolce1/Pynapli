package com.pynapli.web

import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.PynapliAppGraph
import com.pynapli.app.PynapliCommonGraph
import com.pynapli.app.appsettings.ApiNotificationPreferencesGateway
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.appsettings.LocalAppSettingsRepository
import com.pynapli.app.appsettings.ServerBackedAppSettingsRepository
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.auth.DevLoginCredentials
import com.pynapli.app.onboarding.ApiOnboardingProfileRepository
import com.pynapli.app.onboarding.OnboardingStateHolder
import com.pynapli.app.store.UnavailableStorePurchaseGateway
import com.pynapli.shared.auth.AuthRepository
import com.pynapli.shared.auth.SessionInvalidationBus
import com.pynapli.shared.auth.SessionMutationLock
import com.pynapli.shared.auth.StoredSessionRefresher
import com.pynapli.shared.core.config.PynapliEnvironment
import com.pynapli.shared.network.KtorPynapliApiClient
import com.pynapli.shared.network.PlatformOnlyAppCheckTokenProvider
import com.pynapli.shared.network.SessionRefresherHolder
import com.pynapli.shared.network.webRealtimeStreams
import com.pynapli.shared.settings.RetiredLocationConsentKeys
import com.pynapli.web.auth.LocalStorageSessionStore
import com.pynapli.web.auth.WebLocksRefreshLock
import com.pynapli.web.auth.WebSocialSignInProvider
import com.pynapli.web.platform.BrowserLocalStorage
import com.pynapli.web.platform.onOtherTabStorageChange
import com.pynapli.web.settings.LocalStorageAppSettingsStore
import com.pynapli.web.settings.LocalStorageOnboardingProgressStore
import com.pynapli.web.settings.SessionStoragePendingSignupStore
import com.pynapli.web.settings.SessionStorageUnderageStopStore
import com.pynapli.web.settings.localStorageGridFilterStore
import com.pynapli.web.settings.localStorageSwipeFilterStore
import com.pynapli.web.settings.sessionStorageGridSnapshotStore
import com.pynapli.web.settings.sessionStorageSwipeActionQueueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlin.random.Random

/**
 * Web mirror of `AndroidAppGraph`: builds the shared state-holder set over browser
 * adapters. The web is a full companion to the phone app (many members use it on tablets and
 * desktops), so it ships every surface, Playing Tonight and Psync included. Deliberately absent
 * (WEB_PWA_GAMEPLAN.md): push registration (Web Push is post-v1), billing (Store is read-only),
 * and the swipe action queue (a NoOp store). The Grid snapshot lives in `sessionStorage` only
 * (plan G12: gone with the tab) and the Grid filters in `localStorage`. Realtime streams authenticate over WebSockets with a first frame since
 * browsers cannot set WS headers (W3); presence/activity/messages start from `Main.kt`, and the
 * Psync stream connects only while the Psync overlay is open.
 */
class WebAppGraph {
    private val sessionStore = LocalStorageSessionStore()
    private val pynapliConfig = WebRuntimeConfig.pynapliConfig

    // See AndroidAppGraph: the holder breaks the client <-> refresher construction cycle so an
    // expired access token is refreshed rather than surfacing as a surprise sign-out.
    private val sessionRefresher = SessionRefresherHolder()

    // Terminal mid-session invalidation (revoked session / suspended account) routes back to sign-in.
    private val sessionInvalidationBus = SessionInvalidationBus()

    // One lock for this store, shared by the refresher and AuthRepository: sign-out waits for a
    // refresh in flight rather than being overwritten by it.
    private val sessionLock = SessionMutationLock()
    private val apiClient =
        KtorPynapliApiClient(
            config = pynapliConfig,
            accessTokenProvider = sessionStore,
            // SEC-5 (#25): no App Check provider yet; declares the platform so the server can apply its exemption.
            appCheckTokenProvider = PlatformOnlyAppCheckTokenProvider("web"),
            sessionRefresher = sessionRefresher,
        ).also { client ->
            sessionRefresher.delegate =
                StoredSessionRefresher(
                    authApi = client,
                    sessionStore = sessionStore,
                    invalidationBus = sessionInvalidationBus,
                    lock = sessionLock,
                    // SEC-1 review: tabs share the localStorage session, so refreshes are serialised
                    // across tabs with the Web Locks API.
                    crossProcessLock = WebLocksRefreshLock(),
                    // Fallback where that lock is unavailable: give a tab that lost a refresh race time
                    // to see the winning tab's saved session.
                    settleAttempts = 5,
                    settleDelayMillis = 300,
                )
        }
    private val authRepository =
        AuthRepository(
            apiClient = apiClient,
            sessionStore = sessionStore,
            sessionLock = sessionLock,
        )

    val deepLinkStateHolder = AppDeepLinkStateHolder()

    // "Continue with Google / Apple": one instance for sign-in and Settings > Sign-in methods. Client
    // ids come from index.html; the provider scripts load only once the server switches one on.
    private val socialSignInProvider = WebSocialSignInProvider()

    val authStateHolder =
        AuthStateHolder(
            authRepository = authRepository,
            platform = "web",
            appVersion = "0.1.0",
            deviceId = stableWebInstallId(),
            sessionInvalidations = sessionInvalidationBus.events,
            socialSignInProvider = socialSignInProvider,
        )

    val appSettingsStateHolder =
        AppSettingsStateHolder(
            repository =
                ServerBackedAppSettingsRepository(
                    localRepository =
                        LocalAppSettingsRepository(
                            store = LocalStorageAppSettingsStore(),
                        ),
                    notificationPreferencesGateway = ApiNotificationPreferencesGateway(apiClient),
                    timezoneProvider = { TimeZone.currentSystemDefault().id },
                    remoteSyncEnabled = { authStateHolder.state.value.authenticated },
                ),
        )

    val onboardingStateHolder =
        OnboardingStateHolder(
            authStateHolder = authStateHolder,
            profileRepository = ApiOnboardingProfileRepository(apiClient),
            progressStore = LocalStorageOnboardingProgressStore(),
            // sessionStorage: gone when the tab closes, so a shared computer never reopens it.
            pendingSignupStore = SessionStoragePendingSignupStore(),
            // The 18+ stop sticks for the tab's session (sessionStorage, like the pending sign-up).
            underageStopStore = SessionStorageUnderageStopStore(),
        )

    /** All realtime WebSocket streams, sharing one client and connection pool. */
    private val realtimeStreams = webRealtimeStreams(pynapliConfig.websocketBaseUrl, sessionStore)

    /**
     * Everything downstream of the API client, built once in commonMain and shared with
     * AndroidAppGraph. This block used to be ~110 lines duplicated here; keeping two copies is what
     * let the web fall behind Android.
     */
    private val common =
        PynapliCommonGraph(
            apiClient = apiClient,
            // Instant first paint on a reload, kept in sessionStorage only: gone when the tab closes.
            // Bound to the signed-in account, so a cross-tab account switch never paints the old cards.
            gridSnapshotStore =
                sessionStorageGridSnapshotStore(
                    currentUserId = {
                        authStateHolder.state.value.session
                            ?.userId
                    },
                ),
            // Filter choices only, kept across browser sessions; sign-out clears them.
            gridFilterStore =
                localStorageGridFilterStore(currentUserId = {
                    authStateHolder.state.value.session
                        ?.userId
                }),
            // S2-6b: offline swipes survive a reload but not a closed tab (sessionStorage, owner-keyed like mobile).
            swipeQueueStore = sessionStorageSwipeActionQueueStore(),
            // S2-6b: Swipe filter choices, kept across browser sessions like the Grid's; sign-out clears them.
            swipeFilterStore =
                localStorageSwipeFilterStore(currentUserId = {
                    authStateHolder.state.value.session
                        ?.userId
                }),
            // Store is founder-locked read-only on web.
            storePurchaseGateway = UnavailableStorePurchaseGateway(),
            // First-frame-auth sockets: browsers cannot set WebSocket headers (W3).
            presenceStreamClient =
                realtimeStreams.presence,
            activityStreamClient =
                realtimeStreams.activity,
            messageStreamClient =
                realtimeStreams.message,
            socialSignInProvider = socialSignInProvider,
        )

    /** The object the web entry point hands to `PynapliApp`. */
    val pynapliAppGraph: PynapliAppGraph =
        common.appGraph(
            authStateHolder = authStateHolder,
            appSettingsStateHolder = appSettingsStateHolder,
            deepLinkStateHolder = deepLinkStateHolder,
            onboardingStateHolder = onboardingStateHolder,
            psyncStreamClient = realtimeStreams.psync,
        )

    init {
        // The retired location-sharing consent record held account ids; nothing reads it now.
        RetiredLocationConsentKeys.webStorageKeys.forEach(BrowserLocalStorage::remove)
    }

    /** Starts grid presence, activity and messages realtime; see [PynapliCommonGraph.startRealtime]. */
    fun startRealtime(scope: CoroutineScope): List<Job> = common.startRealtime(scope)

    /** Refetches every surface after the app was away; see [PynapliCommonGraph.onAppForegrounded]. */
    suspend fun onAppForegrounded() = common.onAppForegrounded(signedIn = authStateHolder.state.value.authenticated)

    /** The tab shown or hidden; hidden also closes an open view-once photo (PynapliCommonGraph.setAppVisible). */
    fun setAppVisible(visible: Boolean) = common.setAppVisible(visible)

    /** MC-VO: the browser window lost focus (window blur): an open view-once photo closes at once. */
    fun onAppLostFocus() = common.onAppLostFocus()

    /**
     * Tabs share one localStorage session. When another tab signs out, or out and back in as someone
     * else, this tab must end its own session rather than carry on with the other account's tokens
     * under its own account's cached state (AuthStateHolder.onStoredSessionChanged decides). Call once.
     */
    fun followSessionChangesFromOtherTabs(scope: CoroutineScope) {
        onOtherTabStorageChange(LocalStorageSessionStore.SESSION_KEY) {
            scope.launch { authStateHolder.onStoredSessionChanged(sessionStore.currentSession()) }
        }
    }

    val devLoginCredentials: DevLoginCredentials? =
        if (pynapliConfig.environment == PynapliEnvironment.Local) {
            DevLoginCredentials(
                email = "dev@pynapli.local",
                password = "PynapliDevPass123!",
            )
        } else {
            null
        }

    val testerDiagnosticLabel: String? = WebRuntimeConfig.testerDiagnosticLabel

    private companion object {
        private const val INSTALL_ID_KEY = "pynapli.install.id.v1"

        /**
         * Per-browser random identifier (account-farm signal parity with Android's
         * `stableInstallId`) — NOT a fingerprint; a random value persisted in
         * localStorage that resets when site data is cleared.
         */
        private fun stableWebInstallId(): String {
            BrowserLocalStorage.get(INSTALL_ID_KEY)?.takeIf { it.isNotBlank() }?.let { return it }
            val id = buildString { repeat(32) { append(HEX_CHARS[Random.nextInt(HEX_CHARS.length)]) } }
            BrowserLocalStorage.set(INSTALL_ID_KEY, id)
            return id
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
