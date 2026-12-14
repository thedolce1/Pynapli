package com.pynapli.app

import com.pynapli.app.conversation.iosSecureCanvasAvailable
import com.pynapli.app.security.CountingScreenSecurity
import com.pynapli.app.security.ScreenSecurity

/**
 * The iOS half of [ScreenSecurity] (SEC-7, #2). iOS cannot block screenshots the way Android's
 * `FLAG_SECURE` does, so this only reports when a sensitive screen is up (the Tonight "Here now"
 * roster and check-in sheets, profile peeks, Confirm it's you); the Swift shell does the hiding:
 *
 *  - while [isSensitiveScreenShown] is true and `UIScreen.isCaptured` is true (recording, AirPlay,
 *    mirroring), it covers the window with a blur, re-checking on
 *    `UIScreen.capturedDidChangeNotification` and on every [onSensitiveScreenChanged] call;
 *  - independently of this class, it covers the whole app with an opaque brand cover on
 *    `sceneWillResignActive` (removed on `sceneDidBecomeActive`) so the app-switcher snapshot never
 *    shows a chat, an album or a roster.
 *
 * Both are required steps in docs/IOS_BRINGUP_PLAN.md. Main-thread only, like Compose effects.
 */
class IosScreenSecurity : ScreenSecurity {
    private val counter = CountingScreenSecurity { shown -> onSensitiveScreenChanged?.invoke(shown) }

    /** Set by the Swift shell; called with true when the first sensitive screen appears, false when the last goes. */
    var onSensitiveScreenChanged: ((Boolean) -> Unit)? = null

    // MC-VO: a view-once photo draws inside a secure layer (SecureImageSurface), which captures render black. Only
    // when this iOS exposes that layer: without it the viewer shows no photo (fails closed), and the composer must
    // not promise "Screenshots are blocked". Probed once, on first read (composition, the main thread).
    override val blocksCapture: Boolean by lazy { iosSecureCanvasAvailable() }

    /** True while any sensitive screen is shown. */
    val isSensitiveScreenShown: Boolean get() = counter.isSecure

    override fun acquire() = counter.acquire()

    override fun release() = counter.release()
}
