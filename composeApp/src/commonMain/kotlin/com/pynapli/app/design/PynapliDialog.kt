package com.pynapli.app.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * The app's one dialog shell (slice UI-4, docs/DESIGN_SPEC.md "Dialogs"). Every dialog is built on
 * it: [PynapliConfirmDialog] for a confirm, this directly for a dialog that carries a form or a
 * variable set of actions (change password, appeal, report reason, glossary). Never a raw Material
 * `AlertDialog`: its 28dp corners, baseline grey container and gold text Cancel are what SYS-4 found.
 *
 * A Material [Dialog] holding a [PynapliColors.SurfaceRaised] card with [PynapliShape.DialogShape]
 * corners and a 1dp [PynapliColors.Border], [PynapliDialogTokens.MinWidth]..[PynapliDialogTokens.MaxWidth]
 * wide. Top to bottom: an optional [icon], the [title] (`titleMedium`, semibold, a heading for screen
 * readers), the [body] (`bodyMedium`, [PynapliColors.TextSecondary]), the [content] slot, then the
 * [actions] stacked full width. Bare `Text` in [content] inherits the body style and colour, as it
 * did in the old AlertDialog text slot.
 *
 * The title stays put and the actions stay pinned; [body] and [content] scroll together when they
 * don't fit ([scrollable]). Content inside that region must not scroll vertically itself (nested
 * vertical scrolling has no height to measure against); pass [scrollable] = false if it must.
 *
 * Back on Android, and Esc on a keyboard (web, desktop), call [onDismiss] through the [Dialog]'s own
 * back handling, exactly as the stock AlertDialog did, as does a tap outside the card; Esc from a
 * focused control inside the card is answered by the card itself (no `closeOnEscape` needed). While
 * [dismissible] is false (a request is in flight) all three are ignored, so a busy dialog can't be
 * closed under its own spinner; the caller's Cancel is disabled for the same reason.
 *
 * [modifier] goes on the card, so a caller's `testTag` stays on the dialog.
 */
@Composable
fun PynapliDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    body: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = PynapliColors.TextSecondary,
    dismissible: Boolean = true,
    scrollable: Boolean = true,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentDismissible by rememberUpdatedState(dismissible)
    Dialog(
        // Constant properties (the stock AlertDialog's): the busy gate lives here instead, so a
        // dialog going busy never rebuilds its window.
        onDismissRequest = { if (currentDismissible) currentOnDismiss() },
        properties = DialogProperties(),
    ) {
        Surface(
            shape = PynapliShape.DialogShape,
            color = PynapliColors.SurfaceRaised,
            contentColor = PynapliColors.TextPrimary,
            border = BorderStroke(PynapliDialogTokens.BorderWidth, PynapliColors.Border),
            modifier =
                modifier
                    // Esc from anything focused inside the card (a field, a focused action) is answered
                    // here, behind the same busy gate, and consumed so it can't also arrive as "back".
                    // With nothing focused, the Dialog's own back handling answers Esc.
                    .onKeyEvent { event ->
                        if (event.key != Key.Escape) return@onKeyEvent false
                        if (event.type == KeyEventType.KeyDown && currentDismissible) currentOnDismiss()
                        true
                    }.widthIn(min = PynapliDialogTokens.MinWidth, max = PynapliDialogTokens.MaxWidth),
        ) {
            Column(modifier = Modifier.padding(PynapliDialogTokens.Padding)) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier =
                            Modifier
                                .size(PynapliDialogTokens.IconSize)
                                .align(Alignment.CenterHorizontally),
                    )
                    Spacer(modifier = Modifier.height(PynapliDialogTokens.IconGap))
                }
                if (title != null) {
                    Text(
                        text = title,
                        color = PynapliColors.TextPrimary,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                if (body != null || content != null) {
                    if (title != null || icon != null) Spacer(modifier = Modifier.height(PynapliDialogTokens.TitleGap))
                    Column(
                        modifier =
                            Modifier
                                .weight(1f, fill = false)
                                .fillMaxWidth()
                                .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(PynapliDialogTokens.ContentGap),
                    ) {
                        CompositionLocalProvider(
                            LocalContentColor provides PynapliColors.TextSecondary,
                            LocalTextStyle provides MaterialTheme.typography.bodyMedium,
                            // The card is SurfaceRaised, so a field here is an inset well, not a box that vanishes.
                            LocalPynapliTextFieldFill provides PynapliColors.Black,
                        ) {
                            if (body != null) {
                                Text(
                                    text = body,
                                    color = PynapliColors.TextSecondary,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            content?.invoke(this)
                        }
                    }
                }
                if (actions != null) {
                    Spacer(modifier = Modifier.height(PynapliDialogTokens.ActionsGap))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(PynapliDialogTokens.ActionSpacing),
                        content = actions,
                    )
                }
            }
        }
    }
}
