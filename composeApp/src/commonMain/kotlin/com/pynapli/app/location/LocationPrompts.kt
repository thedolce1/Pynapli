package com.pynapli.app.location

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Close

/** The server's refusal when it holds no current location for the viewer (Grid and Swipe). */
const val LOCATION_REQUIRED_CODE = "LOCATION_REQUIRED"

const val LOCATION_SERVICES_OFF_NOTICE = "Location is off. Turn it on to keep your grid nearby."

/**
 * What the Grid and the Swipe deck show when the server answered [LOCATION_REQUIRED_CODE] and the
 * silent heal could not run (the permission is not granted, or the fix failed): one button that asks
 * (or, granted, simply takes a fix), the last error, and the way to Settings when asking cannot help.
 */
@Composable
fun LocationRequiredPrompt(
    locationState: LocationUiState,
    onUseCurrentLocation: () -> Unit,
    modifier: Modifier = Modifier,
    message: String = "Use current location to load nearby profiles.",
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Button(
            onClick = onUseCurrentLocation,
            enabled = !locationState.isUpdating,
            modifier = Modifier.padding(top = 14.dp).handCursor(enabled = !locationState.isUpdating),
        ) {
            Text(text = if (locationState.isUpdating) "Updating..." else "Use current location")
        }
        locationState.errorMessage?.let { error ->
            Text(
                text = error,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
        // Blocked for good or services off: the way to Settings (or the browser's switch).
        LocationAccessHelp(locationState, modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * LOC-1: the small Grid banner for a member whose location services are off
 * ([LocationUiState.servicesOffNotice]). Opens the device's location switch; closing it keeps it away
 * until sign-out. Draws nothing where the platform has no settings screen to open.
 */
@Composable
fun LocationServicesOffBanner(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val opener = LocalLocationSettingsAccess.current.opener ?: return
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            // At the very top of the screen, like the photo nudge: the colour runs behind the status bar.
            modifier =
                Modifier
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Text(
                text = LOCATION_SERVICES_OFF_NOTICE,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { opener.open(LocationSettingsTarget.LocationServices) },
                modifier = Modifier.handCursor(),
            ) {
                Text("Turn on")
            }
            IconButton(onClick = onDismiss, modifier = Modifier.handCursor()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss location reminder",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
