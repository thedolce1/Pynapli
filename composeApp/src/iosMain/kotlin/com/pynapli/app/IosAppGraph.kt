package com.pynapli.app

import com.pynapli.app.appsettings.ApiNotificationPreferencesGateway
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.appsettings.LocalAppSettingsRepository
import com.pynapli.app.appsettings.ServerBackedAppSettingsRepository
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.auth.UnavailableSocialSignInProvider
import com.pynapli.app.grid.SqlDelightGridSnapshotStore
import com.pynapli.app.grid.sqlDelightGridFilterStore
import com.pynapli.app.location.DeviceLocation
import com.pynapli.app.location.LocationFixTicket
import com.pynapli.app.location.foregroundLocationFollower
import com.pynapli.app.location.foregroundLocationWatchEligible
import com.pynapli.app.location.locationRetryOnReturnAllowed
import com.pynapli.app.location.silentLocationHealAllowed
import com.pynapli.app.location.silentLocationHealWanted
import com.pynapli.app.location.submitAndRefresh
import com.pynapli.app.onboarding.ApiOnboardingProfileRepository
import com.pynapli.app.onboarding.OnboardingStateHolder
import com.pynapli.app.store.UnavailableStorePurchaseGateway
import com.pynapli.app.swipe.ApiSwipeRepository
import com.pynapli.app.swipe.SqlDelightSwipeActionQueueStore
import com.pynapli.app.swipe.sqlDelightSwipeFilterStore
import com.pynapli.shared.auth.AuthRepository
import com.pynapli.shared.auth.KeychainSessionTokenCipher
import com.pynapli.shared.auth.SessionInvalidationBus
import com.pynapli.shared.auth.SessionMutationLock
import com.pynapli.shared.auth.SqlDelightSessionStore
import com.pynapli.shared.auth.StoredSessionRefresher
import com.pynapli.shared.auth.createPlatformSessionTokenCipher
import com.pynapli.shared.core.config.PynapliConfig
import com.pynapli.shared.network.KtorPynapliApiClient
import com.pynapli.shared.network.PlatformOnlyAppCheckTokenProvider
import com.pynapli.shared.network.SessionRefresherHolder
import com.pynapli.shared.network.iosRealtimeStreams
import com.pynapli.shared.settings.InMemoryPendingSignupStore
import com.pynapli.shared.settings.SqlDelightAppSettingsStore
import com.pynapli.shared.settings.SqlDelightOnboardingProgressStore
import com.pynapli.shared.settings.SqlDelightUnderageStopStore
import com.pynapli.shared.storage.IosPynapliDatabaseFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import platform.Foundation.NSBundle

/**
 * iOS mirror of `AndroidAppGraph` / `WebAppGraph`: the session-auth chain plus the platform seam
 * that [PynapliCommonGraph] needs. Everything downstream of the API client comes from the common
 * graph, so this file stays small by design — that is the whole point of `PynapliCommonGraph`.
 *
 * STATUS — written on Windows and type-checked by `compileKotlinIosSimulatorArm64`, but never LINKED
 * or RUN: Kotlin/Native can build an iOS klib on a non-Mac host, while producing a framework needs
 * macOS. Treat this as "the compiler agrees the wiring is consistent", not as working code. See
 * docs/IOS_BRINGUP_PLAN.md.
 *
 * TWO THINGS ARE DELIBERATELY NOT DONE HERE, both requiring a Mac:
 *
 *  1. The Keychain calls themselves. [sessionStore] stores tokens only through the shell's
 *     [IosKeychainBridge], which is a required parameter (SEC-6, #49): there is no plaintext fallback,
 *     so a shell that forgets it does not compile. The Swift `KeychainStore` behind it is step 3 of
 *     the plan; cryptographic code that compiles but was never executed is worse than a documented
 *     gap, so it is written on a Mac where it can run.
 *  2. Push registration and StoreKit. The Store ships read-only first, exactly as web does.
 */
class IosAppGraph(
    private val pynapliConfig: PynapliConfig,
    /**
     * Stable per-install identifier feeding the account-farm risk signal, supplied by the Swift
     * shell. A random UUID persisted in the Keychain, NOT `identifierForVendor` or any hardware id —
     * matching the choice already documented for Android in `AndroidInstallId.kt` and enforced by
     * Play policy there. Passed in rather than built here because the persistence is platform code.
     */
    installId: String,
    /**
     * Keychain access, supplied by the Swift shell — the same seam [installId] uses, and for the same
     * reason: this is platform code that belongs where it can be compiled and run.
     *
     * Required, with no default (SEC-6, #49): the old nullable parameter fell back to
     * [createPlatformSessionTokenCipher]'s pass-through, so a shell that forgot it stored tokens in
     * plaintext and still ran. Manual DI should fail the build on a missing dependency instead. See
     * [KeychainSessionTokenCipher] for exactly what the Swift side must do.
     */
    keychain: IosKeychainBridge,
) {
    private val database = IosPynapliDatabaseFactory().createDatabase()
    private val sessionStore =
        SqlDelightSessionStore(
            database = database,
            cipher = KeychainSessionTokenCipher(read = keychain.read, write = keychain.write, delete = keychain.delete),
        )

    // Same construction cycle as the other shells: the HTTP client needs a refresher to recover from
    // the access-token TTL, and the refresher needs the client to call /v1/auth/refresh.
    private val sessionRefresher = SessionRefresherHolder()
    private val sessionInvalidationBus = SessionInvalidationBus()

    // One lock for this store, shared by the refresher and AuthRepository: sign-out waits for a
    // refresh in flight rather than being overwritten by it.
    private val sessionLock = SessionMutationLock()

    private val apiClient =
        KtorPynapliApiClient(
            config = pynapliConfig,
            accessTokenProvider = sessionStore,
            // App Check on Apple uses DeviceCheck/App Attest via the Firebase Apple SDK, which is
            // Swift-side and lands with the Firebase step of the plan.
            // SEC-5 (#25): no App Check provider yet; declares the platform so the server can apply its exemption.
            appCheckTokenProvider = PlatformOnlyAppCheckTokenProvider("ios"),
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

    private val authRepository = AuthRepository(apiClient = apiClient, sessionStore = sessionStore, sessionLock = sessionLock)

    val deepLinkStateHolder = AppDeepLinkStateHolder()

    // TODO(plan D1/D2, Section 5 iOS): Sign in with Apple via ASAuthorizationController (request nonce =
    // SHA-256 of the server nonce, see SocialProviderNonce) and Google via its iOS SDK, implemented on
    // the iosApp side once the Xcode project and Keychain exist. Until then both buttons stay hidden.
    private val socialSignInProvider = UnavailableSocialSignInProvider

    val authStateHolder =
        AuthStateHolder(
            authRepository = authRepository,
            platform = "ios",
            appVersion = bundleVersionName(),
            deviceId = installId,
            // No beforeLogout hook yet: Android uses it to unregister the push device, which lands
            // with the APNs step of the plan.
            sessionInvalidations = sessionInvalidationBus.events,
            socialSignInProvider = socialSignInProvider,
        )

    val appSettingsStateHolder =
        AppSettingsStateHolder(
            repository =
                ServerBackedAppSettingsRepository(
                    localRepository = LocalAppSettingsRepository(store = SqlDelightAppSettingsStore(database)),
                    notificationPreferencesGateway = ApiNotificationPreferencesGateway(apiClient),
                    timezoneProvider = { TimeZone.currentSystemDefault().id },
                    remoteSyncEnabled = { authStateHolder.state.value.authenticated },
                ),
        )

    val onboardingStateHolder =
        OnboardingStateHolder(
            authStateHolder = authStateHolder,
            profileRepository = ApiOnboardingProfileRepository(apiClient),
            progressStore = SqlDelightOnboardingProgressStore(database),
            // SEC-7 (#1): process memory only. The iOS platform cipher is a pass-through and the
            // shell's Keychain slot is the session's, so a stored sign-up token would sit in plaintext
            // in the database. An app killed mid-sign-up restarts at the email step (the web shell
            // already does the same per tab).
            pendingSignupStore = InMemoryPendingSignupStore(),
            // The 18+ stop sticks for a day on this device (a time only, nothing personal).
            underageStopStore = SqlDelightUnderageStopStore(database),
        )

    /** All realtime WebSocket streams, sharing one client and connection pool. */
    private val realtimeStreams = iosRealtimeStreams(pynapliConfig.websocketBaseUrl, sessionStore)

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
            swipeRepository = ApiSwipeRepository(apiClient),
            // Read-only Store for the first iOS release; StoreKit 2 is a later slice.
            storePurchaseGateway = UnavailableStorePurchaseGateway(),
            presenceStreamClient =
                realtimeStreams.presence,
            activityStreamClient =
                realtimeStreams.activity,
            messageStreamClient =
                realtimeStreams.message,
            socialSignInProvider = socialSignInProvider,
        )

    /** Psync realtime channel; the per-viewer holder is built inside `PynapliApp`. */
    val psyncStreamClient = realtimeStreams.psync

    /** The single object the Swift shell hands to `PynapliApp`. */
    val pynapliAppGraph: PynapliAppGraph =
        common.appGraph(
            authStateHolder = authStateHolder,
            appSettingsStateHolder = appSettingsStateHolder,
            deepLinkStateHolder = deepLinkStateHolder,
            onboardingStateHolder = onboardingStateHolder,
            psyncStreamClient = psyncStreamClient,
        )

    private val realtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var realtimeJobs: List<Job> = emptyList()

    /**
     * Start the realtime convenience streams. Call from `applicationDidBecomeActive` (or SwiftUI
     * `scenePhase == .active`).
     *
     * This exists as an explicit pair with [stopRealtime] because Android does not leave it to
     * chance: `scripts/android-location-policy-check.ps1` FAILS THE BUILD if `MainActivity.onStop`
     * does not cancel the presence stream, the activity stream, and any pending location request.
     * iOS has no equivalent gate, so the requirement is encoded in the API shape instead — sockets
     * left running in the background burn battery and reconnect-churn on resume.
     *
     * NOTE — this duplicates a framework feature, knowingly. Compose Multiplatform provides a common
     * `LifecycleOwner` that already maps `didBecomeActive`/`willResignActive` to `ON_RESUME`/`ON_PAUSE`,
     * so this could be observed in shared code with no Swift hook at all. It is hand-rolled because
     * the project declares no `androidx.lifecycle` dependency and Android drives the same transitions
     * from `MainActivity.onStop`; adopting the common lifecycle is a slice across both shells, not an
     * iOS detail. See "Lifecycle" in docs/IOS_BRINGUP_PLAN.md step 2.
     *
     * Idempotent, and main-thread only: iOS lifecycle callbacks are delivered on the main thread and
     * [realtimeJobs] is not synchronised.
     */
    fun startRealtime() {
        if (realtimeJobs.isNotEmpty()) return
        // AC-2 badges (A10): the in-app polls (AppEffects) run only while the app is in front.
        common.setAppVisible(true)
        realtimeJobs = common.startRealtime(realtimeScope)
        // Coming back from the background: the sockets were down, so refetch what they missed.
        realtimeScope.launch { common.onAppForegrounded(signedIn = authStateHolder.state.value.authenticated) }
        startLocationWatchFollowing()
        startLocationHealFollowing()
    }

    /**
     * Stop them again. Call from `applicationDidEnterBackground` (or `scenePhase != .active`).
     *
     * HTTP stays canonical, so nothing is lost by dropping the sockets — the surfaces refetch on
     * resume. That is the same contract Android relies on in `MainActivity.onStop`.
     *
     * Web deliberately does NOT do this: its `visibilitychange` handler only refetches when the tab
     * becomes visible again, and the three coordinators run for the life of the page. A browser tab
     * is not a backgrounded app — there is no battery gate and no OS teardown — so the socket stays.
     */
    fun stopRealtime() {
        // MC-VO: also closes an open view-once photo (PynapliCommonGraph.setAppVisible).
        common.setAppVisible(false)
        realtimeJobs.forEach { it.cancel() }
        realtimeJobs = emptyList()
        stopLocationWatchFollowing()
    }

    /**
     * MC-VO: call from `sceneWillResignActive` (the app switcher, Control Center, a call): an open view-once photo
     * closes at once, before the snapshot is taken. [stopRealtime] closes it too, on entering the background.
     */
    fun appWillResignActive() = common.onAppLostFocus()

    // ---- G3-E foreground location watch (GRID_IMPLEMENTATION_SPEC "Location Strategy") ----
    //
    // CoreLocation stays in Swift (docs/IOS_BRINGUP_PLAN.md step 4): Swift owns one CLLocationManager
    // with desiredAccuracy = kCLLocationAccuracyHundredMeters, distanceFilter = 200, When-In-Use only
    // (allowsBackgroundLocationUpdates stays false, no new Info.plist key beyond
    // NSLocationWhenInUseUsageDescription). Kotlin decides WHEN it runs and what is sent; Swift only
    // starts or stops updates when told and forwards fixes. The pair rides with startRealtime /
    // stopRealtime, so it never runs in the background.

    private val locationAuthorized = MutableStateFlow(false)
    private val locationFollower by lazy {
        pynapliAppGraph.foregroundLocationFollower(realtimeScope) { locationAuthorized.value }
    }
    private var locationWatchJob: Job? = null
    private var locationHealJob: Job? = null

    /**
     * LOC-1: Swift sets this to a one-shot fix that **never requests authorization**. Kotlin calls it
     * only while [locationAuthorizationChanged] last said When-In-Use is granted, but that can be stale
     * (an "Allow Once" grant lapses in the background), so Swift checks `authorizationStatus` at call
     * time: authorized, it calls `requestLocation()`; otherwise it calls [locationPermissionRefused] and
     * never `requestWhenInUseAuthorization()`. Called for:
     * - the silent heal: the Grid or Swipe answered `LOCATION_REQUIRED` outside the sign-up stepper;
     * - the retry: the last ask ended without a location and the permission is (again) granted, at
     *   [startRealtime] or the moment the authorization turns granted (back from Settings).
     * Kotlin has already started the fix (progress on screen, the account guard) before calling it, so
     * every call must end in exactly one of [locationFixDelivered], [locationFixUnavailable] or
     * [locationPermissionRefused].
     */
    var onSilentLocationFixWanted: (() -> Unit)? = null

    // LOC-1: the running fix's ticket (the account guard, LocationStateHolder.beginFix). One at a time.
    private var locationFixTicket: LocationFixTicket? = null

    /**
     * Starts a fix in Kotlin (progress on screen, tied to the signed-in account). False while signed
     * out: take no fix. [IosPynapliEntry] calls it before Swift's `onUseCurrentLocation`.
     */
    internal fun beginLocationFix(): Boolean {
        val ticket = pynapliAppGraph.locationStateHolder.beginFix() ?: return false
        locationFixTicket = ticket
        return true
    }

    /**
     * Swift reports the fix that answers `onUseCurrentLocation` or [onSilentLocationFixWanted]
     * (`didUpdateLocations`' last element), on the main thread. Sent only for the account that asked;
     * a fix that lands after a sign-out is dropped. Only the cell leaves the device.
     */
    fun locationFixDelivered(
        latitude: Double,
        longitude: Double,
        horizontalAccuracyMeters: Double,
    ) {
        val ticket = locationFixTicket ?: return
        locationFixTicket = null
        if (horizontalAccuracyMeters < 0) {
            pynapliAppGraph.locationStateHolder.markUnavailable(ticket)
            return
        }
        realtimeScope.launch {
            pynapliAppGraph.locationStateHolder.submitAndRefresh(
                DeviceLocation(latitude = latitude, longitude = longitude, accuracyMeters = horizontalAccuracyMeters.toInt()),
                pynapliAppGraph.gridStateHolder,
                ticket,
            )
        }
    }

    /** Swift: `didFailWithError` (no fix), or location services are off. */
    fun locationFixUnavailable() {
        val ticket = locationFixTicket ?: return
        locationFixTicket = null
        pynapliAppGraph.locationStateHolder.markUnavailable(ticket)
    }

    /**
     * Swift: the status is `.denied` or `.restricted` (after the prompt, or found at call time). iOS
     * never prompts twice, so this is `markPermissionDenied(permanently = true)`: the screens offer
     * "Open Settings".
     */
    fun locationPermissionRefused() {
        val ticket = locationFixTicket ?: return
        locationFixTicket = null
        pynapliAppGraph.locationStateHolder.markPermissionDenied(permanently = true, ticket = ticket)
    }

    /** Starts a fix and asks Swift for it, never prompting; nothing without the hook or signed out. */
    private fun requestSilentFix() {
        val hook = onSilentLocationFixWanted ?: return
        if (!beginLocationFix()) return
        hook()
    }

    /**
     * Swift sets this before the first [startRealtime]: called with true when CLLocationManager
     * should `startUpdatingLocation()`, false when it should `stopUpdatingLocation()`. True only while
     * the app is active, the account is eligible (signed in, no sign-up stepper, the server already
     * holding its location) and When-In-Use is granted. In Swift it is `((KotlinBoolean) -> Void)?`.
     */
    var onLocationWatchWanted: ((Boolean) -> Unit)? = null

    /**
     * Swift calls this from `locationManagerDidChangeAuthorization`, once at launch, and each time the
     * app becomes active (a grant made in Settings may be reported after `didBecomeActive`), with
     * whether the status is `authorizedWhenInUse` or `authorizedAlways`. It never requests
     * authorization itself: the Location step's "Share my location" (onUseCurrentLocation) is the only
     * place that asks. Granted: an earlier "blocked for good" is lifted, so Share shows again
     * ([com.pynapli.app.location.LocationStateHolder.permissionGrantedAgain]), and the heal collector
     * retries an unanswered ask.
     */
    fun locationAuthorizationChanged(authorizedWhenInUse: Boolean) {
        if (authorizedWhenInUse) pynapliAppGraph.locationStateHolder.permissionGrantedAgain()
        locationAuthorized.value = authorizedWhenInUse
    }

    /**
     * Swift forwards each `didUpdateLocations` fix here (the last element), on the main thread.
     * [horizontalAccuracyMeters] below zero means CoreLocation marked the fix invalid. Only the cell
     * ever leaves the device; nothing is logged.
     */
    fun foregroundLocationFix(
        latitude: Double,
        longitude: Double,
        horizontalAccuracyMeters: Double,
    ) {
        if (horizontalAccuracyMeters < 0) return
        locationFollower.onFix(
            DeviceLocation(
                latitude = latitude,
                longitude = longitude,
                accuracyMeters = horizontalAccuracyMeters.toInt(),
            ),
        )
    }

    private fun startLocationWatchFollowing() {
        if (locationWatchJob != null) return
        locationWatchJob =
            realtimeScope.launch {
                combine(pynapliAppGraph.foregroundLocationWatchEligible(), locationAuthorized) { eligible, authorized ->
                    eligible && authorized
                }.distinctUntilChanged()
                    .collect { wanted ->
                        if (!wanted) locationFollower.stop()
                        onLocationWatchWanted?.invoke(wanted)
                    }
            }
    }

    /**
     * LOC-1, one decision point for the retry and the heal, so one change never asks Swift twice:
     * - the retry: the authorization turns granted (its first value at [startRealtime] counts, so a
     *   return to the app is one too, and so does a grant CoreLocation reports after
     *   `didBecomeActive`) while an ask is unanswered. Only on that edge, so a failing fix is not
     *   retried in a loop; it works in the sign-up stepper too;
     * - the heal: the Grid or Swipe answered `LOCATION_REQUIRED` outside the stepper while authorized.
     * Both go through the graph rules, which refuse while a fix is running ([LocationUiState.isUpdating],
     * set synchronously by [beginLocationFix]), so the member's own tapped fix is never doubled.
     */
    private fun startLocationHealFollowing() {
        if (locationHealJob != null) return
        locationHealJob =
            realtimeScope.launch {
                var wasAuthorized = false
                combine(pynapliAppGraph.silentLocationHealWanted(), locationAuthorized) { heal, authorized -> heal to authorized }
                    .collect { (heal, authorized) ->
                        val becameAuthorized = authorized && !wasAuthorized
                        wasAuthorized = authorized
                        when {
                            !authorized -> Unit
                            becameAuthorized && pynapliAppGraph.locationRetryOnReturnAllowed(true) -> requestSilentFix()
                            heal && pynapliAppGraph.silentLocationHealAllowed(true) -> requestSilentFix()
                        }
                    }
            }
    }

    private fun stopLocationWatchFollowing() {
        locationHealJob?.cancel()
        locationHealJob = null
        locationWatchJob?.cancel()
        locationWatchJob = null
        locationFollower.stop()
        onLocationWatchWanted?.invoke(false)
    }
}

/** The app's marketing version (Xcode MARKETING_VERSION), sent with auth requests. */
private fun bundleVersionName(): String = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "0.0.0"
