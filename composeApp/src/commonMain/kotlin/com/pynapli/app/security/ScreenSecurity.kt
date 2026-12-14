package com.pynapli.app.security

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Keeps the most sensitive screens out of screenshots, screen recordings and the recent-apps preview
 * (Tonight T4c: the "Here now" roster and the venue check-in sheets, PLAYING_TONIGHT_SPEC "Venue
 * check-in (T4)"). Each sheet calls [acquire] while it is shown and [release] when it goes; the
 * protection holds while anything still holds it (sheets can overlap).
 *
 * Per platform:
 * - Android: `AndroidScreenSecurity` in `:androidApp` sets `WindowManager.LayoutParams.FLAG_SECURE` on
 *   the Activity window (blocks screenshots and recordings, blanks the recents thumbnail). A secure
 *   [com.pynapli.app.design.PynapliBottomSheet] also sets it on its own window (`SecureFlagPolicy.SecureOn`).
 * - iOS: `IosScreenSecurity` reports the held state to the Swift shell, which blurs while
 *   `UIScreen.isCaptured` (recording/mirroring) is true (SEC-7; docs/IOS_BRINGUP_PLAN.md).
 * - Web: no-op; a browser page cannot stop screenshots.
 * - Desktop dev shell: no-op (never shipped).
 *
 * It is a deterrent on Android only, never a guarantee: a second camera still works, which the
 * threat table already accepts ("A co-present verified member can still screenshot who was there").
 */
interface ScreenSecurity {
    /**
     * MC-VO: whether a held screen keeps a view-once photo out of screenshots and recordings (Android's
     * FLAG_SECURE; iOS's secure layer, SecureImageSurface). The composer's helper copy says so only when it
     * does; a browser can't, and the copy says that instead.
     */
    val blocksCapture: Boolean get() = false

    fun acquire()

    fun release()
}

/** Platforms that can't protect the screen (web, the desktop dev shell). */
object NoOpScreenSecurity : ScreenSecurity {
    override fun acquire() = Unit

    override fun release() = Unit
}

/** Provided once by a shell that can protect the screen (Android, iOS); the default does nothing. */
val LocalScreenSecurity = staticCompositionLocalOf<ScreenSecurity> { NoOpScreenSecurity }

/** Wraps a shell's `PynapliApp` with its [ScreenSecurity]. */
@Composable
fun ProvideScreenSecurity(
    security: ScreenSecurity,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalScreenSecurity provides security, content = content)
}

/** Holds the screen protection while this composable is in the composition. */
@Composable
fun SecureWhileShown() {
    val security = LocalScreenSecurity.current
    DisposableEffect(security) {
        security.acquire()
        onDispose { security.release() }
    }
}

/**
 * A reference-counted [ScreenSecurity]: [apply] is told `true` when the first holder arrives and
 * `false` when the last one leaves. Main-thread only, like Compose effects.
 */
class CountingScreenSecurity(
    private val apply: (Boolean) -> Unit,
) : ScreenSecurity {
    private var holders = 0

    val isSecure: Boolean get() = holders > 0

    override fun acquire() {
        holders += 1
        if (holders == 1) apply(true)
    }

    override fun release() {
        if (holders == 0) return
        holders -= 1
        if (holders == 0) apply(false)
    }
}
