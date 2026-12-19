package com.pynapli.app.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliConfirmDialog
import com.pynapli.app.design.PynapliDialog
import com.pynapli.app.design.PynapliLayout
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.shared.network.dto.ReportCategory

/** What the Block confirmation asked for: an optional reason and, MC-2, whether to also block the linked partner. */
data class BlockChoice(
    val reason: String? = null,
    val alsoBlockLinkedPartner: Boolean = false,
)

/**
 * The Block confirmation. MC-2 (M14): [linkedPartnerName] non-null (only for a partner the server showed on this
 * profile, [ProfileDetailUiState.blockPartnerOffer]) adds an "Also block {name}" tick, unticked every time it opens.
 */
@Composable
internal fun BlockConfirmDialog(
    displayName: String,
    isBlocking: Boolean,
    onConfirm: (BlockChoice) -> Unit,
    onDismiss: () -> Unit,
    linkedPartnerName: String? = null,
) {
    var alsoBlockPartner by remember { mutableStateOf(false) }
    PynapliConfirmDialog(
        title = "Block $displayName?",
        body =
            "They will not see you in the grid or messages, " +
                "and any open conversation will be hidden.",
        confirmLabel = "Block",
        destructive = true,
        isBusy = isBlocking,
        onConfirm = { onConfirm(BlockChoice(alsoBlockLinkedPartner = linkedPartnerName != null && alsoBlockPartner)) },
        onDismiss = onDismiss,
        extraContent =
            linkedPartnerName?.let { partnerName ->
                @Composable {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = alsoBlockPartner,
                            onCheckedChange = { alsoBlockPartner = it },
                            enabled = !isBlocking,
                            modifier = Modifier.handCursor(enabled = !isBlocking).testTag(BlockDialogTestTags.alsoBlockPartner),
                        )
                        Text(
                            text = "Also block $partnerName",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
    )
}

object BlockDialogTestTags {
    const val alsoBlockPartner: String = "block-also-partner"
}

@Composable
internal fun HideProfileConfirmDialog(
    displayName: String,
    isHiding: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    PynapliConfirmDialog(
        title = "Hide $displayName?",
        body =
            "They will stop appearing in your Grid and Swipe deck. " +
                "You can unhide them from Safety Center.",
        confirmLabel = "Hide",
        isBusy = isHiding,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun ReportCategoryDialog(
    isSubmitting: Boolean,
    onSubmit: (category: String, note: String?) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Report this profile",
) {
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    val canSubmit = selectedCategory != null
    PynapliDialog(
        onDismiss = onDismiss,
        title = title,
        body = "Pick the closest reason. Moderators review reports.",
        dismissible = !isSubmitting,
        actions = {
            PynapliButton(
                text = "Submit",
                onClick = {
                    val category = selectedCategory ?: return@PynapliButton
                    onSubmit(category, null)
                },
                enabled = canSubmit,
                isLoading = isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            )
            PynapliButton(
                text = "Cancel",
                onClick = onDismiss,
                style = PynapliButtonStyle.Dismissive,
                enabled = !isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        // One choice at a time: radio-button rows, so a screen reader hears "selected" on the picked reason.
        Column(modifier = Modifier.selectableGroup()) {
            ReportCategory.ALL.forEach { category ->
                val selected = selectedCategory == category
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = PynapliLayout.MinTouchTarget)
                            .clip(PynapliShape.CardShape)
                            .handCursor(enabled = !isSubmitting)
                            .selectable(
                                selected = selected,
                                enabled = !isSubmitting,
                                role = Role.RadioButton,
                                onClick = { selectedCategory = category },
                            ).padding(horizontal = 12.dp),
                ) {
                    Text(
                        text = category.toReportLabel(),
                        color = PynapliColors.TextPrimary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            tint = PynapliColors.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun String.toReportLabel(): String =
    when (this) {
        ReportCategory.UNDERAGE_USER -> "Underage user"
        ReportCategory.HARASSMENT_OR_THREATS -> "Harassment or threats"
        ReportCategory.EXPLICIT_PUBLIC_CONTENT -> "Explicit public content"
        ReportCategory.SPAM_OR_FAKE_PROFILE -> "Spam or fake profile"
        ReportCategory.IMPERSONATION -> "Impersonation"
        ReportCategory.SOLICITATION -> "Solicitation"
        ReportCategory.NON_CONSENSUAL_CONTENT -> "Non-consensual content"
        ReportCategory.PRIVATE_INFO_DOXXING -> "Private info or doxxing"
        ReportCategory.OTHER -> "Other"
        else -> this
    }
