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

/** Hosts the Swift map; the pin and circle are drawn by [DestinationMapPicker] above it. */
class IosDestinationMapRenderer(
    private val factory: IosDestinationMapFactory,
) : DestinationMapRenderer {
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
