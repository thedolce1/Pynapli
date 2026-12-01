package com.pynapli.app.tonight

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliEmptyState
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.People
import com.pynapli.app.security.SecureWhileShown
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Tonight T4c "Here now": the viewer's own check-in (the only place its venue name is shown), and,
 * once their own delay has passed, the other verified members checked in there, as feed rows without
 * any distance (the server sends none). Also where a pending check-in is approved, declined or
 * withdrawn, and where the member checks out. The roster is read when the sheet opens or on
 * "Refresh" (60 an hour on the server), never polled. Screen-protected while shown.
 */
@Composable
fun VenueHereSheet(
    checkIn: TonightCheckInUi,
    venueState: TonightVenueState,
    onDismiss: () -> Unit,
    onLoadRoster: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
    onCheckOut: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    onDismissMessage: () -> Unit = {},
) {
    SecureWhileShown()
    val now by produceState(initialValue = currentMillis()) {
        while (true) {
            delay(HERE_CLOCK_TICK_MILLIS)
            value = currentMillis()
        }
    }
    val canRead = !checkIn.isPendingPartner && tonightCheckInVisibleNow(checkIn.visibleFrom, now)
    LaunchedEffect(checkIn.venueId, canRead) {
        if (canRead) onLoadRoster()
    }
    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = Modifier.testTag(VenueSheetTags.HERE),
    ) {
        VenueHereBody(
            checkIn = checkIn,
            venueState = venueState,
            nowMillis = now,
            onRefresh = onLoadRoster,
            onOpenProfile = onOpenProfile,
            onMessage = onMessage,
            onCheckOut = onCheckOut,
            onApprove = onApprove,
            onDecline = onDecline,
            onDismissMessage = onDismissMessage,
        )
    }
}

@Composable
internal fun VenueHereBody(
    checkIn: TonightCheckInUi,
    venueState: TonightVenueState,
    nowMillis: Long,
    onRefresh: () -> Unit = {},
    onOpenProfile: (String) -> Unit = {},
    onMessage: (String) -> Unit = {},
    onCheckOut: () -> Unit = {},
    onApprove: () -> Unit = {},
    onDecline: () -> Unit = {},
    onDismissMessage: () -> Unit = {},
) {
    PynapliSheetColumn {
        PynapliSheetTitle(text = checkIn.venueName)
        checkIn.venueCityName?.let { Text(it, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall) }

        when {
            checkIn.isPendingPartner && checkIn.needsYourApproval -> {
                Text(
                    "Your partner wants to check you both in here. $CHECK_IN_APPROVAL_COPY",
                    color = PynapliColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PynapliButton(
                        "Decline",
                        onDecline,
                        Modifier.weight(1f).testTag(VenueSheetTags.HERE_DECLINE),
                        style = PynapliButtonStyle.Secondary,
                    )
                    PynapliButton(
                        if (venueState.isSubmitting) "Approving…" else "Approve",
                        { if (!venueState.isSubmitting) onApprove() },
                        Modifier.weight(1f).testTag(VenueSheetTags.HERE_APPROVE),
                    )
                }
                venueState.message?.let { VenueMessage(it, onDismiss = onDismissMessage) }
            }
            checkIn.isPendingPartner ->
                Text(
                    "Waiting for your partner to approve. Others here can't see this check-in until they do.",
                    color = PynapliColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            !tonightCheckInVisibleNow(checkIn.visibleFrom, nowMillis) ->
                Text(
                    tonightClockLabel(checkIn.visibleFrom)?.let {
                        "Others checked in here can see you from $it, and you'll see them then too."
                    } ?: "Others checked in here can see you soon, and you'll see them then too.",
                    color = PynapliColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag(VenueSheetTags.HERE_NOT_YET),
                )
            else -> HereNowRoster(venueState, onRefresh, onOpenProfile, onMessage)
        }

        PynapliButton(
            text = if (checkIn.isPendingPartner && !checkIn.needsYourApproval) "Cancel check-in" else "Check out",
            onClick = onCheckOut,
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.HERE_CHECK_OUT),
            style = PynapliButtonStyle.Secondary,
        )
        Text(
            "Checking out removes it straight away. Nobody else sees the venue unless you share it with your partner.",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun HereNowRoster(
    venueState: TonightVenueState,
    onRefresh: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            "Here now",
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onRefresh,
            enabled = !venueState.rosterLoading,
            modifier = Modifier.testTag(VenueSheetTags.HERE_REFRESH).handCursor(enabled = !venueState.rosterLoading),
        ) { Text("Refresh") }
    }
    venueState.rosterMessage?.let { Text(it, color = PynapliColors.TextSecondary, style = MaterialTheme.typography.bodySmall) }
    when {
        venueState.roster.isEmpty() && venueState.rosterLoading ->
            Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
            }
        venueState.roster.isEmpty() ->
            PynapliEmptyState(
                icon = Icons.Filled.People,
                title = HERE_EMPTY_COPY,
                subtitle = "Verified members who check in here show up after their own delay.",
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(VenueSheetTags.HERE_EMPTY),
            )
        else ->
            // The same rows as the feed; the server sends no distance, zone or bubble for them.
            Column(modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.HERE_LIST)) {
                venueState.roster.forEach { item ->
                    TonightSessionRow(item = item, onOpenProfile = onOpenProfile, onMessage = onMessage)
                }
            }
    }
}

@OptIn(ExperimentalTime::class)
private fun currentMillis(): Long = Clock.System.now().toEpochMilliseconds()

internal const val HERE_EMPTY_COPY = "Nobody else visible here yet."

private const val CHECK_IN_APPROVAL_COPY =
    "Only verified members checked in here too will see you, after a delay. Nobody else sees the venue unless you share it with your partner."

private const val HERE_CLOCK_TICK_MILLIS = 30_000L
