package com.pynapli.app.verification

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.VerifiedBadge
import com.pynapli.app.design.handCursor
import com.pynapli.shared.network.dto.PhotoVerificationStatus

/**
 * "Get verified": the server's pose, then one selfie doing it. [onPickSelfie] is the platform photo
 * picker; null where the shell has none wired (the selfie action is then hidden, not dead). With
 * [couple] (RT-5 D1) it is "Verify as a couple": one selfie of both partners doing the pose.
 */
@Composable
internal fun PhotoVerificationSheet(
    state: PhotoVerificationUiState,
    retryLabel: String?,
    onDismiss: () -> Unit,
    onRequestChallenge: () -> Unit,
    onPickSelfie: (() -> Unit)?,
    couple: Boolean = false,
) {
    val copy = if (couple) PhotoVerificationCopy.Couple else PhotoVerificationCopy.Single
    PynapliBottomSheet(onDismiss = onDismiss) {
        PynapliSheetColumn {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VerifiedBadge(size = 20.dp)
                PynapliSheetTitle(copy.title)
            }
            Text(
                text = copy.intro,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )

            when {
                !state.loaded && state.isLoading ->
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))

                state.status == PhotoVerificationStatus.VERIFIED ->
                    StatusLine(copy.verified)

                state.status == PhotoVerificationStatus.PENDING ->
                    StatusLine("Your selfie is being reviewed. We'll let you know when it's done.")

                state.status == PhotoVerificationStatus.CHALLENGE -> {
                    Text(
                        text = "Your pose",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = state.poseInstruction.orEmpty(),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag(PhotoVerificationTags.POSE),
                    )
                    Text(
                        text = copy.poseHint,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (onPickSelfie != null) {
                        Button(
                            onClick = onPickSelfie,
                            enabled = state.canTakeSelfie,
                            modifier = Modifier.fillMaxWidth().handCursor(enabled = state.canTakeSelfie),
                        ) {
                            Text(if (state.isSubmitting) "Sending your selfie" else "Take or choose selfie")
                        }
                    } else {
                        StatusLine("Selfie upload isn't available in this version of the app yet.")
                    }
                }

                else -> {
                    if (state.status == PhotoVerificationStatus.REJECTED) {
                        Text(
                            text = state.rejectionReason ?: "Your last selfie wasn't accepted.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        retryLabel?.let { StatusLine(it) }
                    }
                    OutlinedButton(
                        onClick = onRequestChallenge,
                        enabled = state.canRequestChallenge,
                        modifier = Modifier.fillMaxWidth().handCursor(enabled = state.canRequestChallenge),
                    ) {
                        Text(
                            when {
                                state.isRequestingChallenge -> "Getting your pose"
                                state.status == PhotoVerificationStatus.REJECTED -> "Try again"
                                else -> "Get my pose"
                            },
                        )
                    }
                }
            }

            state.errorMessage?.let { message ->
                Text(
                    text = message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private enum class PhotoVerificationCopy(
    val title: String,
    val intro: String,
    val verified: String,
    val poseHint: String,
) {
    Single(
        title = "Photo verification",
        intro =
            "Take a selfie doing the pose we show you. A reviewer compares it with your profile photos. " +
                "The selfie is never shown on your profile and is deleted after the review.",
        verified = "You're verified. Your profile shows the verified badge.",
        poseHint = "Face the camera in good light, on your own. Take it within 10 minutes.",
    ),
    Couple(
        title = "Verify as a couple",
        intro =
            "Take one selfie together, both faces in the pose. A reviewer compares it with both of your " +
                "profile photos. The selfie is never shown on your profiles and is deleted after the review.",
        verified = "You're verified as a couple. Both of your profiles show the couple badge.",
        poseHint = "Face the camera together in good light, just the two of you. Take it within 10 minutes.",
    ),
}

@Composable
private fun StatusLine(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

internal object PhotoVerificationTags {
    const val POSE = "photo-verification-pose"
}

/** Profile Hub row value for the current photo verification status. */
internal fun PhotoVerificationUiState.hubSummary(): String =
    when (status) {
        PhotoVerificationStatus.VERIFIED -> "Verified"
        PhotoVerificationStatus.PENDING -> "Under review"
        PhotoVerificationStatus.CHALLENGE -> "Take your selfie"
        PhotoVerificationStatus.REJECTED -> "Not accepted, try again"
        else -> "Get verified"
    }

/** RT-5 D1: Profile Hub "Verify as a couple" row value; the same on both partners' hubs. */
internal fun PhotoVerificationUiState.coupleHubSummary(): String =
    when (status) {
        PhotoVerificationStatus.VERIFIED -> "Verified couple"
        PhotoVerificationStatus.PENDING -> "Under review"
        PhotoVerificationStatus.CHALLENGE -> "Take your selfie together"
        PhotoVerificationStatus.REJECTED -> "Not accepted, try again"
        else -> "One selfie, both of you"
    }
