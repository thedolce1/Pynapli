package com.pynapli.app

import androidx.compose.ui.window.ComposeUIViewController
import com.pynapli.app.location.DestinationMapAccess
import com.pynapli.app.location.IosDestinationMapFactory
import com.pynapli.app.location.IosDestinationMapRenderer
import com.pynapli.app.location.IosLocationSettingsAccess
import com.pynapli.app.location.ProvideDestinationMapAccess
import com.pynapli.app.location.ProvideLocationSettingsAccess
import com.pynapli.app.media.MediaAlbumKindUi
import com.pynapli.app.security.ProvideScreenSecurity
import com.pynapli.shared.core.config.PynapliConfig
import platform.UIKit.UIViewController

/**
 * The whole iOS entry point, in Kotlin, so the Swift shell stays tiny.
 *
 * Swift's job reduces to: build a [PynapliConfig], supply an install id and a few platform
 * callbacks, and present the returned `UIViewController`. Everything else — the graph, the theme,
 * navigation, all five surfaces — is the shared Compose app that Android and web already run.
 *
 * Deliberately mirrors how `MainActivity` and `Main.kt` call `PynapliApp`: one [PynapliAppGraph] and
 * one [PynapliPlatform]. If those grow, this does not change shape.
 *
 * STATUS: type-checked by `compileKotlinIosSimulatorArm64` on Windows; never linked or run, because
 * producing a framework requires macOS. See docs/IOS_BRINGUP_PLAN.md.
 */
object IosPynapliEntry {
    /**
     * SEC-7 (#2): sensitive screens report here; the Swift shell sets
     * [IosScreenSecurity.onSensitiveScreenChanged] to blur them while the screen is being captured.
     */
    val screenSecurity: IosScreenSecurity = IosScreenSecurity()

    /**
     * Builds the graph once. Hold the result for the app's lifetime — constructing it twice would
     * open a second SQLDelight connection and a second set of WebSocket clients.
     *
     * @param keychain the shell's Keychain access. Omitting it leaves session tokens in **plaintext**
     *   (see [IosAppGraph]) — acceptable for a first bring-up build, never for one a user installs.
     */
    fun createGraph(
        config: PynapliConfig,
        installId: String,
        keychain: IosKeychainBridge? = null,
    ): IosAppGraph =
        IosAppGraph(
            pynapliConfig = config,
            installId = installId,
            keychain = keychain,
        )

    /**
     * The root view controller.
     *
     * @param onUseCurrentLocation Swift asks CoreLocation for a one-shot fix (requesting When-In-Use
     *   authorization if needed: this is the only place that asks). Kotlin has already started the fix
     *   (progress, the account guard) before calling it, so it must end in exactly one of
     *   `graph.locationFixDelivered`, `graph.locationFixUnavailable` or `graph.locationPermissionRefused`.
     *   A refusal is `locationPermissionRefused`, which is `markPermissionDenied(permanently = true)`:
     *   iOS never prompts twice, so the screens then offer "Open Settings" ([IosLocationSettingsAccess],
     *   LOC-1). Keeping the Grid current while the app is open is the
     *   separate foreground watch (`IosAppGraph.onLocationWatchWanted` / `foregroundLocationFix`,
     *   G3-E), which never asks and stops with `stopRealtime`; no background location, matching
     *   `scripts/android-location-policy-check.ps1` on Android.
     * @param onPickMediaForAlbum Swift presents `PHPickerViewController` for the given album.
     * @param onPickConversationPhoto Same picker, for the conversation composer.
     * @param storePurchasesAvailable Leave false until StoreKit 2 lands, matching the web shell.
     * @param destinationMap G3-F: the shell's MapLibre map factory (iosApp/README.md "Destination map").
     * @param mapTilesUrl G3-F: `PynapliMapTilesUrl` from Info.plist (set by xcconfig from
     *   PYNAPLI_MAP_TILES_URL), e.g. `pmtiles://https://tiles.pynapli.com/basemap.pmtiles`. Either
     *   null keeps the destination picker search-only.
     */
    fun createViewController(
        graph: IosAppGraph,
        onUseCurrentLocation: () -> Unit,
        onPickMediaForAlbum: (MediaAlbumKindUi) -> Unit,
        onPickConversationPhoto: () -> Unit,
        storePurchasesAvailable: Boolean = false,
        testerDiagnosticLabel: String? = null,
        destinationMap: IosDestinationMapFactory? = null,
        mapTilesUrl: String? = null,
    ): UIViewController {
        val mapAccess = DestinationMapAccess.fromTilesUrl(destinationMap?.let { IosDestinationMapRenderer(it) }, mapTilesUrl)
        return ComposeUIViewController {
            // LOC-1: a refused member gets "Open Settings" (this app's page in Settings).
            ProvideLocationSettingsAccess(IosLocationSettingsAccess) {
                ProvideDestinationMapAccess(mapAccess) {
                    ProvideScreenSecurity(screenSecurity) {
                        IosPynapliApp(
                            graph,
                            onUseCurrentLocation,
                            onPickMediaForAlbum,
                            onPickConversationPhoto,
                            storePurchasesAvailable,
                            testerDiagnosticLabel,
                        )
                    }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun IosPynapliApp(
        graph: IosAppGraph,
        onUseCurrentLocation: () -> Unit,
        onPickMediaForAlbum: (MediaAlbumKindUi) -> Unit,
        onPickConversationPhoto: () -> Unit,
        storePurchasesAvailable: Boolean,
        testerDiagnosticLabel: String?,
    ) {
        PynapliApp(
            graph = graph.pynapliAppGraph,
            platform =
                PynapliPlatform(
                    // LOC-1: Kotlin starts the fix (progress, the account guard) before Swift takes it.
                    onUseCurrentLocation = { if (graph.beginLocationFix()) onUseCurrentLocation() },
                    onPickMediaForAlbum = onPickMediaForAlbum,
                    onPickConversationPhoto = onPickConversationPhoto,
                    // No launcher-icon disguise on iOS: alternate app icons exist but are a
                    // separate capability from Android's activity-alias swap, so the Profile
                    // toggle stays hidden until it is actually implemented.
                    discreetIconSupported = false,
                    storePurchasesAvailable = storePurchasesAvailable,
                    testerDiagnosticLabel = testerDiagnosticLabel,
                ),
        )
    }
}
