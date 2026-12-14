package com.pynapli.app.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.QuartzCore.CALayer
import platform.UIKit.UIImage
import platform.UIKit.UIImageView
import platform.UIKit.UITextField
import platform.UIKit.UIView
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIViewContentMode
import platform.UIKit.accessibilityLabel

/**
 * MC-VO on iOS: the photo is drawn inside the secure layer of a `UITextField` with `secureTextEntry` on (the
 * capture-protected layer the system uses for passwords), so screenshots, screen recordings and mirroring show it
 * black. The text field is never shown or focused; only its secure canvas is hosted. If a future iOS stops
 * exposing that canvas, the photo is drawn plainly (the viewer sheet still reports itself to the Swift shell,
 * which blurs while `UIScreen.isCaptured`).
 *
 * STATUS: type-checked shape only, like the rest of iosMain; never linked or run (needs a Mac). MC-VO risk R2.
 */
@OptIn(ExperimentalForeignApi::class)
@Composable
internal actual fun SecureImageSurface(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier,
) {
    val surface = remember(bytes) { SecureImageHost(bytes, contentDescription) }
    UIKitView(
        factory = { surface.view },
        modifier = modifier,
        onRelease = { surface.release() },
    )
}

@OptIn(ExperimentalForeignApi::class)
private class SecureImageHost(
    bytes: ByteArray,
    contentDescription: String,
) {
    // Kept alive while shown: the secure canvas belongs to it.
    private val field = UITextField()
    private val imageView = UIImageView()
    val view: UIView

    init {
        field.secureTextEntry = true
        field.userInteractionEnabled = false
        imageView.image = bytes.toNSData()?.let { UIImage(data = it) }
        imageView.contentMode = UIViewContentMode.UIViewContentModeScaleAspectFit
        imageView.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        imageView.accessibilityLabel = contentDescription
        val secureCanvas = (field.layer.sublayers?.firstOrNull() as? CALayer)?.delegate as? UIView
        view =
            if (secureCanvas != null) {
                secureCanvas.subviews.forEach { (it as? UIView)?.removeFromSuperview() }
                secureCanvas.userInteractionEnabled = false
                imageView.setFrame(secureCanvas.bounds)
                secureCanvas.addSubview(imageView)
                secureCanvas
            } else {
                imageView
            }
    }

    fun release() {
        imageView.image = null
        imageView.removeFromSuperview()
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun ByteArray.toNSData(): NSData? {
    if (isEmpty()) return null
    return usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
}
