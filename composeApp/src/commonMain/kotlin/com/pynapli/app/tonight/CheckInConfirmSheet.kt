package com.pynapli.app.tonight

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.wideChipHeight
import com.pynapli.app.security.SecureWhileShown
import com.pynapli.shared.network.dto.TONIGHT_PRECISION_ZONE
import com.pynapli.shared.network.dto.TonightCheckInDelays

/**
 * Tonight T4c check-in confirmation: who will see the member at [venue] and when, in plain words,
 * the delay choice (about 15 minutes by default, or about 30; never "now"), and the together and
 * precision lines when they apply. A refusal from the server shows here as [message] (honest copy
 * from [tonightCheckInErrorCopy]); [verificationRequired] adds a way to the photo verification.
 * Screen-protected while shown.
 */
@Composable
fun CheckInConfirmSheet(
    venue: TonightVenueUi,
    together: Boolean,
    // The session's current map precision: at "zone", checking in moves it to city level for tonight.
    locationPrecision: String,
    isSubmitting: Boolean,
    message: String?,
    verificationRequired: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (delay: String) -> Unit,
    onOpenPhotoVerification: (() -> Unit)?,
    onDismissMessage: () -> Unit,
) {
    SecureWhileShown()
    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = Modifier.testTag(VenueSheetTags.CONFIRM),
    ) {
        CheckInConfirmBody(
            venue = venue,
            together = together,
            locationPrecision = locationPrecision,
            isSubmitting = isSubmitting,
            message = message,
            verificationRequired = verificationRequired,
            onConfirm = onConfirm,
            onOpenPhotoVerification = onOpenPhotoVerification,
            onDismissMessage = onDismissMessage,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CheckInConfirmBody(
    venue: TonightVenueUi,
    together: Boolean,
    locationPrecision: String,
    isSubmitting: Boolean,
    message: String?,
    verificationRequired: Boolean,
    onConfirm: (delay: String) -> Unit,
    onOpenPhotoVerification: (() -> Unit)? = null,
    onDismissMessage: () -> Unit = {},
) {
    var delay by remember { mutableStateOf(TonightCheckInDelays.ABOUT_15_MINUTES) }

    PynapliSheetColumn {
        PynapliSheetTitle(text = "Check in at ${venue.name}")
        venue.cityName?.let { Text(it, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall) }

        Text(
            checkInPrivacyCopy(delay),
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag(CHECK_IN_PRIVACY_TAG),
        )
        if (together) {
            Text(
                CHECK_IN_TOGETHER_COPY,
                color = PynapliColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.testTag(VenueSheetTags.CONFIRM_TOGETHER),
            )
        }
        if (locationPrecision == TONIGHT_PRECISION_ZONE) {
            Text(
                CHECK_IN_CITY_PRECISION_COPY,
                color = PynapliColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag(VenueSheetTags.CONFIRM_CITY_PRECISION),
            )
        }

        PynapliSectionTitle("Others here see you from")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CHECK_IN_DELAY_CHOICES.forEach { (value, label) ->
                PynapliPill(
                    text = label,
                    selected = delay == value,
                    onClick = { delay = value },
                    modifier =
                        Modifier
                            .wideChipHeight()
                            .semantics { selected = delay == value }
                            .testTag(VenueSheetTags.delay(value)),
                )
            }
        }

        message?.let { VenueMessage(it, onDismissMessage) }
        if (verificationRequired && onOpenPhotoVerification != null) {
            TextButton(
                onClick = onOpenPhotoVerification,
                modifier = Modifier.testTag(VenueSheetTags.CONFIRM_VERIFY).handCursor(),
            ) { Text("Verify your photo") }
        }

        PynapliButton(
            text =
                when {
                    isSubmitting -> "Checking in…"
                    together -> "Ask my partner"
                    else -> "Check in"
                },
            onClick = { if (!isSubmitting) onConfirm(delay) },
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.CONFIRM_SUBMIT),
        )
    }
}

/** Founder copy (T4c): who sees a check-in, from when (the chosen delay), and what is kept. */
internal fun checkInPrivacyCopy(delay: String): String =
    "Only verified members who are checked in here too will see you, from about $delay minutes after you check in. " +
        "Nobody else sees the venue: not on the Grid, your profile, the map or any notification. " +
        "Checking out removes it straight away, and we don't keep a record."

internal const val CHECK_IN_TOGETHER_COPY = "Your partner has to approve this first, and the delay counts from their approval."

internal const val CHECK_IN_CITY_PRECISION_COPY =
    "While you're here, others see your session at city level only, and it stays that way for the rest of tonight."

private const val CHECK_IN_PRIVACY_TAG = "tonight-checkin-confirm-privacy"

private val CHECK_IN_DELAY_CHOICES =
    listOf(
        TonightCheckInDelays.ABOUT_15_MINUTES to "About 15 min",
        TonightCheckInDelays.ABOUT_30_MINUTES to "About 30 min",
    )
