package com.pynapli.app.location

import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString

/**
 * LOC-1: the way back for an iOS member who refused location. iOS never shows the When-In-Use prompt
 * twice, so after a refusal the Location step, the Grid and the Swipe deck offer "Open Settings",
 * which opens this app's own page in Settings (`UIApplication.openSettingsURLString`). iOS has no
 * public link to the device-wide Location Services switch, so both targets open the app's page; its
 * Location row leads on from there.
 *
 * STATUS: type-checked only, like the rest of iosMain (docs/IOS_BRINGUP_PLAN.md); never run.
 */
class IosLocationSettingsOpener : LocationSettingsOpener {
    override fun open(target: LocationSettingsTarget): Boolean {
        val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return false
        val application = UIApplication.sharedApplication
        if (!application.canOpenURL(url)) return false
        application.openURL(url, emptyMap<Any?, Any?>(), null)
        return true
    }
}

/** What iOS provides around `PynapliApp` (IosPynapliEntry). */
val IosLocationSettingsAccess = LocationSettingsAccess(opener = IosLocationSettingsOpener())
