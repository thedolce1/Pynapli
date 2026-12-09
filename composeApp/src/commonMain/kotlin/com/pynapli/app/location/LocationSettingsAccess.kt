package com.pynapli.app.location

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.handCursor

/** The OS screen that turns location back on. */
enum class LocationSettingsTarget {
    /** This app's own permission page (Android app details). */
    AppPermission,

    /** The device-wide location services switch. */
    LocationServices,
}

/**
 * Opens OS settings for location. Implemented by a shell that has such screens (Android); the shared
 * UI only knows this interface, so no OS call leaves the platform module.
 */
fun interface LocationSettingsOpener {
    /** Opens the screen for [target]; false when the device has nowhere to send the member. */
    fun open(target: LocationSettingsTarget): Boolean
}

/**
 * How this platform lets a member undo a blocked location: an [opener] where the OS has a settings
 * screen to open (Android, iOS), or a [blockedHint] that explains where the switch is (a browser cannot
 * open its own site settings). Both null: nothing extra is shown (the desktop dev shell).
 */
@Immutable
data class LocationSettingsAccess(
    val opener: LocationSettingsOpener? = null,
    val blockedHint: String? = null,
)

/** Provided once by each shell around `PynapliApp`, read by [LocationAccessHelp]. */
val LocalLocationSettingsAccess = staticCompositionLocalOf { LocationSettingsAccess() }

/** Wraps a shell's `PynapliApp` so the Location step and the Grid know how to reach Settings. */
@Composable
fun ProvideLocationSettingsAccess(
    access: LocationSettingsAccess,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalLocationSettingsAccess provides access, content = content)
}

/**
 * What [LocationAccessHelp] points the member to: the blocked reason, or (with [includePlainDenial],
 * the sign-up Location step) the app's permission page after a plain refusal too. Null: nothing.
 */
fun locationSettingsReason(
    state: LocationUiState,
    includePlainDenial: Boolean,
): LocationBlockedReason? =
    state.blockedReason
        ?: LocationBlockedReason.PermissionBlocked.takeIf { includePlainDenial && state.permissionDenied }

/** What the sign-up Location step shows (LOC-1); see [locationStepControls]. */
@Immutable
data class LocationStepControls(
    /** The share button. */
    val showShare: Boolean,
    val shareLabel: String,
    /** "Open Settings" (the platform has an opener and something to undo). */
    val showOpenSettings: Boolean,
    /** The platform's hint for where the switch is (no opener: a browser). */
    val showHint: Boolean,
)

const val SHARE_LOCATION_LABEL = "Share my location"
const val TRY_AGAIN_LOCATION_LABEL = "Try again"

/**
 * The sign-up Location step's rules (LOC-1: required, never a skip):
 * - Blocked for good where the platform can open Settings: Settings is the only way on, the share
 *   button (which can no longer ask) goes. Without an opener (web, desktop) the button stays, since
 *   the browser's hint ends with tapping it again.
 * - A plain refusal or services off: Open Settings (or the hint) and the share button.
 * - An ask that ended without a location (no fix, a failed send): the reason and "Try again".
 */
fun locationStepControls(
    state: LocationUiState,
    hasOpener: Boolean,
    hasHint: Boolean,
): LocationStepControls {
    val reason = locationSettingsReason(state, includePlainDenial = true)
    val settingsOnly = state.blockedReason == LocationBlockedReason.PermissionBlocked && hasOpener
    return LocationStepControls(
        showShare = !settingsOnly,
        shareLabel = if (state.errorMessage != null) TRY_AGAIN_LOCATION_LABEL else SHARE_LOCATION_LABEL,
        showOpenSettings = reason != null && hasOpener,
        showHint = reason != null && !hasOpener && hasHint,
    )
}

/**
 * The way back when location is blocked: "Open Settings" where the platform can open it, otherwise
 * the platform's hint. Draws nothing when location is not blocked, unless [includePlainDenial] (the
 * sign-up Location step, LOC-1): then a plain refusal, which the share button can still ask again,
 * also offers the app's permission page. Used by the Location step, the Grid and the Swipe deck.
 */
@Composable
fun LocationAccessHelp(
    locationState: LocationUiState,
    modifier: Modifier = Modifier,
    includePlainDenial: Boolean = false,
) {
    val reason = locationSettingsReason(locationState, includePlainDenial) ?: return
    val access = LocalLocationSettingsAccess.current
    val opener = access.opener
    when {
        opener != null -> {
            val target =
                when (reason) {
                    LocationBlockedReason.PermissionBlocked -> LocationSettingsTarget.AppPermission
                    LocationBlockedReason.ServicesOff -> LocationSettingsTarget.LocationServices
                }
            TextButton(
                onClick = { opener.open(target) },
                modifier = modifier.handCursor(),
            ) {
                Text("Open Settings")
            }
        }

        access.blockedHint != null ->
            Text(
                text = access.blockedHint,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = modifier.padding(top = 8.dp),
            )
    }
}
