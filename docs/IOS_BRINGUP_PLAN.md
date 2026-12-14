# iOS bring-up plan

Written 2026-07-27 from a Windows machine. This document exists so day one on a Mac is execution
rather than discovery.

## What a non-Mac host can and cannot do (measured, not assumed)

An earlier draft of this file said no iOS code could be built on Windows. That was wrong, and the
distinction matters:

| Task | Result on Windows |
|---|---|
| `compileKotlinIosSimulatorArm64` | **Works.** Produces a real klib; iOS Kotlin is fully type-checked. Verified by injecting a deliberate type error and watching the compiler reject it with correct line numbers. |
| `linkDebugFrameworkIosSimulatorArm64` | **Reports BUILD SUCCESSFUL and produces nothing.** The link task silently does not run; no `.framework` appears on disk. |

That second row is a trap: a green build that did no work. Do not read "BUILD SUCCESSFUL" on any
`link*` task from a non-Mac host as evidence of anything.

So `iosMain` Kotlin can be written and type-checked here; frameworks, the Xcode project, simulator
and device builds, `codesign`, and submission all require macOS. Steps 2 and 4 are therefore already done on the Kotlin side.

## Where iOS actually stands

Better than "not started". The shared layer is essentially done:

| | |
|---|---|
| `expect` declarations with iOS `actual`s | **4 of 4** — none missing |
| iOS Kotlin files | 9 — the original 5 plus `IosStreamClients`, `IosAppGraph`, `IosPynapliEntry`, `IosPushRegistration` (all 2026-07-27) |
| Framework config | Done — `PynapliCompose`, static, `iosArm64` + `iosSimulatorArm64` |
| Shared UI | 100% reused; `composeApp` is already multiplatform |
| `iosApp/` | **README only — no Xcode project** |

What is missing is almost entirely the Swift/Xcode shell. `PynapliCommonGraph` (added 2026-07-27)
means iOS supplies a small seam and inherits ~20 state holders; before that it would have been a
third hand-written copy of the Android wiring.

## The seam iOS must supply

`PynapliCommonGraph` takes these; everything downstream of the API client comes free:

| Parameter | iOS answer |
|---|---|
| `apiClient` | Build as Android/Web do: `KtorPynapliApiClient` + `SessionRefresherHolder` + `StoredSessionRefresher` + `SessionInvalidationBus` |
| `gridSnapshotStore` | `SqlDelightGridSnapshotStore` over `IosPynapliDatabaseFactory` (already exists) |
| `swipeQueueStore` | `SqlDelightSwipeActionQueueStore` — `IosSwipeFactory` already does this |
| `swipeRepository` | `ApiSwipeRepository` (no debug fault injector needed) |
| `storePurchaseGateway` | **StoreKit 2 — new work.** Ship read-only first (`UnavailableStorePurchaseGateway`, as web does) and add purchases as a second slice |
| `presence/activity/message StreamClient` | **Done** — `buildIos*StreamClient` in `IosStreamClients.kt` (Darwin engine) |

Then `PynapliApp(graph = PynapliAppGraph(...), platform = PynapliPlatform(...))` — the same two
objects the other two shells pass.

## Ordered plan

### 1. Xcode project (Mac, ~half a day)
Create `iosApp/iosApp.xcodeproj` **in Xcode**, not by hand. `project.pbxproj` is a generated bundle;
hand-authoring it is error-prone and unverifiable, and a subtly broken one costs more than it saves.
Add the `PynapliCompose` framework via the standard KMP integration, confirm `./gradlew
:composeApp:linkDebugFrameworkIosSimulatorArm64` succeeds, and get a blank Compose view on a
simulator before wiring anything else.

**Required `Info.plist` key — do this before the first launch, not after debugging one.** JetBrains'
SwiftUI-integration guide states it flatly: *"Compose Multiplatform rendering requires high refresh
rates to be explicitly enabled: add the `CADisableMinimumFrameDurationOnPhone` key to your app's
`Info.plist` file. Without it, the app will crash at runtime."*

```xml
<key>CADisableMinimumFrameDurationOnPhone</key>
<true/>
```

A first-launch crash with no obvious cause is exactly the kind of thing that eats half a day, and it
is one plist entry.

**Exit test:** the app launches on a simulator and renders any Compose content.

### 2. `IosAppGraph` + entry point — **Kotlin side DONE 2026-07-27**
Written and type-checked on Windows:
- `shared/src/iosMain/.../network/IosStreamClients.kt` — the four `buildIos*StreamClient` builders
  (Darwin engine; header auth like Android, not the web first-frame path).
- `composeApp/src/iosMain/.../IosAppGraph.kt` — session/auth chain plus `PynapliCommonGraph`,
  exposing one `pynapliAppGraph` property.
- `composeApp/src/iosMain/.../IosPynapliEntry.kt` — **the entry point is Kotlin.**
  `ComposeUIViewController` builds the root `UIViewController`, so Swift never touches Compose.

Remaining on the Mac is the Swift shell and `installId` — a random UUID persisted in the Keychain,
deliberately **not** `identifierForVendor` or any hardware identifier, matching the Android choice
in `AndroidInstallId.kt`.

**Reference Swift — UNCOMPILED, never run.** Written from the Kotlin signatures as a starting point,
not as known-good code. Expect to adjust it against what Xcode actually generates:

```swift
// PynapliApp.swift
import SwiftUI
import PynapliCompose

final class AppState {
    let graph: IosAppGraph
    init() {
        let config = PynapliConfig(apiBaseUrl: "https://api.pynapli.com",
                                   websocketBaseUrl: "wss://api.pynapli.com",
                                   environment: .prod)
        graph = IosPynapliEntry.shared.createGraph(config: config, installId: KeychainInstallId.value(),
                                                   keychain: KeychainStore.bridge)  // required (SEC-6)
        // Before the first startRealtime(): it sets graph.onSilentLocationFixWanted (step 4, LOC-1).
        locationBridge = LocationBridge(graph: graph)
    }
    let locationBridge: LocationBridge
}

struct ComposeRoot: UIViewControllerRepresentable {
    let state: AppState
    func makeUIViewController(context: Context) -> UIViewController {
        IosPynapliEntry.shared.createViewController(
            graph: state.graph,
            onUseCurrentLocation: { state.locationBridge.requestOneShotFix() }, // LOC-1 contract: step 4
            onPickMediaForAlbum: { kind in PhotoPicker.shared.present(for: kind) },
            onPickConversationPhoto: { PhotoPicker.shared.presentForConversation() },
            storePurchasesAvailable: false,
            testerDiagnosticLabel: nil)
    }
    func updateUIViewController(_ vc: UIViewController, context: Context) {}
}

// REQUIRED, not optional. Android fails its build if MainActivity.onStop does not cancel the
// presence/activity streams (scripts/android-location-policy-check.ps1). iOS has no such gate, so
// wire this explicitly or the sockets run in the background and churn on resume.
.onChange(of: scenePhase) { phase in
    phase == .active ? state.graph.startRealtime() : state.graph.stopRealtime()
}
```

Note the Kotlin `object` maps to **`IosPynapliEntry.shared`** in Swift, not `IosPynapliEntry()` — the
Objective-C interop guide records that calling a singleton as `MySingleton()` is deprecated, and the
generated initializer is unavailable. (An earlier revision of this file had `IosPynapliEntry()`; it
would not have compiled.) Default arguments also do not cross the interop boundary, so pass every
parameter explicitly — including `storePurchasesAvailable` and `testerDiagnosticLabel`.

**Lifecycle — read this before wiring `.onChange(of: scenePhase)`.** Compose Multiplatform ships a
common `LifecycleOwner` and already maps the iOS events for you: `viewWillAppear` → `ON_START`,
`didBecomeActive` → `ON_RESUME`, `willResignActive` → `ON_PAUSE`, `viewDidDisappear` → `ON_STOP`. So
`startRealtime()`/`stopRealtime()` is a hand-rolled version of something the framework provides, and
the Swift wiring below is the cost of not using it.

It is written this way on purpose *for now*: the project declares no `androidx.lifecycle` dependency
at all (checked — zero references repo-wide), Android drives the same start/stop from
`MainActivity.onStop` under a build-failing policy check, and adding a lifecycle artifact plus
rewiring both shells is a real slice, not a footnote in an iOS plan. Revisit it as its own change —
adopting the common `LifecycleOwner` would let Grid/Activity/Messages observe lifecycle in shared
code and delete the Swift hook entirely. Until then the Swift hook is **required**, not optional.

**Exit test:** dev login reaches an authenticated Grid with seeded cards — the same first milestone
the web shell used.

### 3. Keychain session cipher (~half a day) — **security blocker, do not skip**
`SessionTokenCipher.ios.kt` returns `PassThroughSessionTokenCipher`, i.e. **session tokens are stored
unencrypted on iOS.** Commented as deferred rather than hidden, but it must close before any build
reaches a real user. Android's is Keystore-backed and proven by `android-secure-token-qa.ps1`, which
asserts `enc1:` ciphertext on disk and no plaintext token JSON.

**This was deliberately NOT written on Windows**, unlike the rest of step 2. Cryptographic code that
compiles but has never been executed is worse than a documented gap — it looks solved. Type-checking
proves the signatures line up; it proves nothing about whether `SecItemAdd` succeeds or the
ciphertext round-trips.

Recommended design, to keep the Mac work short and avoid hand-rolled crypto: **do not implement AES
in Kotlin/Native.** Instead let the Keychain be the secret store — the database row holds only a
reference, so no key material is ours to manage and no secret reaches SQLite. This satisfies the same
property the Android QA asserts (no plaintext token JSON at rest) using the platform's own secure
store rather than custom cryptography.

#### Kotlin side DONE 2026-07-29 — Swift side still open

The seam is now written, compiled by `compileKotlinIosSimulatorArm64`, and unit-tested where it can
execute. **The blocker is still open**: nothing calls the Keychain yet. Since SEC-6 (2026-12-12) an
unwired shell no longer runs with plaintext tokens: it does not compile, because `createGraph` requires
the bridge. So step 2's first run needs a `KeychainStore` (even a first draft) before it can launch.

- `KeychainSessionTokenCipher` (`:shared` iosMain) — takes `read`/`write`/`delete` from the shell.
  `encrypt` writes and returns the sentinel `kc1`; `decrypt` returns the payload for `kc1` and null
  for anything else; `forgetStoredSecret()` deletes on sign-out.
- `IosKeychainBridge` (`:composeApp` iosMain) — the shell's hand-off, plus a Swift sketch and the
  exact Apple-doc checklist to verify while writing it.
- `IosPynapliEntry.createGraph(config:installId:keychain:)` — `keychain` is **required** (SEC-6,
  2026-12-12): the old optional parameter fell back to plaintext tokens, so a shell that forgot it ran
  anyway. Now it does not compile without the bridge. The Swift item must use
  `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` and must not be synchronizable (no iCloud Keychain).
- `SessionTokenCipher.forgetStoredSecret()` (new, default no-op) called from
  `SqlDelightSessionStore.clear()`. **This is load-bearing only on iOS:** the row is a reference, so
  without it sign-out would delete the pointer and orphan the token on the device. Android is
  unaffected — its ciphertext lives in the row.
- `IndirectionCipherCodecTest` (commonTest, runs on JVM) pins the out-of-band semantics the design
  relies on: the row carries no secret, the reference round-trips, a vanished Keychain item signs the
  user out *without* triggering a bogus "upgrade", a legacy plaintext row upgrades into the Keychain,
  and forgetting leaves nothing recoverable.

**Two deliberate deviations from the sketch above, both refinements:**
1. **A fixed Keychain slot, not a fresh random handle.** With a random handle every `encrypt` creates
   a new item and orphans the previous one, accumulating live tokens on the device with nothing to
   clean them up. A fixed service/account overwrites in place, so exactly one item ever exists.
2. **The Keychain call lives in Swift, not Kotlin/Native.** An attempt at the CoreFoundation route was
   written and abandoned: bridging `NSMutableDictionary`/`CFDictionaryRef` and the `kSec*`
   `CFStringRef` constants produced a wall of type errors (`CFBridgingRetain` unresolved,
   `NSCopyingProtocol` expected), i.e. exactly the unverifiable interop this step warns about, in the
   one place where "it compiles" is worth least. Twenty lines of idiomatic Swift, written where they
   can be compiled and run, beat a hundred lines of blind interop.

**Remaining Mac work (~1–2 hours, not half a day):** write `KeychainStore` in Swift, pass the bridge
to `createGraph`, and run the exit test.

**Exit test:** port `android-secure-token-qa.ps1`'s assertions — no plaintext `"accessToken"` in the
container, the value restores across a cold launch, it returns null (signed-out, never a crash) after
the Keychain item is deleted, and **sign-out leaves no Keychain item behind** (the `forgetStoredSecret`
path, which is compile-verified only).

### 4. Platform bridges (~1–2 days) — **push Kotlin side DONE 2026-07-27**
Already written and type-checked: `composeApp/src/iosMain/.../notifications/IosPushRegistration.kt`
— `IosPushTokenProvider` (Swift feeds it the APNs token from
`didRegisterForRemoteNotificationsWithDeviceToken`) and `IosPushRegistrationStore` (NSUserDefaults,
not Keychain: a device token is not a secret and should die with an uninstall, matching Android's
SharedPreferences choice).

Remaining, all Swift: CoreLocation one-shot fix for "Share my location" plus the G3-E foreground
watch below (matching the policy `android-location-policy-check.ps1` enforces on Android: no
background location, continuous updates only in the foreground watch, stopped on background),
`PHPickerViewController` for photos, APNs registration, permission prompts, and the Firebase Apple
SDK for Crashlytics and App Check.

CoreLocation was deliberately not written in Kotlin: the delegate/threading model is exactly the kind
of interop that compiles cleanly and misbehaves at runtime, and it is short in Swift.

**Foreground location watch (G3-E, Kotlin side written 2026-11-29, Swift side open).** Kotlin decides
when the watch runs and what is sent (GRID_IMPLEMENTATION_SPEC "Location Strategy"); Swift only
starts or stops one `CLLocationManager` and forwards fixes. The Kotlin seam is on `IosAppGraph` and
rides with `startRealtime`/`stopRealtime`, so it is wired by the `scenePhase` hook above. When-In-Use
only: `allowsBackgroundLocationUpdates` stays false, no `UIBackgroundModes` location entry and no
Info.plist key beyond `NSLocationWhenInUseUsageDescription`. The watch never requests authorization;
"Share my location" is the only place that asks. Untested sketch:

```swift
final class LocationWatch: NSObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private let graph: IosAppGraph
    init(graph: IosAppGraph) {
        self.graph = graph
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        manager.distanceFilter = 200
        // Set before the first graph.startRealtime().
        graph.onLocationWatchWanted = { [weak self] wanted in
            wanted.boolValue ? self?.manager.startUpdatingLocation() : self?.manager.stopUpdatingLocation()
        }
    }
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        graph.locationAuthorizationChanged(authorizedWhenInUse: status == .authorizedWhenInUse || status == .authorizedAlways)
    }
    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let fix = locations.last else { return }
        graph.foregroundLocationFix(latitude: fix.coordinate.latitude,
                                    longitude: fix.coordinate.longitude,
                                    horizontalAccuracyMeters: fix.horizontalAccuracy)
    }
}
```

Never log the fix. The common `ForegroundLocationFollower` applies eligibility, cell-only sends, the
changed-cell rule and the 45 s throttle, so none of that belongs in Swift.

**One-shot fix, silent heal and retry (LOC-1, Kotlin side written 2026-12-09, Swift side open).**
Location is required at sign-up with no skip. Kotlin starts every fix itself (progress on screen, and
the account guard `LocationStateHolder.beginFix`, so a fix that lands after a sign-out is dropped)
and then asks Swift for it. The Swift contract:

1. `onUseCurrentLocation` (the member's tap, passed to `createViewController`) may request
   When-In-Use authorization; it is the only place that asks.
2. `graph.onSilentLocationFixWanted` (the heal and the retry) **must never call
   `requestWhenInUseAuthorization()`**. It checks `authorizationStatus` at call time: authorized, it
   calls `requestLocation()`; otherwise it calls `graph.locationPermissionRefused()`. Kotlin's view of
   the authorization can be stale (an "Allow Once" grant lapses in the background).
3. Every call of either ends in exactly one of `graph.locationFixDelivered(...)`,
   `graph.locationFixUnavailable()` (no fix, `didFailWithError`, services off) or
   `graph.locationPermissionRefused()` (`.denied` / `.restricted`). A refusal is reported as
   `markPermissionDenied(permanently = true)`: iOS never prompts twice, so the screens offer
   "Open Settings".
4. Push the authorization status with `graph.locationAuthorizationChanged(...)` at launch, from
   `locationManagerDidChangeAuthorization`, **and each time the app becomes active**. A grant made in
   Settings may arrive after `didBecomeActive`; Kotlin retries an unanswered ask on the edge to
   granted, in the sign-up stepper too, and brings "Share my location" back.

Without the hook the heal and the retry are no-ops on iOS (the tap still works). Untested sketch:

```swift
final class LocationBridge: NSObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private let graph: IosAppGraph
    private var awaitingFix = false
    init(graph: IosAppGraph) {
        self.graph = graph
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        graph.onSilentLocationFixWanted = { [weak self] in self?.fixIfAuthorized() }
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification,
                                               object: nil, queue: .main) { [weak self] _ in self?.pushStatus() }
    }
    // The tap (onUseCurrentLocation): the only place that may ask.
    func requestOneShotFix() {
        switch manager.authorizationStatus {
        case .notDetermined: awaitingFix = true; manager.requestWhenInUseAuthorization()
        default: fixIfAuthorized()
        }
    }
    // The heal and the retry: never asks.
    private func fixIfAuthorized() {
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways: awaitingFix = true; manager.requestLocation()
        default: graph.locationPermissionRefused()
        }
    }
    private func pushStatus() {
        let status = manager.authorizationStatus
        graph.locationAuthorizationChanged(authorizedWhenInUse: status == .authorizedWhenInUse || status == .authorizedAlways)
    }
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        pushStatus()
        guard awaitingFix, manager.authorizationStatus != .notDetermined else { return }
        fixIfAuthorized() // answers the tap's prompt: a fix, or the refusal
    }
    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard awaitingFix, let fix = locations.last else { return }
        awaitingFix = false
        graph.locationFixDelivered(latitude: fix.coordinate.latitude, longitude: fix.coordinate.longitude,
                                   horizontalAccuracyMeters: fix.horizontalAccuracy)
    }
    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        guard awaitingFix else { return }
        awaitingFix = false
        graph.locationFixUnavailable()
    }
}
```

The watch above and this bridge can share one `CLLocationManager`; keep the watch's fixes going to
`foregroundLocationFix` and only the one-shot's to `locationFixDelivered`.

### 4b. SEC-7 privacy steps (required before TestFlight)

The Kotlin side is written (SEC-7, 2026-12-12, not yet compiled: there is no Mac). The Swift side is
required, not optional:

- **Privacy cover on app switch.** In the `SceneDelegate` (or the SwiftUI `scenePhase` handler), put an
  opaque cover view (brand colour + logo, no app content) over the window on
  `sceneWillResignActive` and remove it on `sceneDidBecomeActive`, so the app-switcher snapshot never
  shows a profile, a chat or a photo. In the same `sceneWillResignActive`, call
  `graph.appWillResignActive()` (MC-VO): it closes an open view-once photo at once.
- **Screen capture blur.** `IosPynapliEntry.shared.screenSecurity` (`IosScreenSecurity`) reports whether
  a sensitive screen (chat photo, private album, profile photos) is showing through
  `onSensitiveScreenChanged` / `isSensitiveScreenShown`. Observe
  `UIScreen.capturedDidChangeNotification` and blur or cover the window while
  `UIScreen.main.isCaptured` (iOS 17+: the scene's `traitCollection.sceneCaptureState`) and a sensitive
  screen is shown. iOS can't block screenshots; this covers recording and mirroring.
- **Check the database location on a device.** `IosPynapliDatabaseFactory` opens `pynapli.db` in
  `Application Support/pynapli-private`, excluded from iCloud/iTunes backup and protected
  `NSFileProtectionCompleteUntilFirstUserAuthentication`. On the first device run, confirm with
  `URLResourceValues.isExcludedFromBackup` and the file's protection attribute that both hold for the
  DB and its `-wal`/`-shm` files.
- **Pending sign-up is in memory on iOS** (`InMemoryPendingSignupStore`): the plaintext DB never holds the
  sign-up token, so an app killed mid-sign-up restarts at the email step. Move it to the Keychain later
  only if testers find that painful.
- **Unregister push on sign-out** when APNs lands: give `IosAppGraph` a `beforeLogout` hook that calls the
  unregister endpoint, as Android does. The server already ends a device's pushes when its session is
  revoked (V189), so this is defence in depth.

### 5. StoreKit 2 (~2–3 days, can follow first release)
Implement `StorePurchaseGateway` against StoreKit 2 and verify receipts server-side. The server
already owns entitlement; this is the client half only. Shipping read-only first is legitimate — web
does exactly that.

### 6. App Store submission
Signing, capabilities, privacy nutrition labels, review notes. Budget real calendar time for review,
and note the content category makes a rejection round plausible.

## Honest estimate

**3–6 working days to a TestFlight build** with Store read-only, assuming no Xcode/toolchain
surprises — not a safe assumption for a first KMP iOS integration. Step 1 carries most of the
remaining risk. Everything Kotlin in steps 2 and 4 is written and compiler-verified; the entry point
being Kotlin (`ComposeUIViewController`) means the Swift shell is roughly the snippet above plus the
bridges, rather than a UI layer.

Kotlin written pre-Mac, all type-checked by `compileKotlinIosSimulatorArm64`: 4 stream-client
builders, `IosAppGraph`, `IosPynapliEntry`, `IosPushTokenProvider`, `IosPushRegistrationStore`.
None of it has ever executed.

## Verified against official documentation (2026-07-27)

The iOS Kotlin in this repo was originally written by mirroring the Android and web shells plus
compiler feedback — **not** from JetBrains/Apple documentation, which CLAUDE.md requires. That check
was run afterwards and found three things. Recording it here so the next revision starts from what
was actually confirmed rather than repeating the same assumption:

| Decision | Source | Result |
|---|---|---|
| Darwin engine for the four WebSocket stream clients | Ktor client-engines doc | ✅ Correct — Darwin is listed as WebSocket-capable (unlike Apache5, Jetty, Android) |
| `ComposeUIViewController` as the entry point, wrapped in `UIViewControllerRepresentable` | CMP SwiftUI-integration doc | ✅ Correct — this is the documented pattern |
| `Info.plist` needs `CADisableMinimumFrameDurationOnPhone` | CMP SwiftUI-integration doc | ❌ **Was missing entirely.** Documented as a runtime crash. Now in step 1 |
| Swift call shape for the Kotlin `object` | Kotlin/Native ObjC-interop doc | ❌ **Was wrong** — `IosPynapliEntry()` corrected to `.shared` |
| Hand-rolled `startRealtime`/`stopRealtime` | CMP lifecycle doc | ⚠️ **Framework already provides this.** Deliberate for now; see step 2 |
| `kotlin.concurrent.AtomicReference` for the APNs token | compiler | ✅ Resolves and type-checks on `iosSimulatorArm64` |

Still **not** doc-verified, because they are Mac-side and not yet written: Keychain/`SecItemAdd`
attributes for step 3, `PHPickerViewController` usage, APNs registration, Firebase Apple SDK setup,
and StoreKit 2. Check those against Apple's documentation *before* writing them, not after.

## Desktop proxy for UI iteration (added 2026-07-28)

`:desktopApp` runs the **same** `:composeApp` Compose tree on the JVM, so shared-UI work does not
have to wait for the Mac — or pay an emulator install per change:

```powershell
.\gradlew.bat :desktopApp:run          # local Ktor server must be up
```

It is a real shell, wired like the others: `DesktopAppGraph` mirrors `IosAppGraph`/`WebAppGraph`
over `PynapliCommonGraph`, so surfaces appear because the graph is shared. Verified end-to-end on
2026-07-28 — dev login wrote a `platform='desktop'` session row and the Grid rendered 60 seeded
profiles from the live API.

### Hot reload (no setup required)

Compose Multiplatform 1.11.0 **already bundles Compose Hot Reload** and applies it to JVM targets,
so `:desktopApp` inherited the tasks the moment the module existed. Confirmed 2026-07-28 by
reverting every build-file change and watching `hotRunDesktop` still appear — **nothing was added
to the version catalog and no plugin was applied**. An earlier attempt to declare the plugin
explicitly actually *failed*: Compose already puts it on the buildscript classpath at an unknown
version, so a version declaration errors with "compatibility cannot be checked."

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"   # JBR is required
.\gradlew.bat :desktopApp:hotRunDesktopAsync                     # start it
.\gradlew.bat :desktopApp:reload                                 # push edits in
```

It needs a **JetBrains Runtime**, which this machine already has: Android Studio ships one
(`java.vendor = JetBrains s.r.o.`, JDK 21) at the path above — the same JBR the verify scripts
already fall back to. `hotRunDesktop` also takes `--auto` to reload on file change instead of
calling `reload` by hand.

Measured, so expectations are calibrated: launch ~25s, first `reload` ~16s, warm `reload` **~4s**.
That is Gradle round-trip cost, not the sub-second figure the marketing implies — but the app
**keeps its state**, which is the real win. A title change applied to the same PID with the session
still authenticated and the Grid still populated; the equivalent restart costs a relaunch plus
re-navigating to wherever you were.

**What it genuinely covers:** layout and spacing, navigation, state-holder behaviour, design tokens,
window size classes (a wide window switches to the desktop nav rail), and the whole HTTP/WebSocket
client path.

**What it does NOT cover — do not treat green here as iOS assurance:**

| Not covered | Why |
|---|---|
| Safe-area / notch insets | No iOS window chrome; the API 34 edge-to-edge defect is exactly this class |
| Touch gesture feel | Mouse drag is not a finger; swipe velocity//slop differ |
| Native back gesture | No iOS edge-swipe or Android predictive back |
| IME / keyboard | Swing text input, not UIKit or the Android IME |
| StoreKit / Play Billing | Store is read-only (`UnavailableStorePurchaseGateway`) |
| Push delivery | No APNs/FCM |
| Skia backend differences | Desktop and iOS Skiko backends can render differently |

So it replaces the *slow inner loop*, not `scripts/android-*-qa.ps1` and not device QA.

Two deliberate constraints, both because the shell keeps session tokens in a **plaintext** file
(there is no app-controlled keystore on desktop, same reason `SessionTokenCipher.jvm.kt` is a
pass-through):

- `DesktopRuntimeConfig` **refuses** any non-local API host unless `-Dpynapli.allowRemote=true` is
  passed explicitly. Covered by tests, including a regression for a prefix-matching hole where
  `http://localhost.attacker.example` would have been classified local.
- Location is a **fixed** coordinate (defaulting to the dev seed's viewer position), not a fake
  sensor — `-Dpynapli.latitude=` / `-Dpynapli.longitude=` to move it.

## Do not do before the Mac arrives

- Hand-writing `project.pbxproj`. It is a generated bundle; a subtly broken one costs more than it
  saves.
- Writing Swift blind. Unlike `iosMain` Kotlin, none of it can be compiled here.
- Implementing the **Keychain call itself** blind — see step 3. The Kotlin seam around it is now
  written and tested, which was safe because it is ordinary Kotlin; the platform call is not, and an
  attempt at it produced exactly the unverifiable interop this rule exists to prevent.
- Trusting `:desktopApp` for anything in the "does NOT cover" table above.

Everything that a compiler can check has been done. What remains needs a device, a linker, or both.
