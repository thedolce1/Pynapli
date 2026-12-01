package com.pynapli.app

import android.app.Activity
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
    private val counter =
        CountingScreenSecurity { secure ->
            if (secure) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

    override fun acquire() = counter.acquire()

    override fun release() = counter.release()
}
