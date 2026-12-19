package com.pynapli.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import com.pynapli.app.location.AndroidDestinationMapRenderer
import com.pynapli.app.location.DestinationMapAccess
import com.pynapli.app.location.DeviceLocation
import com.pynapli.app.location.ForegroundLocationFollower
import com.pynapli.app.location.LocationFixTicket
import com.pynapli.app.location.LocationSettingsAccess
import com.pynapli.app.location.ProvideDestinationMapAccess
import com.pynapli.app.location.ProvideLocationSettingsAccess
import com.pynapli.app.location.foregroundLocationFollower
import com.pynapli.app.location.foregroundLocationWatchEligible
import com.pynapli.app.location.locationRetryOnReturnAllowed
import com.pynapli.app.location.refreshInBackground
import com.pynapli.app.location.servicesOffNoticeWanted
import com.pynapli.app.location.silentLocationHealAllowed
import com.pynapli.app.location.silentLocationHealWanted
import com.pynapli.app.location.silentLocationRefreshAllowed
import com.pynapli.app.location.submitAndRefresh
import com.pynapli.app.media.MediaAlbumKindUi
import com.pynapli.app.media.MediaPickTarget
import com.pynapli.app.media.PickedMediaForUpload
import com.pynapli.app.notifications.AppForegroundSignal
import com.pynapli.app.notifications.PynapliNotificationDeepLinks
import com.pynapli.app.security.ProvideScreenSecurity
import com.pynapli.shared.core.result.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class MainActivity : ComponentActivity() {
    // The DI graph (SQLDelight open + 5 Ktor clients + ~25 state holders) is built off the main
    // thread in onCreate so it no longer blocks the first frame; until it is ready a cheap boot
    // splash draws immediately, which lets the system (icon) splash dismiss right away. Stays null
    // until ready; [appGraphState] drives the composition swap, [appGraph] is the activity-side ref.
    private var appGraph: AndroidAppGraph? = null
    private val appGraphState = mutableStateOf<AndroidAppGraph?>(null)
    private val activityScope = MainScope()
    private var isStarted = false
    private var pendingDeepLinkIntent: Intent? = null

    // The check-in reminder an "I'm OK" tap came from, cleared from the shade once the check-in succeeds.
    private var safetyOkNotificationId: Int? = null
    private var pendingLocationSignal: CancellationSignal? = null

    // LOC-1: the running one-shot fix (each enabled provider in turn, bounded); onStop and sign-out
    // cancel it.
    private var pendingFixJob: Job? = null

    // The ticket of a fix that answers an ask the member can see (the Location step, the Grid or Swipe
    // card, a heal or a retry), so a fix cut short by onStop is marked unanswered and asked again on
    // return. Null for the silent resume fix.
    private var pendingFixTicket: LocationFixTicket? = null

    // LOC-1: whether Android would have shown a rationale before the permission dialog, and when the
    // dialog was launched. Only "true before, false after" (the second "Don't allow") or a result that
    // came back with no dialog shown counts as blocked for good; a dismissed dialog is a plain refusal.
    private var rationaleBeforeAsk: Boolean? = null
    private var permissionAskLaunchedAt = 0L
    private var realtimeJobs: List<Job> = emptyList()

    // G3-E foreground location watch: built with the graph, running only while started, eligible and
    // already permitted (updateLocationWatch); onStop always stops it.
    private var locationWatch: AndroidForegroundLocationWatch? = null
    private val screenSecurity = AndroidScreenSecurity(this)
    private var locationFollower: ForegroundLocationFollower? = null
    private var locationWatchEligible = false
    private var pendingPickTarget: MediaPickTarget? = null
    private val locationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { permissions ->
            if (permissions.values.any { granted -> granted }) {
                submitCurrentLocation()
                updateLocationWatch()
            } else {
                // Blocked for good only when Android will not show the dialog again: the rationale went
                // from true before the ask to false after it (the second "Don't allow", or "Don't ask
                // again"), or the result came back so fast that no dialog was shown at all. A dismissed
                // dialog (back, a tap outside) leaves the rationale as it was, so it stays a plain
                // refusal and Share keeps asking. Unknown "before" (the activity was recreated during
                // the dialog) also counts as plain.
                val before = rationaleBeforeAsk
                rationaleBeforeAsk = null
                val noDialogShown = SystemClock.elapsedRealtime() - permissionAskLaunchedAt < NO_DIALOG_RESULT_MILLIS
                val blockedForGood = (before == true && !locationRationaleShown()) || (before != null && noDialogShown)
                appGraph?.pynapliAppGraph?.locationStateHolder?.markPermissionDenied(permanently = blockedForGood)
            }
        }

    private fun locationRationaleShown(): Boolean =
        shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) ||
            shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)

    private val locationSettingsAccess by lazy {
        LocationSettingsAccess(opener = AndroidLocationSettingsOpener(this))
    }

    // G3-F: the destination picker's live map, only when the build carries a basemap archive
    // (PYNAPLI_MAP_TILES_URL); without one the picker is search-only.
    private val destinationMapAccess by lazy {
        DestinationMapAccess.fromTilesUrl(AndroidDestinationMapRenderer(), BuildConfig.PYNAPLI_MAP_TILES_URL)
    }
    private val mediaPickerLauncher =
        registerForActivityResult(
            ActivityResultContracts.PickVisualMedia(),
        ) { uri ->
            handlePickedMedia(uri)
        }
    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) {
            activityScope.launch { appGraph?.pushRegistrationSync?.syncNow() }
            // A purchase that completed while the app was in the background is confirmed on return.
            activityScope.launch { appGraph?.syncUnfinishedPurchases() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge on EVERY API level, not just the ones we happen to test on.
        //
        // targetSdk 36 means Android 15+ (API 35+) draws this app edge-to-edge automatically and the
        // Android 16 opt-out is ignored, so the Compose UI is written for it — statusBarsPadding()
        // and navigationBarsPadding() across ~15 screens. But per Android's edge-to-edge guide, on
        // "Android 14 (API level 34) and lower, your app's UI does not draw underneath the system
        // bars and display cutouts by default"; that only happens if enableEdgeToEdge() asks for it.
        // minSdk is 23, so without this call the whole API 23-34 range renders differently from the
        // range we ship against — and every android-*-qa.ps1 script runs on an android-36 AVD, which
        // is precisely the one API level where the difference cannot show up.
        //
        // Forced dark rather than the default auto(): SystemBarStyle.auto picks system-bar icon
        // colours from the SYSTEM theme, but Pynapli is dark-first and unconditionally paints
        // the plum-night bg (#150E1B) behind them. On a device in light mode auto() would choose
        // dark icons over a near-black background. This matches the intent already stated by windowLightStatusBar
        // = false in styles.xml.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        // SEC-3 finding 46: discreet mode keeps the app's contents out of the recents preview.
        screenSecurity.setDiscreet(isDiscreetIconEnabled())
        // Build the DI graph off the main thread so onCreate doesn't block the first frame on
        // SQLDelight open + Ktor client creation + ~25 state holders. The boot splash shows until
        // the graph is ready, then the real app swaps in; any cold-launch deep link is replayed.
        pendingDeepLinkIntent = intent
        activityScope.launch {
            val graph = withContext(Dispatchers.Default) { AndroidAppGraph(applicationContext) }
            onAppGraphReady(graph)
        }
        setContent {
            when (val graph = appGraphState.value) {
                null -> PynapliBootSplash()
                else ->
                    ProvideLocationSettingsAccess(locationSettingsAccess) {
                        ProvideDestinationMapAccess(destinationMapAccess) {
                            // T4c: FLAG_SECURE while the venue roster or check-in sheets are open.
                            ProvideScreenSecurity(screenSecurity) {
                                PynapliApp(
                                    graph = graph.pynapliAppGraph,
                                    platform =
                                        PynapliPlatform(
                                            onUseCurrentLocation = ::requestCurrentLocation,
                                            onPickMediaForAlbum = ::pickMediaForAlbum,
                                            onPickConversationPhoto = ::pickConversationPhoto,
                                            onPickVerificationSelfie = ::pickVerificationSelfie,
                                            onSetDiscreetIcon = ::applyLauncherIcon,
                                            devLoginCredentials = graph.devLoginCredentials,
                                            testerDiagnosticLabel = graph.testerDiagnosticLabel,
                                        ),
                                )
                            }
                        }
                    }
            }
        }
    }

    private fun onAppGraphReady(graph: AndroidAppGraph) {
        appGraph = graph
        graph.attachBillingActivity(this)
        graph.attachSignInActivity(this)
        activityScope.launch { graph.pushRegistrationSync.followSessionAndSettings() }
        // The notification ask waits for the first Grid (a short dwell) or the first conversation,
        // so it never lands on the sign-up Location step; Grid time counts only while started.
        graph.appInForeground.value = isStarted
        activityScope.launch { graph.notificationAskTiming.run() }
        activityScope.launch {
            graph.pushRegistrationSync.notificationPermissionWanted.collectLatest { wanted ->
                if (wanted) requestNotificationPermissionIfUseful()
            }
        }
        // A successful check-in (the "I'm OK" action or in-app) makes the member's own due/overdue
        // reminders stale; an action tap never auto-cancels, so clear them here.
        activityScope.launch {
            val safetyCheckIn = graph.pynapliAppGraph.playingTonightStateHolder?.safetyCheckIn ?: return@launch
            safetyCheckIn.checkedIn.collect {
                PynapliNotificationDeepLinks.cancelOwnCheckInReminders(applicationContext, safetyOkNotificationId)
                safetyOkNotificationId = null
            }
        }
        pendingDeepLinkIntent?.let { handleNotificationDeepLink(it, graph) }
        pendingDeepLinkIntent = null
        if (isStarted) startRealtimeStreams(graph)
        val follower = graph.pynapliAppGraph.foregroundLocationFollower(activityScope, ::hasLocationPermission)
        locationFollower = follower
        locationWatch = AndroidForegroundLocationWatch(applicationContext, follower::onFix, onLost = follower::stop)
        // Sign-in, sign-out, the sign-up stepper and the first live Grid answer flip eligibility while
        // the app is in front; each flip starts or stops the watch.
        activityScope.launch {
            graph.pynapliAppGraph.foregroundLocationWatchEligible().collect { eligible ->
                locationWatchEligible = eligible
                updateLocationWatch()
            }
        }
        // Cold start counts as a return: onStart ran before the graph existed, so once the stored
        // session has settled, send a fresh fix the same silent way (only if it changed cell). Waits
        // (bounded) for the first live Grid answer: it is the only signal that the server already holds
        // this account's location (silentLocationRefreshAllowed), and null blocks.
        activityScope.launch {
            val settled = graph.authStateHolder.state.first { !it.isCheckingSession }
            if (!settled.authenticated) return@launch
            withTimeoutOrNull(COLD_START_GRID_ANSWER_WAIT_MILLIS) {
                graph.pynapliAppGraph.gridStateHolder.serverHasLocation
                    .first { it != null }
            }
            refreshLocationOnResume()
        }
        // LOC-1: signing out (or another account signing in) cancels a running fix, so it can never be
        // sent for the wrong account; the ticket check in submitAndRefresh covers one already landing.
        activityScope.launch {
            graph.authStateHolder.state
                .map { it.session?.userId }
                .distinctUntilChanged()
                .drop(1)
                .collect { cancelPendingFix() }
        }
        // LOC-1 silent heal: the Grid or Swipe answered LOCATION_REQUIRED (no server location: a first
        // fix that failed, a sign-up resumed past the Location step) outside the stepper. With the
        // permission already granted one fix is taken and sent, no dialog (refreshLocationOnResume
        // checks it, and that no fix is already running).
        activityScope.launch {
            graph.pynapliAppGraph.silentLocationHealWanted().collect { wanted ->
                if (wanted) refreshLocationOnResume()
            }
        }
        // Swap the boot splash for the real app last, once the graph's collaborators are wired.
        appGraphState.value = graph
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val graph = appGraph
        if (graph != null) {
            handleNotificationDeepLink(intent, graph)
        } else {
            pendingDeepLinkIntent = intent
        }
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        AppForegroundSignal.foregroundSinceElapsedMillis = SystemClock.elapsedRealtime()
        appGraph?.appInForeground?.value = true
        appGraph?.setAppVisible(true)
        appGraph?.let { startRealtimeStreams(it) }
        // Re-sync push on every foreground so a rotated FCM token is re-registered (see
        // PushRegistrationSync.syncNow); fingerprint-guarded, so a no-op when nothing changed.
        activityScope.launch { appGraph?.pushRegistrationSync?.syncNow() }
        // The sockets were closed while stopped, so nothing that happened meanwhile arrived:
        // refetch the inbox, open chat, Activity, links, hub and an open Tonight feed.
        activityScope.launch { appGraph?.onAppForegrounded() }
        // Back from Settings with location now allowed (or turned on)? The unanswered ask is retried on
        // its own. Otherwise: no server location yet, the silent heal; moved while away, a fresh fix
        // sent only when its cell changed. See refreshLocationOnResume.
        refreshLocationOnResume()
        // Keep following while in front (G3-E): a member on a streetcar sees the Grid move with them.
        updateLocationWatch()
    }

    // runCatchingCancellable, not runCatching: onStop() cancels all three of these jobs, and plain
    // runCatching catches the resulting CancellationException and returns normally — swallowing the
    // very signal that is supposed to unwind the coroutine. These are the sites where it matters
    // most (an actual lifecycle cancellation, twice per app switch), and they were the ones the
    // original sweep missed.
    private fun startRealtimeStreams(graph: AndroidAppGraph) {
        // Already running: keep the live sockets. If any stream stopped, restart the set.
        if (realtimeJobs.isNotEmpty() && realtimeJobs.all { it.isActive }) return
        realtimeJobs.forEach { it.cancel() }
        realtimeJobs = graph.startRealtime(activityScope)
    }

    // MC-VO: losing focus (the notification shade, recents, another app in split screen) closes an open view-once
    // photo at once, not only a full stop; the view is already spent. Nothing the viewer does pauses the Activity
    // (its sheet is a dialog window of this Activity).
    override fun onPause() {
        super.onPause()
        appGraph?.onAppLostFocus()
    }

    override fun onStop() {
        isStarted = false
        AppForegroundSignal.foregroundSinceElapsedMillis = null
        appGraph?.appInForeground?.value = false
        // AC-2 badges (A10): the in-app polls stop too, so a backgrounded member never looks Online through them.
        appGraph?.setAppVisible(false)
        pendingLocationSignal?.cancel()
        pendingLocationSignal = null
        val cutShort = pendingFixTicket?.takeIf { pendingFixJob?.isActive == true }
        if (cutShort != null) appGraph?.pynapliAppGraph?.locationStateHolder?.markUnavailable(cutShort)
        pendingFixJob?.cancel()
        pendingFixJob = null
        pendingFixTicket = null
        locationWatch?.stop()
        locationFollower?.stop()
        realtimeJobs.forEach { it.cancel() }
        realtimeJobs = emptyList()
        super.onStop()
    }

    override fun onDestroy() {
        pendingLocationSignal?.cancel()
        pendingLocationSignal = null
        pendingFixJob?.cancel()
        pendingFixJob = null
        locationWatch?.stop()
        locationFollower?.stop()
        appGraph?.detachBillingActivity(this)
        appGraph?.detachSignInActivity(this)
        activityScope.cancel()
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfUseful() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val preferences = getSharedPreferences(NOTIFICATION_PERMISSION_PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) return

        preferences.edit { putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true) }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun handleNotificationDeepLink(
        intent: Intent?,
        graph: AndroidAppGraph,
    ) {
        if (intent == null) return
        // Our own PendingIntents name MainActivity and carry the deep-link extras; a launcher-alias start
        // (any app can send one) gets only the navigation-only raw-`kind` fallback. See deepLinkForLaunch.
        val link = PynapliNotificationDeepLinks.deepLinkForLaunch(intent) ?: return
        when (link.target) {
            AppDeepLinkStateHolder.TARGET_ACTIVITY -> {
                graph.deepLinkStateHolder.openActivity(
                    tab = PynapliNotificationDeepLinks.activityTabFor(link.activityTab),
                    openActorUserId = link.openActorUserId,
                )
            }

            AppDeepLinkStateHolder.TARGET_MESSAGES -> {
                graph.deepLinkStateHolder.openMessages(conversationId = link.conversationId)
            }

            // Partner invites open the screen where they are answered, not the Activity list.
            AppDeepLinkStateHolder.TARGET_TONIGHT -> graph.deepLinkStateHolder.openTonight()

            AppDeepLinkStateHolder.TARGET_PSYNC -> graph.deepLinkStateHolder.openPsync()

            AppDeepLinkStateHolder.TARGET_SAFETY -> graph.deepLinkStateHolder.openSafety()

            // Reached only from our own "I'm OK" PendingIntent (deepLinkForLaunch). The reminder it came from
            // is cleared once the check-in succeeds (onAppGraphReady).
            AppDeepLinkStateHolder.TARGET_SAFETY_OK -> {
                safetyOkNotificationId = PynapliNotificationDeepLinks.notificationIdFromIntent(intent)
                graph.deepLinkStateHolder.openSafetyOk()
            }

            AppDeepLinkStateHolder.TARGET_PARTNER -> graph.deepLinkStateHolder.openPartner()
        }
    }

    private fun pickMediaForAlbum(kind: MediaAlbumKindUi) = launchPhotoPicker(MediaPickTarget.Album(kind))

    private fun pickConversationPhoto() = launchPhotoPicker(MediaPickTarget.Conversation)

    // The existing system photo picker (no camera library): the person picks the selfie they just took.
    private fun pickVerificationSelfie() = launchPhotoPicker(MediaPickTarget.VerificationSelfie)

    private fun launchPhotoPicker(target: MediaPickTarget) {
        pendingPickTarget = target
        mediaPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun isDiscreetIconEnabled(): Boolean =
        runCatching {
            packageManager.getComponentEnabledSetting(ComponentName(this, "$packageName.DiscreetLauncherAlias")) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }.getOrDefault(false)

    private fun applyLauncherIcon(discreet: Boolean) {
        runCatching {
            val defaultAlias = ComponentName(this, "$packageName.DefaultLauncherAlias")
            val discreetAlias = ComponentName(this, "$packageName.DiscreetLauncherAlias")
            // Enable the target alias FIRST, then disable the other, so exactly one
            // launcher alias is enabled at all times and the icon never disappears.
            val enabledAlias = if (discreet) discreetAlias else defaultAlias
            val disabledAlias = if (discreet) defaultAlias else discreetAlias
            packageManager.setComponentEnabledSetting(
                enabledAlias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            packageManager.setComponentEnabledSetting(
                disabledAlias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            screenSecurity.setDiscreet(discreet)
        }.onFailure { error ->
            Log.w(TAG, "Failed to apply discreet launcher icon (discreet=$discreet)", error)
        }
    }

    private fun handlePickedMedia(uri: Uri?) {
        val graph = appGraph ?: return
        val target = pendingPickTarget ?: return
        pendingPickTarget = null
        if (uri == null) return

        activityScope.launch {
            // Off Main: Photo Picker URIs can be cloud-backed, so the read can block long enough to ANR.
            val pickedMedia = withContext(Dispatchers.IO) { readPickedImage(uri) }
            graph.pickedMediaRouter.deliver(target, pickedMedia)
        }
    }

    private fun requestCurrentLocation() {
        if (hasLocationPermission()) {
            submitCurrentLocation()
        } else {
            appGraph?.pynapliAppGraph?.locationStateHolder?.beginUpdate()
            rationaleBeforeAsk = locationRationaleShown()
            permissionAskLaunchedAt = SystemClock.elapsedRealtime()
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun submitCurrentLocation() {
        val locationStateHolder = appGraph?.pynapliAppGraph?.locationStateHolder ?: return
        if (!hasLocationPermission()) {
            locationStateHolder.markPermissionDenied()
            return
        }

        // LOC-1: tied to the account signed in now; null (signed out) takes no fix at all.
        val ticket = locationStateHolder.beginFix() ?: return
        val locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        if (!LocationManagerCompat.isLocationEnabled(locationManager)) {
            // The device-wide location switch is off: no app can get a fix.
            locationStateHolder.markServicesOff(ticket)
            return
        }

        val lastKnownLocation = locationManager.newestLastKnownLocation()
        if (lastKnownLocation != null) {
            submitDeviceLocation(lastKnownLocation, ticket)
            return
        }

        val providers = locationManager.fixProviders()
        if (providers.isEmpty()) {
            // Location is on but no provider can give a fix (a device with neither network nor GPS):
            // Settings would show the switch already on, so this is "no fix", with Try again.
            locationStateHolder.markUnavailable(ticket)
            return
        }

        requestFreshFix(locationManager, providers, ticket) { currentLocation ->
            if (currentLocation == null) {
                locationStateHolder.markUnavailable(ticket)
            } else {
                submitDeviceLocation(currentLocation, ticket)
            }
        }
    }

    /**
     * LOC-1 reliable first fix: one cancellable one-shot request per enabled provider in turn
     * ([fixProviders]: network, then GPS, then fused), each bounded by
     * [FRESH_FIX_PROVIDER_TIMEOUT_MILLIS], so a network provider with no answer indoors no longer ends
     * the ask while another could still give one. `LocationManagerCompat` makes the one-shot work
     * below API 30 too (it was an instant "not available" there). onStop and sign-out cancel it.
     * [onResult] gets null when no provider gave a fix in time. [ticket] is the visible ask's (null for
     * the silent resume fix).
     */
    private fun requestFreshFix(
        locationManager: LocationManager,
        providers: List<String>,
        ticket: LocationFixTicket?,
        onResult: (Location?) -> Unit,
    ) {
        pendingFixJob?.cancel()
        pendingLocationSignal?.cancel()
        pendingFixTicket = ticket
        pendingFixJob =
            activityScope.launch {
                var fix: Location? = null
                for (provider in providers) {
                    fix = withTimeoutOrNull(FRESH_FIX_PROVIDER_TIMEOUT_MILLIS) { currentLocationFrom(locationManager, provider) }
                    if (fix != null) break
                }
                pendingLocationSignal = null
                pendingFixJob = null
                pendingFixTicket = null
                onResult(fix)
            }
    }

    /** LOC-1: sign-out (or another account) cancels a running fix; the holder's reset clears its state. */
    private fun cancelPendingFix() {
        pendingLocationSignal?.cancel()
        pendingLocationSignal = null
        pendingFixJob?.cancel()
        pendingFixJob = null
        pendingFixTicket = null
    }

    /** One provider's one-shot fix, or null; cancelling the caller cancels the OS request. */
    @SuppressLint("MissingPermission")
    private suspend fun currentLocationFrom(
        locationManager: LocationManager,
        provider: String,
    ): Location? =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            pendingLocationSignal = signal
            continuation.invokeOnCancellation { signal.cancel() }
            try {
                LocationManagerCompat.getCurrentLocation(
                    locationManager,
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(this),
                ) { location: Location? ->
                    if (continuation.isActive) continuation.resume(location)
                }
            } catch (_: SecurityException) {
                // Revoked between the check and the call.
                if (continuation.isActive) continuation.resume(null)
            } catch (_: IllegalArgumentException) {
                // The provider went away between the check and the call.
                if (continuation.isActive) continuation.resume(null)
            }
        }

    private fun isFixPending(): Boolean = pendingFixJob?.isActive == true

    private fun locationServicesOn(): Boolean = LocationManagerCompat.isLocationEnabled(getSystemService(Context.LOCATION_SERVICE) as LocationManager)

    private fun submitDeviceLocation(
        currentLocation: Location,
        ticket: LocationFixTicket,
    ) {
        val graph = appGraph ?: return
        activityScope.launch {
            // Dropped inside when the account that asked is no longer the one signed in.
            graph.pynapliAppGraph.locationStateHolder.submitAndRefresh(
                DeviceLocation(
                    latitude = currentLocation.latitude,
                    longitude = currentLocation.longitude,
                    accuracyMeters = currentLocation.accuracyMetersOrNull(),
                ),
                graph.pynapliAppGraph.gridStateHolder,
                ticket,
            )
        }
    }

    /**
     * What a return to the foreground does with location (GRID_IMPLEMENTATION_SPEC, Location Strategy;
     * LOC-1). Never prompts: every branch needs the permission already granted.
     * - The services-off banner is shown or cleared ([servicesOffNoticeWanted]).
     * - An ask that ended without a location (a refusal, services off, no fix) is asked again, visibly,
     *   now that the permission is granted ([locationRetryOnReturnAllowed]): coming back from Settings
     *   on the Location step or the Grid card simply works, and the stale error and blocked reason go.
     * - The server holds no location for this account ([silentLocationHealAllowed]): one visible fix,
     *   sent with submitAndRefresh, no dialog.
     * - Otherwise the silent refresh ([silentLocationRefreshAllowed]): no progress, no errors, sent only
     *   on a new cell. Fixes are never logged.
     */
    private fun refreshLocationOnResume() {
        val graph = appGraph ?: return
        if (!isStarted) return
        val app = graph.pynapliAppGraph
        val granted = hasLocationPermission()
        app.locationStateHolder.setServicesOffNotice(
            app.servicesOffNoticeWanted(osPermissionGranted = granted, locationServicesOn = locationServicesOn()),
        )
        if (isFixPending()) return
        when {
            app.locationRetryOnReturnAllowed(granted) -> submitCurrentLocation()
            app.silentLocationHealAllowed(granted) -> submitCurrentLocation()
            app.silentLocationRefreshAllowed(granted) -> takeResumeFix()
        }
    }

    /** A recent last-known fix as is; otherwise the cancellable one-shot request (onStop cancels it). */
    @SuppressLint("MissingPermission")
    private fun takeResumeFix() {
        if (!isStarted || isFixPending() || !hasLocationPermission()) return
        val locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!LocationManagerCompat.isLocationEnabled(locationManager)) return

        val lastKnownLocation = locationManager.newestLastKnownLocation()
        val lastKnownAgeNanos = lastKnownLocation?.let { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos }
        if (lastKnownLocation != null && lastKnownAgeNanos != null && lastKnownAgeNanos < RESUME_FIX_MAX_AGE_NANOS) {
            refreshDeviceLocationSilently(lastKnownLocation)
            return
        }
        val providers = locationManager.fixProviders()
        if (providers.isEmpty()) return
        requestFreshFix(locationManager, providers, ticket = null) { currentLocation ->
            currentLocation?.let(::refreshDeviceLocationSilently)
        }
    }

    private fun refreshDeviceLocationSilently(currentLocation: Location) {
        val graph = appGraph ?: return
        // Checked again: a one-shot fix can take seconds, and a sign-up or sign-out may have happened.
        if (!graph.pynapliAppGraph.silentLocationRefreshAllowed(hasLocationPermission())) return
        activityScope.launch {
            graph.pynapliAppGraph.locationStateHolder.refreshInBackground(
                DeviceLocation(
                    latitude = currentLocation.latitude,
                    longitude = currentLocation.longitude,
                    accuracyMeters = currentLocation.accuracyMetersOrNull(),
                ),
                graph.pynapliAppGraph.gridStateHolder,
            )
        }
    }

    /**
     * Foreground location watch (G3-E): runs while started, eligible ([foregroundLocationWatchEligible]:
     * signed in, not in the sign-up stepper, the server already holding this account's location) and
     * the permission already granted. Never asks for it. onStop stops it regardless.
     */
    private fun updateLocationWatch() {
        val watch = locationWatch ?: return
        if (isStarted && locationWatchEligible && hasLocationPermission()) {
            watch.start()
        } else {
            watch.stop()
            locationFollower?.stop()
        }
    }

    /**
     * The providers a one-shot fix is asked from, in order: network (fast indoors), GPS, then fused
     * (API 31+, the only one on some devices without Play services). Only those present and enabled.
     * Whether location is on at all is [LocationManagerCompat.isLocationEnabled], not this list.
     */
    private fun LocationManager.fixProviders(): List<String> {
        val candidates =
            buildList {
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.GPS_PROVIDER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            }
        val present = runCatching { allProviders }.getOrDefault(emptyList())
        return candidates.filter { provider ->
            provider in present && runCatching { isProviderEnabled(provider) }.getOrDefault(false)
        }
    }

    /**
     * The newest last-known fix from any enabled provider, passive included (free: it only reads what
     * another app already asked for). Passive is never asked for a fresh fix: it would just wait.
     */
    @SuppressLint("MissingPermission")
    private fun LocationManager.newestLastKnownLocation(): Location? =
        (fixProviders() + LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider ->
                runCatching { getLastKnownLocation(provider) }.getOrNull()
            }.newestOrNull()

    private fun Location.accuracyMetersOrNull(): Int? = if (hasAccuracy()) accuracy.toInt() else null

    private fun List<Location>.newestOrNull(): Location? = maxWithOrNull(compareBy<Location> { it.time }.thenBy { it.elapsedRealtimeNanos })

    private fun readPickedImage(uri: Uri): PickedMediaForUpload? =
        runCatching {
            val contentType = contentResolver.getType(uri)?.lowercase() ?: "image/jpeg"
            val bytes =
                contentResolver.openInputStream(uri)?.use { input ->
                    input.readBytes()
                } ?: return null
            val bounds =
                BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

            PickedMediaForUpload(
                contentType = contentType,
                byteSize = bytes.size.toLong(),
                pixelWidth = bounds.outWidth.takeIf { it > 0 },
                pixelHeight = bounds.outHeight.takeIf { it > 0 },
                bytes = bytes,
            )
        }.getOrNull()
}

private const val NOTIFICATION_PERMISSION_PREFERENCES = "pynapli_notification_permission"
private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "requested"
private const val TAG = "MainActivity"

// A last-known fix younger than this is fresh enough for the resume refresh (no new GPS work).
private const val RESUME_FIX_MAX_AGE_NANOS = 2L * 60 * 1_000_000_000

// LOC-1: how long each provider gets for a one-shot fix before the next one is tried (network, GPS,
// fused: three at most).
private const val FRESH_FIX_PROVIDER_TIMEOUT_MILLIS = 15_000L

// LOC-1: a permission result faster than this came back with no dialog shown (Android had already
// stopped asking), so the refusal is blocked for good.
private const val NO_DIALOG_RESULT_MILLIS = 300L

// How long a cold start waits for the first live Grid answer before deciding on the resume refresh.
private const val COLD_START_GRID_ANSWER_WAIT_MILLIS = 20_000L
