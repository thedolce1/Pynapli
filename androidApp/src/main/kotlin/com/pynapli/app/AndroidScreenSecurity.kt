package com.pynapli.app

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import com.pynapli.app.security.CountingScreenSecurity
import com.pynapli.app.security.ScreenSecurity

/**
 * The Android half of [ScreenSecurity] (Tonight T4c): while any sensitive sheet holds it (the "Here
 * now" roster, the venue picker, the check-in confirmation), `FLAG_SECURE` is set on this Activity's
 * window, so screenshots and screen recordings come out black and the recent-apps thumbnail is blank.
 * Cleared when the last sheet closes. Reference-counted because the sheets can overlap.
 */
internal class AndroidScreenSecurity(
    private val activity: Activity,
) : ScreenSecurity {
    private var discreet = false

    private val counter = CountingScreenSecurity { applySecureFlag() }

    // FLAG_SECURE blacks out screenshots, recordings and casting (MC-VO composer copy).
    override val blocksCapture: Boolean = true

    override fun acquire() = counter.acquire()

    override fun release() = counter.release()

    /**
     * SEC-3 finding 46: with the discreet icon on, the recent-apps preview must not show the app's
     * contents. API 33+ turns off just the recents screenshot (screenshots stay allowed); older
     * versions have no such switch, so FLAG_SECURE stays on for as long as discreet mode is.
     */
    fun setDiscreet(enabled: Boolean) {
        if (discreet == enabled) return
        discreet = enabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.setRecentsScreenshotEnabled(!enabled)
        } else {
            applySecureFlag()
        }
    }

    private fun applySecureFlag() {
        val discreetNeedsFlag = discreet && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        if (counter.isSecure || discreetNeedsFlag) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
