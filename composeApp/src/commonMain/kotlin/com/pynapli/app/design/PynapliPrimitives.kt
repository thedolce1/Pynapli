package com.pynapli.app.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Verified

/*
 * Small, token-driven primitives shared across Pynapli screens. These mirror the handoff
 * prototype's `primitives.jsx` and exist so feature screens stop hardcoding visual values
 * (per docs/DESIGN_SPEC.md: "Components consume tokens. Feature screens should not hardcode").
 */

/**
 * Online presence dot: semantic green with a ring (default the app background) so it reads on photos.
 * The dot is purely visual, so pass [contentDescription] (e.g. "Online") when the dot is the only
 * thing conveying presence inside a merged card, so a screen reader announces it.
 */
@Composable
fun OnlineDot(
    modifier: Modifier = Modifier,
    size: Dp = GridTileTokens.OnlineDotSize,
    ringColor: Color = PynapliColors.Black,
    contentDescription: String? = null,
) {
    Box(
        modifier =
            modifier
                .size(size)
                .clip(CircleShape)
                .background(PynapliSemantic.Online)
                .border(1.dp, ringColor, CircleShape)
                .then(
                    if (contentDescription != null) {
                        Modifier.semantics { this.contentDescription = contentDescription }
                    } else {
                        Modifier
                    },
                ),
    )
}

/** Verified check badge, tinted with the semantic verified color. */
@Composable
fun VerifiedBadge(
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    tint: Color = PynapliSemantic.Verified,
    contentDescription: String? = "Verified",
) {
    Icon(
        imageVector = Icons.Filled.Verified,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size),
    )
}

/**
 * Restrained pill / tag chip. Active state tints border + a faint fill + label with [accent];
 * inactive uses the neutral border and secondary text. Optional [leading] slot (e.g. an icon).
 *
 * When [onClick] is supplied the pill is a control, so it reserves the
 * [PynapliLayout.MinTouchTarget] 48dp interactive size — the pill's own padding only makes it ~32dp
 * tall, which is below the minimum and leaves adjacent filter chips ambiguous to tap. The
 * reservation is gated on [onClick] on purpose: a decorative tag chip (the profile peek's
 * "Together"/"Woman"/tag rows) is a label, not a target, and forcing 48dp on it would blow the
 * dense FlowRow rhythm apart for no accessibility gain. Same idiom as
 * [PynapliHeaderActionButton] — compact visual, full-size target.
 *
 * Toggle chips (UI-6) pass a [selectionRole]: `Role.Checkbox` for a multi-select chip, `Role.RadioButton`
 * for one-of-a-set (put `Modifier.selectableGroup()` on the row). The pill is then `selectable`, so
 * screen readers and uiautomator see its selected state, and a toggle gives a light haptic tick
 * ([hapticFeedback], default on for toggles; the long Grid/Swipe filter sheets turn it off). Without a
 * role the pill is a plain action (Upgrade, Filters, Turn off) with no selected semantics and no tick.
 * [enabled] false draws the hairline [PynapliColors.Border] edge with a [PynapliColors.TextTertiary]
 * label (5.1:1 on bg) and ignores taps (the Swipe dealbreaker Lock before its filter is set).
 */
@Composable
fun PynapliPill(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    accent: Color = PynapliColors.Accent,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    selectionRole: Role? = null,
    hapticFeedback: Boolean = selectionRole != null,
) {
    val active = selected && enabled
    val borderColor = if (active) accent else PynapliColors.Border
    val labelColor =
        when {
            !enabled -> PynapliColors.TextTertiary
            selected -> accent
            else -> PynapliColors.TextSecondary
        }
    val fill = if (active) accent.copy(alpha = 0.08f) else Color.Transparent
    val haptics = rememberPynapliHaptics()
    val interaction =
        if (onClick == null) {
            Modifier
        } else {
            val click = {
                if (hapticFeedback) {
                    when (selectionRole) {
                        null -> haptics.press()
                        // Re-tapping the chosen one-of chip changes nothing, so it stays silent.
                        Role.RadioButton -> {
                            if (!selected) haptics.toggle(true)
                        }
                        else -> haptics.toggle(!selected)
                    }
                }
                onClick()
            }
            if (selectionRole != null) {
                Modifier
                    .handCursor(enabled = enabled)
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = selectionRole,
                        onClick = click,
                    )
            } else {
                Modifier.handCursor(enabled = enabled).clickable(enabled = enabled, onClick = click)
            }
        }
    Row(
        modifier =
            modifier
                .then(if (onClick != null) Modifier.minimumInteractiveComponentSize().wideChipHeight() else Modifier)
                .clip(PynapliShape.PillShape)
                .background(fill)
                .border(1.dp, borderColor, PynapliShape.PillShape)
                .then(interaction)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        leading?.invoke()
        // A pill is one word or two; wrapping split "Events" into "Even/ts" in a narrow row at large
        // text sizes. Rows of pills scroll instead.
        Text(
            text = text,
            color = labelColor,
            // labelMedium's size and weight on the inherited line box: the pill's height is UI-7's to
            // change, not the type swap's (labelMedium's own 15sp line would shrink every chip ~7dp).
            fontSize = MaterialTheme.typography.labelMedium.fontSize,
            fontWeight = MaterialTheme.typography.labelMedium.fontWeight,
            maxLines = 1,
            softWrap = false,
        )
        trailing?.invoke()
    }
}

/** Bottom-up scrim so light text stays legible over a photo. Fill the photo box with this. */
@Composable
fun PhotoBottomScrim(
    modifier: Modifier = Modifier,
    heightFraction: Float = 0.55f,
    scrim: Color = PynapliColors.PhotoGradientBottom,
) {
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops =
                            arrayOf(
                                0f to Color.Transparent,
                                (1f - heightFraction) to Color.Transparent,
                                1f to scrim,
                            ),
                    ),
                ),
    )
}
