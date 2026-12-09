# Pynapli iOS Shell

This folder will hold the native iOS shell once the project is opened on macOS with Xcode.

The Kotlin/Compose framework is produced by `:composeApp`. The native iOS shell should stay thin:

- Swift app entry.
- Compose host view.
- APNs setup.
- StoreKit bridge.
- Keychain bridge.
- Firebase Apple SDK setup.
- Native permission bridges.

Product rules belong in `shared` and `server`, not in Swift.

## Location (LOC-1)

Location is required at sign-up, with no skip. Kotlin decides when a fix is taken and starts it
(progress, and the account guard so a fix that lands after a sign-out is dropped); Swift only talks
to CoreLocation. The contract, with a reference bridge in `docs/IOS_BRINGUP_PLAN.md` step 4:

- `onUseCurrentLocation` (the member's tap) is the only place that may call
  `requestWhenInUseAuthorization()`.
- `graph.onSilentLocationFixWanted` (the silent heal and the retry) takes a fix **only when already
  authorized** and never requests authorization: Swift checks `authorizationStatus` at call time and
  otherwise calls `graph.locationPermissionRefused()`.
- Every call ends in exactly one of `graph.locationFixDelivered(...)`, `graph.locationFixUnavailable()`
  or `graph.locationPermissionRefused()`. A refusal is reported as
  `markPermissionDenied(permanently = true)` (iOS never prompts twice), so the screens offer
  "Open Settings".
- Push `graph.locationAuthorizationChanged(...)` at launch, from `locationManagerDidChangeAuthorization`
  and each time the app becomes active, so coming back from Settings retries the ask.

Until the hook is set the heal and the retry do nothing on iOS; the tap still works.


## Destination map (G3-F)

The destination picker ("Explore a city" sheet) shows a live map when the shell supplies one. Kotlin
defines the seam (`composeApp/src/iosMain/.../location/IosDestinationMap.kt`); Swift implements it with
MapLibre Native iOS. No API key: the basemap is a Protomaps `.pmtiles` archive on our own tile host.

1. **Add MapLibre with SPM** (Xcode > File > Add Package Dependencies):
   `https://github.com/maplibre/maplibre-gl-native-distribution`, rule "Up to Next Major" from
   **7.0.0** (version recorded as `maplibreIos` in `gradle/libs.versions.toml`; 7.x needs iOS 15.5+
   and is imported as `MapLibre`). PMTiles (`pmtiles://https://...`) is built in since iOS 6.10.0.
2. **Config**: add `PYNAPLI_MAP_TILES_URL = pmtiles:/$()/https:/$()/tiles.pynapli.com/basemap.pmtiles`
   to the build's `.xcconfig` (the `$()` stops xcconfig reading `//` as a comment) and an Info.plist
   key `PynapliMapTilesUrl` = `$(PYNAPLI_MAP_TILES_URL)`. Empty keeps the picker search-only.
3. **Pass it in** when building the root controller:
   `IosPynapliEntry.shared.createViewController(..., destinationMap: PynapliDestinationMapFactory(),
   mapTilesUrl: Bundle.main.object(forInfoDictionaryKey: "PynapliMapTilesUrl") as? String)`.

Reference implementation (not compiled yet; there is no Xcode project in the repo):

```swift
import MapLibre
import PynapliCompose // the framework :composeApp produces (baseName)

final class PynapliDestinationMapFactory: NSObject, IosDestinationMapFactory {
    func create(styleJson: String, latitude: Double, longitude: Double,
                listener: IosDestinationMapListener) -> IosDestinationMapView {
        PynapliDestinationMap(styleJson: styleJson, latitude: latitude, longitude: longitude, listener: listener)
    }
}

final class PynapliDestinationMap: NSObject, IosDestinationMapView, MLNMapViewDelegate {
    private let mapView: MLNMapView
    private let listener: IosDestinationMapListener
    private let styleFile: URL
    var view: UIView { mapView }

    init(styleJson: String, latitude: Double, longitude: Double, listener: IosDestinationMapListener) {
        self.listener = listener
        // MLNMapView takes a style URL; the resolved style JSON is written to a private cache file.
        styleFile = FileManager.default.temporaryDirectory.appendingPathComponent("pynapli-map-style.json")
        try? styleJson.data(using: .utf8)?.write(to: styleFile, options: .completeFileProtection)
        mapView = MLNMapView(frame: .zero, styleURL: styleFile)
        super.init()
        mapView.delegate = self
        mapView.showsUserLocation = false // never: the pin picks a place, not "me"
        mapView.isRotateEnabled = false
        mapView.isPitchEnabled = false
        mapView.setCenter(CLLocationCoordinate2D(latitude: latitude, longitude: longitude), zoomLevel: 12, animated: false)
        mapView.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped(_:))))
    }

    @objc private func tapped(_ gesture: UITapGestureRecognizer) {
        let point = gesture.location(in: mapView)
        mapView.setCenter(mapView.convert(point, toCoordinateFrom: mapView), animated: true)
    }

    func recentre(latitude: Double, longitude: Double) {
        mapView.setCenter(CLLocationCoordinate2D(latitude: latitude, longitude: longitude), animated: true)
    }

    func close() {
        mapView.delegate = nil
        try? FileManager.default.removeItem(at: styleFile)
    }

    func mapView(_ mapView: MLNMapView, regionDidChangeAnimated animated: Bool) {
        listener.onCameraIdle(latitude: mapView.centerCoordinate.latitude,
                              longitude: mapView.centerCoordinate.longitude,
                              zoom: mapView.zoomLevel)
    }
}
```

### Playing Tonight map (Tonight T1)

The same factory gives Playing Tonight its real map when it also conforms to `IosBubbleMapFactory`
(optional: without it Tonight keeps the abstract zone canvas). Kotlin draws the gold bubbles in
Compose over the map from the camera Swift reports, so Swift only needs a plain, north-up map that
reports every camera change and never moves by itself:

```swift
extension PynapliDestinationMapFactory: IosBubbleMapFactory {
    func createBubbleMap(styleJson: String, latitude: Double, longitude: Double, zoom: Double,
                         listener: IosBubbleMapListener) -> IosDestinationMapView {
        PynapliBubbleMap(styleJson: styleJson, latitude: latitude, longitude: longitude, zoom: zoom, listener: listener)
    }
}

final class PynapliBubbleMap: NSObject, IosDestinationMapView, MLNMapViewDelegate {
    private let mapView: MLNMapView
    private let listener: IosBubbleMapListener
    private let styleFile: URL
    var view: UIView { mapView }

    init(styleJson: String, latitude: Double, longitude: Double, zoom: Double, listener: IosBubbleMapListener) {
        self.listener = listener
        styleFile = FileManager.default.temporaryDirectory.appendingPathComponent("pynapli-tonight-style.json")
        try? styleJson.data(using: .utf8)?.write(to: styleFile, options: .completeFileProtection)
        mapView = MLNMapView(frame: .zero, styleURL: styleFile)
        super.init()
        mapView.delegate = self
        mapView.showsUserLocation = false // never: bubbles are areas, and "you" is drawn by Kotlin
        mapView.isRotateEnabled = false
        mapView.isPitchEnabled = false
        mapView.setCenter(CLLocationCoordinate2D(latitude: latitude, longitude: longitude), zoomLevel: zoom, animated: false)
        // No tap recogniser: a tap on the empty map does nothing; bubble taps are handled in Compose.
    }

    func recentre(latitude: Double, longitude: Double) { // only on "Back to my area"
        mapView.setCenter(CLLocationCoordinate2D(latitude: latitude, longitude: longitude), animated: true)
    }

    func close() {
        mapView.delegate = nil
        try? FileManager.default.removeItem(at: styleFile)
    }

    private func report() {
        listener.onCameraMove(latitude: mapView.centerCoordinate.latitude,
                              longitude: mapView.centerCoordinate.longitude,
                              zoom: mapView.zoomLevel)
    }

    func mapViewRegionIsChanging(_ mapView: MLNMapView) { report() }

    func mapView(_ mapView: MLNMapView, regionDidChangeAnimated animated: Bool) { report() }
}
```

Device check for Tonight (needs a Mac): bubbles stay glued to their areas while panning and pinching;
tapping a bubble narrows the sheet's list; a refetch (every minute) never moves the map; the Compose
bubbles receive taps over the native view (interop touch routing).

Device check before testers (needs a Mac): the map draws with labels; dragging moves the map, not the
sheet; the pin settles on its ~1 km cell after each drag or tap; the OSM/Protomaps credit and
MapLibre's attribution button are visible; Settings > Privacy shows no location use from the map.
