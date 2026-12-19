package com.pynapli.app.design

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester

/**
 * Canonical confirm dialog, on the [PynapliDialog] shell (slice UI-4). The Block / Hide / leave-style
 * confirmations were near-identical copies (title + body + a confirm button that swaps in a spinner
 * while busy + Cancel); this is the one implementation.
 *
 * The actions stack full width, the Tinder/iOS action-sheet order: the confirm on top
 * ([PynapliButtonStyle.Primary], or [PynapliButtonStyle.Destructive] when [destructive], for
 * irreversible actions like Block and Delete), then the optional [secondaryLabel] action
 * ([PynapliButtonStyle.Text], e.g. "Unmatch and report"), then [cancelLabel] in the quiet
 * [PynapliButtonStyle.Dismissive] style, so the only colour is on the action itself.
 *
 * While [isBusy] the confirm shows its loading spinner at the same size and ignores clicks (no
 * double confirm), the other actions are disabled, and back, Esc and an outside tap do nothing.
 *
 * On a keyboard-likely (Medium+) window the dialog opens with focus on the confirm, so Enter
 * confirms; when [initialFocusOnCancel] (the default for a [destructive] dialog, and set by any caller
 * whose confirm can't be undone, like the one-time gender change) focus starts on Cancel instead, so a
 * stray Enter never commits it. Phones never move focus.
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
    // An optional second action under the confirm (e.g. "Unmatch and report"); disabled while busy.
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    // Optional controls under the body (e.g. Block's "Also block {partner}" tick).
    extraContent: (@Composable () -> Unit)? = null,
    // Start keyboard focus on Cancel: for any confirm that can't be undone, red or not.
    initialFocusOnCancel: Boolean = destructive,
) {
    val wide = currentPynapliWindowSizeClass() != PynapliWindowSizeClass.Compact
    val initialFocus = remember { FocusRequester() }
    PynapliDialog(
        onDismiss = onDismiss,
        title = title,
        body = body,
        dismissible = !isBusy,
        content =
            if (extraContent != null) {
                @Composable { extraContent() }
            } else {
                null
            },
        actions = {
            PynapliButton(
                text = confirmLabel,
                onClick = onConfirm,
                style = if (destructive) PynapliButtonStyle.Destructive else PynapliButtonStyle.Primary,
                isLoading = isBusy,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(if (initialFocusOnCancel) Modifier else Modifier.focusRequester(initialFocus)),
            )
            if (secondaryLabel != null && onSecondary != null) {
                PynapliButton(
                    text = secondaryLabel,
                    onClick = onSecondary,
                    style = PynapliButtonStyle.Text,
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PynapliButton(
                text = cancelLabel,
                onClick = onDismiss,
                style = PynapliButtonStyle.Dismissive,
                enabled = !isBusy,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(if (initialFocusOnCancel) Modifier.focusRequester(initialFocus) else Modifier),
            )
            LaunchedEffect(wide) {
                // runCatching: a requester that is not attached yet (or a platform that refuses focus) is not an error.
                if (wide) runCatching { initialFocus.requestFocus() }
            }
        },
    )
}
