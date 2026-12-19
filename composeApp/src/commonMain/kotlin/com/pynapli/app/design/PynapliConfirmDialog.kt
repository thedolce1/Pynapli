package com.pynapli.app.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/**
 * Canonical confirm dialog. The Block / Hide / leave-style confirmations were near-identical
 * copies (title + body + a confirm button that swaps in a spinner while busy + Cancel); this is
 * the one implementation. Set [destructive] for irreversible actions (Block, Delete) to give the
 * confirm button the [PynapliButtonStyle.Destructive] style. While [isBusy] the confirm button shows
 * its loading spinner at the same size and the other actions are disabled; Cancel is the quiet
 * [PynapliButtonStyle.Dismissive] style, so the only colour is on the action itself.
 */
@Composable
fun PynapliConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    isBusy: Boolean = false,
    cancelLabel: String = "Cancel",
    // An optional second action next to Cancel (e.g. "Unmatch and report"); disabled while busy.
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    // Optional controls under the body (e.g. Block's "Also block {partner}" tick).
    extraContent: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (extraContent == null) {
                Text(body)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(body)
                    extraContent()
                }
            }
        },
        confirmButton = {
            PynapliButton(
                text = confirmLabel,
                onClick = onConfirm,
                style = if (destructive) PynapliButtonStyle.Destructive else PynapliButtonStyle.Primary,
                size = PynapliButtonSize.Compact,
                isLoading = isBusy,
            )
        },
        dismissButton = {
            Row {
                if (secondaryLabel != null && onSecondary != null) {
                    PynapliButton(
                        text = secondaryLabel,
                        onClick = onSecondary,
                        style = PynapliButtonStyle.Text,
                        size = PynapliButtonSize.Compact,
                        enabled = !isBusy,
                    )
                }
                PynapliButton(
                    text = cancelLabel,
                    onClick = onDismiss,
                    style = PynapliButtonStyle.Dismissive,
                    size = PynapliButtonSize.Compact,
                    enabled = !isBusy,
                )
            }
        },
    )
}
