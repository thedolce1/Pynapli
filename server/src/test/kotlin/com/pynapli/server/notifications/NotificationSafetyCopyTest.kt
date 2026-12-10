package com.pynapli.server.notifications

import com.pynapli.shared.network.dto.NotificationDetailLevel
import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * AC-6 review: safety pushes show on lock screens and, on Android, under the discreet "Calculator" alias.
 * Their bodies never name the app (the Android client also swaps in its own neutral line under that alias).
 */
class NotificationSafetyCopyTest {
    private val safetyKinds =
        listOf(
            NotificationKind.SYSTEM_SAFETY,
            NotificationKind.SAFETY_CHECK_IN_DUE,
            NotificationKind.SAFETY_OVERDUE_SELF,
            NotificationKind.SAFETY_PARTNER_SHARED,
            NotificationKind.SAFETY_PARTNER_OVERDUE,
            NotificationKind.SAFETY_PARTNER_OK,
        )

    @Test
    fun noSafetyBodyNamesTheApp() {
        for (kind in safetyKinds) {
            val body = notificationCopy(kind, NotificationDetailLevel.STANDARD).body
            assertFalse(body.contains("Pynapli", ignoreCase = true), "$kind body names the app: $body")
        }
    }
}
