package com.pynapli.app.location

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import platform.UIKit.UIView

/**
 * G3-F destination map on iOS: the Swift shell supplies the native map (MapLibre Native iOS, added in
 * Xcode via SPM; reference implementation in iosApp/README.md "Destination map"), and this hosts its
 * view in Compose with [UIKitView]. Kotlin never links MapLibre: the seam is these two interfaces,
 * which Swift implements, so no cinterop or CocoaPods setup is needed in Gradle.
 *
 * STATUS: type-checked shape only, like the rest of iosMain; never linked or run (needs a Mac).
 */
interface IosDestinationMapFactory {
    /**
     * A new map showing [styleJson] (a MapLibre style with the archive already resolved), centred on
     * [latitude]/[longitude] at a neighbourhood zoom. Swift reports each camera rest to [listener].
     * The map must never show or request the device's location.
     */
    fun create(
        styleJson: String,
        latitude: Double,
        longitude: Double,
        listener: IosDestinationMapListener,
    ): IosDestinationMapView
}

/** What Kotlin needs from one native map. */
interface IosDestinationMapView {
    val view: UIView

    /** Moves the camera to the point (animated): a new search pick, or the snap after a drag. */
    fun recentre(
        latitude: Double,
        longitude: Double,
    )

    /** The map left the screen: release it. */
    fun close()
}

/** Called by Swift when the camera comes to rest (MLNMapViewDelegate regionDidChangeAnimated). */
interface IosDestinationMapListener {
    fun onCameraIdle(
        latitude: Double,
        longitude: Double,
        zoom: Double,
    )
}

/**
 * Tonight T1, optional: a Swift factory that also conforms to this gives the Playing Tonight map. A
 * separate protocol so a shell built before T1 keeps compiling (and Tonight keeps its zone canvas).
 */
interface IosBubbleMapFactory {
    /**
     * A browse map at [latitude]/[longitude] and [zoom]: north-up, no tilt, no tap-to-recentre, no
     * device location. Swift reports every camera change while it moves and when it rests
     * (regionIsChangingWith + regionDidChangeAnimated) to [listener]; Kotlin draws the bubbles over it.
     */
    fun createBubbleMap(
        styleJson: String,
        latitude: Double,
        longitude: Double,
        zoom: Double,
        listener: IosBubbleMapListener,
    ): IosDestinationMapView
}

/** Called by Swift on every camera change of a bubble map. */
interface IosBubbleMapListener {
    fun onCameraMove(
        latitude: Double,
        longitude: Double,
        zoom: Double,
    )
}

/**
 * Hosts the Swift map; the pin and circle are drawn by [DestinationMapPicker] above it, and (T1) the
 * Tonight bubbles by the Tonight screen.
 */
class IosDestinationMapRenderer(
    private val factory: IosDestinationMapFactory,
) : DestinationMapRenderer,
    BubbleMapRenderer {
    override val supportsBubbleMap: Boolean get() = factory is IosBubbleMapFactory

    @Composable
    override fun BubbleMap(
        styleJson: String,
        initialCamera: MapCamera,
        bubbles: List<MapBubbleMarker>,
        recentre: MapRecentreRequest?,
        onCameraMove: (MapCamera) -> Unit,
        onBubbleTap: (String) -> Unit,
        modifier: Modifier,
    ) {
        val bubbleFactory = factory as? IosBubbleMapFactory ?: return
        val latestOnMove by rememberUpdatedState(onCameraMove)
        val map =
            remember(styleJson) {
                bubbleFactory.createBubbleMap(
                    styleJson = styleJson,
                    latitude = initialCamera.center.latitude,
                    longitude = initialCamera.center.longitude,
                    zoom = initialCamera.zoom,
                    listener =
                        object : IosBubbleMapListener {
                            override fun onCameraMove(
                                latitude: Double,
                                longitude: Double,
                                zoom: Double,
                            ) {
                                latestOnMove(MapCamera(MapPoint(latitude, longitude), zoom))
                            }
                        },
                )
            }
        // Only an explicit request moves the camera; refetched bubbles never do.
        LaunchedEffect(map, recentre) {
            val request = recentre ?: return@LaunchedEffect
            map.recentre(request.point.latitude, request.point.longitude)
        }
        UIKitView(
            factory = { map.view },
            modifier = modifier,
            onRelease = { map.close() },
        )
    }

    @Composable
    override fun Map(
        styleJson: String,
        center: MapPoint,
        onCameraIdle: (MapCamera) -> Unit,
        modifier: Modifier,
    ) {
        val latestOnIdle by rememberUpdatedState(onCameraIdle)
        val latestCenter by rememberUpdatedState(center)
        val map =
            remember(styleJson) {
                factory.create(
                    styleJson = styleJson,
                    latitude = latestCenter.latitude,
                    longitude = latestCenter.longitude,
                    listener =
                        object : IosDestinationMapListener {
                            override fun onCameraIdle(
                                latitude: Double,
                                longitude: Double,
                                zoom: Double,
                            ) {
                                latestOnIdle(MapCamera(MapPoint(latitude, longitude), zoom))
                            }
                        },
                )
            }
        LaunchedEffect(map, center) { map.recentre(center.latitude, center.longitude) }
        UIKitView(
            factory = { map.view },
            modifier = modifier,
            onRelease = { map.close() },
        )
    }
}
