package com.pynapli.app.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Canonical confirm dialog. The Block / Hide / leave-style confirmations were near-identical
 * copies (title + body + a confirm button that swaps in a spinner while busy + Cancel); this is
 * the one implementation. Set [destructive] for irreversible actions (Block, Delete) to tint the
 * confirm button with the error color.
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
            Button(
                onClick = onConfirm,
                enabled = !isBusy,
                colors =
                    if (destructive) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                modifier = Modifier.handCursor(enabled = !isBusy),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        color =
                            if (destructive) {
                                MaterialTheme.colorScheme.onError
                            } else {
                                MaterialTheme.colorScheme.onPrimary
                            },
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Text(confirmLabel)
                }
            }
        },
        dismissButton = {
            Row {
                if (secondaryLabel != null && onSecondary != null) {
                    TextButton(onClick = onSecondary, enabled = !isBusy, modifier = Modifier.handCursor(enabled = !isBusy)) {
                        Text(secondaryLabel)
                    }
                }
                TextButton(onClick = onDismiss, enabled = !isBusy, modifier = Modifier.handCursor(enabled = !isBusy)) { Text(cancelLabel) }
            }
        },
    )
}
