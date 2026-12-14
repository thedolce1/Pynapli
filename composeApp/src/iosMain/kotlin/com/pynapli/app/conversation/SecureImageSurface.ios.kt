package com.pynapli.app.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitView
import com.pynapli.app.design.PynapliColors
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

/** MC-VO: shown instead of the photo when the secure layer can't be found: the photo is never drawn plainly. */
internal const val VIEW_ONCE_NOT_SECURE_MESSAGE = "Can't show this photo securely on this device."

/**
 * MC-VO on iOS: the photo is drawn inside the secure layer of a `UITextField` with `secureTextEntry` on (the
 * capture-protected layer the system uses for passwords), so screenshots, screen recordings and mirroring show it
 * black. The text field is never shown or focused; only its secure canvas is hosted. FAILS CLOSED: if this iOS
 * doesn't expose that canvas, the photo is never decoded or drawn, and a short message shows instead; the
 * composer never promises "Screenshots are blocked" there either ([iosSecureCanvasAvailable], IosScreenSecurity).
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
    val surface = remember(bytes) { SecureImageHost.create(bytes, contentDescription) }
    if (surface == null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = VIEW_ONCE_NOT_SECURE_MESSAGE,
                color = PynapliColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }
    UIKitView(
        factory = { surface.view },
        modifier = modifier,
        onRelease = { surface.release() },
    )
}

/**
 * MC-VO: whether this iOS exposes the secure canvas the photo is drawn into. Probed once on a throwaway text field;
 * the composer's "Screenshots are blocked" copy depends on it (IosScreenSecurity.blocksCapture).
 */
@OptIn(ExperimentalForeignApi::class)
internal fun iosSecureCanvasAvailable(): Boolean = secureCanvasOf(newSecureField()) != null

@OptIn(ExperimentalForeignApi::class)
private fun newSecureField(): UITextField =
    UITextField().apply {
        secureTextEntry = true
        userInteractionEnabled = false
        layoutIfNeeded()
    }

@OptIn(ExperimentalForeignApi::class)
private fun secureCanvasOf(field: UITextField): UIView? = (field.layer.sublayers?.firstOrNull() as? CALayer)?.delegate as? UIView

@OptIn(ExperimentalForeignApi::class)
private class SecureImageHost private constructor(
    // Kept alive while shown: the secure canvas belongs to it.
    private val field: UITextField,
    val view: UIView,
    private val imageView: UIImageView,
) {
    fun release() {
        imageView.image = null
        imageView.removeFromSuperview()
    }

    companion object {
        /** Null when the secure canvas isn't there: then nothing of the photo is decoded or put on screen. */
        fun create(
            bytes: ByteArray,
            contentDescription: String,
        ): SecureImageHost? {
            val field = newSecureField()
            val secureCanvas = secureCanvasOf(field) ?: return null
            val imageView = UIImageView()
            imageView.image = bytes.toNSData()?.let { UIImage(data = it) }
            imageView.contentMode = UIViewContentMode.UIViewContentModeScaleAspectFit
            imageView.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
            imageView.accessibilityLabel = contentDescription
            secureCanvas.subviews.forEach { (it as? UIView)?.removeFromSuperview() }
            secureCanvas.userInteractionEnabled = false
            imageView.setFrame(secureCanvas.bounds)
            secureCanvas.addSubview(imageView)
            return SecureImageHost(field = field, view = secureCanvas, imageView = imageView)
        }
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun ByteArray.toNSData(): NSData? {
    if (isEmpty()) return null
    return usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
}
