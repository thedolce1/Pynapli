package com.pynapli.app.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

/**
 * The app's one popup menu (slice UI-4, docs/DESIGN_SPEC.md "Menus"): a Material [DropdownMenu]
 * styled from tokens, a flat [PynapliColors.SurfaceRaised] card with [PynapliShape.CardShape]
 * corners and a 1dp [PynapliColors.BorderSoft] border, no tonal tint. Fill it with
 * [PynapliMenuItem]s. Anchoring, keyboard focus, dismiss on outside tap / back / Esc and the
 * accessibility of the Material menu are unchanged; only its look is Pynapli's.
 *
 * How the menu opens is the caller's: a tap on an overflow button, a long-press, a secondary
 * (right) click on web and desktop, or an accessibility custom action all just set [expanded].
 */
@Composable
fun PynapliMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.widthIn(min = PynapliMenuTokens.MinWidth),
        offset = offset,
        shape = PynapliShape.CardShape,
        containerColor = PynapliColors.SurfaceRaised,
        tonalElevation = 0.dp,
        shadowElevation = PynapliMenuTokens.ShadowElevation,
        border = BorderStroke(PynapliMenuTokens.BorderWidth, PynapliColors.BorderSoft),
        content = content,
    )
}

/**
 * One row of a [PynapliMenu]: label in `bodyMedium` [PynapliColors.TextPrimary], an optional 20dp
 * [leadingIcon] in [PynapliColors.TextSecondary]. [destructive] items (Delete, Block) draw label and
 * icon in [PynapliColors.Danger] (5.3:1 on SurfaceRaised); keep it for the irreversible ones so the
 * red still means something. Disabled items go [PynapliColors.TextTertiary]. Carries the hand
 * cursor itself; [modifier] (a caller's `testTag`) goes on the item, which holds the click and
 * enabled semantics.
 */
@Composable
fun PynapliMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val contentColor = if (destructive) PynapliColors.Danger else PynapliColors.TextPrimary
    val iconColor = if (destructive) PynapliColors.Danger else PynapliColors.TextSecondary
    DropdownMenuItem(
        text = { Text(text = text, style = MaterialTheme.typography.bodyMedium) },
        onClick = onClick,
        modifier = modifier.handCursor(enabled = enabled),
        leadingIcon =
            leadingIcon?.let { icon ->
                @Composable { Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(PynapliMenuTokens.IconSize)) }
            },
        enabled = enabled,
        colors =
            MenuDefaults.itemColors(
                textColor = contentColor,
                leadingIconColor = iconColor,
                disabledTextColor = PynapliColors.TextTertiary,
                disabledLeadingIconColor = PynapliColors.TextTertiary,
            ),
    )
}
