package com.pynapli.web

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import com.pynapli.app.PynapliApp
import com.pynapli.app.PynapliPlatform
import com.pynapli.app.PynapliRoutes
import com.pynapli.app.design.ProvidePynapliWebFontFamily
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.design.PynapliWindowSizeClass
import com.pynapli.app.design.configurePynapliWebResources
import com.pynapli.app.design.currentPynapliWindowSizeClass
import com.pynapli.app.design.pynapliTextScaleForBrowserFont
import com.pynapli.app.design.rememberPynapliWebFontFamily
import com.pynapli.app.location.DestinationMapAccess
import com.pynapli.app.location.LocationSettingsAccess
import com.pynapli.app.location.ProvideDestinationMapAccess
import com.pynapli.app.location.ProvideLocationSettingsAccess
import com.pynapli.app.location.foregroundLocationFollower
import com.pynapli.app.location.foregroundLocationWatchEligible
import com.pynapli.app.location.locationRetryOnReturnAllowed
import com.pynapli.app.location.silentLocationHealAllowed
import com.pynapli.app.location.silentLocationHealWanted
import com.pynapli.app.location.silentLocationRefreshAllowed
import com.pynapli.app.media.PickedMediaRouter
import com.pynapli.app.messages.unreadBadgeCount
import com.pynapli.app.messages.unreadTabTitle
import com.pynapli.shared.core.result.runCatchingCancellable
import com.pynapli.web.location.WebDestinationMapRenderer
import com.pynapli.web.location.webMapTilesUrl
import com.pynapli.web.platform.browserDefaultFontSizePx
import com.pynapli.web.platform.documentVisible
import com.pynapli.web.platform.markBundleHoldsSplash
import com.pynapli.web.platform.onDocumentVisibilityChange
import com.pynapli.web.platform.onDocumentVisible
import com.pynapli.web.platform.onWindowBlur
import com.pynapli.web.platform.setAppBadge
import com.pynapli.web.platform.setDocumentTitle
import com.pynapli.web.platform.signalAppPainted
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val graph = WebAppGraph()
    val appScope = MainScope()
    val onboarding = graph.onboardingStateHolder
    val router =
        WebUrlRouter(
            deepLinks = graph.deepLinkStateHolder,
            // Browser back inside the sign-up stepper (B6). UNDISPATCHED runs stepBack's state change
            // before this returns (it changes state before its first suspension), so the router reads
            // the resulting step right away; the store cleanup finishes on its own.
            signupStepBack = {
                appScope.launch(start = CoroutineStart.UNDISPATCHED) { onboarding.stepBack() }
                onboarding.state.value
                    .takeIf { it.active }
                    ?.let { PynapliRoutes.signupPath(it.step) }
            },
        )
    router.start()
    val locationAdapter =
        WebLocationAdapter(
            locationStateHolder = graph.pynapliAppGraph.locationStateHolder,
            gridStateHolder = graph.pynapliAppGraph.gridStateHolder,
            scope = appScope,
            silentRefreshAllowed = { granted -> graph.pynapliAppGraph.silentLocationRefreshAllowed(granted) },
            // The watch starts only after the Permissions API said granted, and a revocation stops it.
            follower = graph.pynapliAppGraph.foregroundLocationFollower(appScope) { true },
        )
    val mediaPicker =
        WebMediaPicker(
            router =
                PickedMediaRouter(
                    graph.pynapliAppGraph.mediaAlbumsStateHolder,
                    graph.pynapliAppGraph.conversationStateHolder,
                    graph.pynapliAppGraph.photoVerificationStateHolder,
                    graph.pynapliAppGraph.coupleVerificationStateHolder,
                ),
            scope = appScope,
        )

    // Realtime convenience deltas (WEB_PWA_GAMEPLAN.md W3.2). The clients wait for a
    // session token with backoff, so starting at boot is safe pre-login.
    //
    // Unlike Android and iOS, these are never stopped: a hidden browser tab keeps its socket, and
    // the shell has no teardown hook. That is a deliberate difference, not a gap — but it does mean
    // a backgrounded tab still holds a presence connection, so revisit it if presence counts or
    // socket load look inflated on web. runCatchingCancellable for the same reason as the other two
    // shells: appScope is app-lifetime today, and a swallowed cancellation would be a silent trap
    // the moment that stops being true.
    graph.startRealtime(appScope)
    // The Grid's 60 s liveness refresh is one of those jobs; a hidden tab pauses it, since a browser
    // never cancels the jobs the way Android and iOS do in the background.
    graph.setAppVisible(documentVisible())
    val tabVisible = MutableStateFlow(documentVisible())
    onDocumentVisibilityChange { visible ->
        // A hidden tab also closes an open view-once photo, directly (no frames run in a hidden tab).
        graph.setAppVisible(visible)
        tabVisible.value = visible
    }
    // MC-VO: the browser window losing focus (another window, a capture tool on another screen) closes it too.
    onWindowBlur { graph.onAppLostFocus() }
    // G3-E foreground location watch: only while the tab is visible and the account is eligible
    // (signed in, no sign-up stepper, the server already holding its location); a hidden tab clears it.
    appScope.launch {
        combine(graph.pynapliAppGraph.foregroundLocationWatchEligible(), tabVisible) { eligible, visible -> eligible && visible }
            .distinctUntilChanged()
            .collect { wanted -> locationAdapter.setWatchWanted(wanted) }
    }
    // LOC-1 silent heal: LOCATION_REQUIRED outside the stepper with the site already allowed: one fix,
    // no prompt (the adapter checks the Permissions API first).
    appScope.launch {
        combine(graph.pynapliAppGraph.silentLocationHealWanted(), tabVisible) { wanted, visible -> wanted && visible }
            .distinctUntilChanged()
            .collect { heal ->
                if (heal) locationAdapter.askIfAlreadyGranted { graph.pynapliAppGraph.silentLocationHealAllowed(true) }
            }
    }

    // MC-6: unread messages in the tab title ("(3) Pynapli") and on the installed app's icon; plain while signed out.
    appScope.launch {
        unreadBadgeCount(
            signedIn = graph.authStateHolder.state.map { it.authenticated },
            unread =
                graph.pynapliAppGraph.messagesStateHolder.state
                    .map { it.unreadCount },
        ).collect { unread ->
            setDocumentTitle(unreadTabTitle(unread))
            setAppBadge(unread)
        }
    }

    // Another tab signing out (or in as someone else) ends this tab's session, never hands it over.
    graph.followSessionChangesFromOtherTabs(appScope)

    // Tab wake: HTTP stays canonical, so returning to a backgrounded tab refetches
    // state the throttled socket may have missed (the stream clients reconnect on
    // their own backoff).
    onDocumentVisible {
        appScope.launch { graph.onAppForegrounded() }
        // LOC-1: back from the site settings with location now allowed? The unanswered ask is retried.
        // Otherwise, moved while the tab was hidden? Silent, granted-only, sent only on a new cell.
        if (graph.authStateHolder.state.value.authenticated) {
            if (graph.pynapliAppGraph.locationStateHolder.state.value.askUnanswered) {
                locationAdapter.askIfAlreadyGranted { graph.pynapliAppGraph.locationRetryOnReturnAllowed(true) }
            } else {
                locationAdapter.refreshIfAlreadyGranted()
            }
        }
    }
    // A page load signed in counts as a return too (the same silent, granted-only refresh).
    appScope.launch {
        val settled = graph.authStateHolder.state.first { !it.isCheckingSession }
        if (!settled.authenticated) return@launch
        // Bounded wait for the first live Grid answer: the only signal that the server holds a location.
        withTimeoutOrNull(20_000L) {
            graph.pynapliAppGraph.gridStateHolder.serverHasLocation
                .first { it != null }
        }
        locationAdapter.refreshIfAlreadyGranted()
    }

    // A direct /signup link starts the create-account stepper — but only once the
    // session restore settles signed-out; an authenticated visitor lands normally.
    if (router.initialPathWasSignup) {
        appScope.launch {
            val settled = graph.authStateHolder.state.first { !it.isCheckingSession }
            if (!settled.authenticated) {
                graph.onboardingStateHolder.startCreateAccount()
            }
        }
    }

    // Compose resources (the Manrope fonts, the map style) come from the site root, so deep links work.
    configurePynapliWebResources()

    // Before the viewport mounts, so index.html's boot supervisor sees it when the app's container fills.
    markBundleHoldsSplash()
    ComposeViewport(viewportContainerId = "pynapli-app") {
        // UI-2: nothing is drawn until Manrope is in (or FONT_WAIT_MS passes), while index.html keeps
        // the boot splash over the canvas, so there is no fallback-font frame and no visible swap.
        // The bytes are loaded by rememberPynapliWebFontFamily, which never throws: a failed fetch
        // gives FontFamily.Default, and so does running out of time (Manrope then swaps in late).
        val loadedFamily = rememberPynapliWebFontFamily()
        var waitedTooLong by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(FONT_WAIT_MS)
            waitedTooLong = true
        }
        val family = loadedFamily ?: if (waitedTooLong) FontFamily.Default else return@ComposeViewport
        LaunchedEffect(Unit) {
            // Two frames: the first lays out with the resolved family, the second is on screen.
            withFrameNanos { }
            withFrameNanos { }
            signalAppPainted()
        }
        // One family for everything on the page, the install pill included (it sits outside
        // PynapliApp's own theme, so it gets this one rather than Material's default face).
        ProvidePynapliWebFontFamily(family) {
            PynapliTheme {
                WithBrowserTextScale {
                    Box(modifier = Modifier.fillMaxSize()) {
                        WebAppContent(graph, router, locationAdapter, mediaPicker)
                        /*
                         * Floats clear of the compact bottom bar; on wide windows it sits in the corner.
                         *
                         * 96dp cleared the nav bar but NOT the controls sitting directly above it, so on a
                         * phone browser the pill landed on top of Swipe's Like/Pineapple buttons and the
                         * conversation composer's send button. Verified by tapping exactly where Like is drawn:
                         * the pill swallowed the tap and the card did not advance — a first-time visitor's
                         * first Like silently did nothing, on the app's primary action.
                         *
                         * Cleared unconditionally at Compact rather than per-route. A "surfaces that have a
                         * bottom action bar" list is the same shape as the bug that made the Grid skeleton
                         * hardcode 3 columns: correct when written, silently wrong the moment a surface grows
                         * one. One clearance tall enough for the tallest bottom control cannot drift, and the
                         * cost is only that a dismissible promo floats slightly higher on surfaces that did
                         * not need it.
                         */
                        val compact = currentPynapliWindowSizeClass() == PynapliWindowSizeClass.Compact
                        WebInstallAffordance(
                            modifier =
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(
                                        end = 16.dp,
                                        bottom = if (compact) CompactInstallBottomInset else 24.dp,
                                    ),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Honors the browser's font-size setting (see pynapliTextScaleForBrowserFont) for everything on the
 * page, the install pill included. Read once: a browser applies a changed setting on reload anyway.
 */
@androidx.compose.runtime.Composable
private fun WithBrowserTextScale(content: @androidx.compose.runtime.Composable () -> Unit) {
    val textScale = remember { pynapliTextScaleForBrowserFont(browserDefaultFontSizePx()) }
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * textScale), content = content)
}

/**
 * How long the first paint waits for the brand font before drawing with the fallback face. Fonts
 * normally arrive right after the wasm bundle (the service worker precaches them); this only bounds
 * a slow fetch (a failed one resolves to the fallback at once). index.html lifts its splash on its
 * own a little after this as a backstop.
 */
private const val FONT_WAIT_MS = 3_000L

/**
 * Bottom inset for the install pill at Compact.
 *
 * Measured at 390x844: the bottom nav occupies the last ~70dp and Swipe's action row sits directly
 * above it, spanning roughly 96–144dp from the bottom edge. 160dp clears both with margin. Keep it
 * above the tallest bottom-anchored control on any surface — if one ever grows past this, the
 * symptom is a swallowed tap, not a visual glitch, so it will not be obvious.
 */
private val CompactInstallBottomInset = 160.dp

@androidx.compose.runtime.Composable
private fun WebAppContent(
    graph: WebAppGraph,
    router: WebUrlRouter,
    locationAdapter: WebLocationAdapter,
    mediaPicker: WebMediaPicker,
) {
    // A page cannot open the browser's site settings, so a blocked location gets directions instead.
    ProvideLocationSettingsAccess(WebLocationSettingsAccess) {
        // G3-F: the destination picker's live map, only when index.html names a basemap archive.
        ProvideDestinationMapAccess(WebDestinationMapAccess) {
            PynapliApp(
                graph = graph.pynapliAppGraph,
                platform =
                    PynapliPlatform(
                        onUseCurrentLocation = locationAdapter::requestCurrentLocation,
                        onPickMediaForAlbum = mediaPicker::pickForAlbum,
                        onPickConversationPhoto = mediaPicker::pickConversationPhoto,
                        onPickVerificationSelfie = mediaPicker::pickVerificationSelfie,
                        // Founder-locked web behavior: Store is read-only; browsers have no launcher icon.
                        storePurchasesAvailable = false,
                        discreetIconSupported = false,
                        devLoginCredentials = graph.devLoginCredentials,
                        testerDiagnosticLabel = graph.testerDiagnosticLabel,
                        onNavigationRouteChanged = router::onRouteChanged,
                    ),
            )
        }
    }
}

private val WebDestinationMapAccess: DestinationMapAccess? by lazy {
    DestinationMapAccess.fromTilesUrl(WebDestinationMapRenderer(), webMapTilesUrl())
}

private val WebLocationSettingsAccess =
    LocationSettingsAccess(
        blockedHint =
            "Your browser is blocking location for this site. Allow it in the site settings " +
                "(the icon beside the address), then tap Share my location again.",
    )
