package com.pynapli.app.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp

/**
 * The button styles. Keep **at most one [Primary] per surface**: gold is a highlight, not the
 * palette (composeApp/CLAUDE.md). Everything else on the surface is [Secondary], [Text] or
 * [Dismissive].
 * - [Primary]: the one main action. Honey gold fill, dark label.
 * - [Secondary]: a real alternative ("Decline", "Check out"). Outlined, light label.
 * - [Text]: a low-emphasis inline action ("Send a new code"). No container, light label.
 * - [Dismissive]: Cancel / Not now / Back. Like [Text] but in the secondary text colour.
 * - [Destructive]: irreversible actions (Block, Delete). Danger fill, dark label (6.1:1).
 */
enum class PynapliButtonStyle { Primary, Secondary, Text, Dismissive, Destructive }

/**
 * [Large] (48dp) is a full-width or stand-alone call to action; [Compact] (36dp) sits inline in a
 * row or a floating card (a dialog stacks Large, full-width actions). Both reserve the 48dp touch target.
 */
enum class PynapliButtonSize { Large, Compact }

/** Accessibility state read out while [PynapliButton] is loading. */
internal const val PYNAPLI_BUTTON_LOADING_STATE = "Loading"

/**
 * The app's one button (docs/DESIGN_SPEC.md "Buttons"). Pill-shaped, label in
 * `typography.labelLarge` (Manrope), colours from [PynapliColors], sizes from
 * [PynapliButtonTokens]. For filter/toggle chips use [PynapliPill].
 *
 * - [enabled] false draws the disabled colours and ignores clicks.
 * - [isLoading] swaps the label for a 20dp spinner in place: the button keeps its width and height
 *   (the label stays laid out, just invisible), ignores clicks, keeps its active colours (the action
 *   is running, not unavailable) and tells screen readers "Loading".
 * - [leadingIcon] draws an 18dp icon before the label in the label colour.
 *
 * Always reserves the 48dp minimum touch target, even at the 36dp [PynapliButtonSize.Compact] height.
 * A [PynapliButtonStyle.Primary] press gives a light haptic tick (`PynapliHaptics.press`, UI-6).
 */
@Composable
fun PynapliButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PynapliButtonStyle = PynapliButtonStyle.Primary,
    size: PynapliButtonSize = PynapliButtonSize.Large,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val colors = pynapliButtonColors(style, active = enabled || isLoading)
    val clickable = enabled && !isLoading
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val stateLayerAlpha =
        when {
            !clickable -> 0f
            pressed -> PynapliButtonTokens.PRESSED_STATE_LAYER_ALPHA
            focused -> PynapliButtonTokens.FOCUS_STATE_LAYER_ALPHA
            hovered -> PynapliButtonTokens.HOVER_STATE_LAYER_ALPHA
            else -> 0f
        }
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberPynapliHaptics()
    val loadingProgress by animateFloatAsState(
        targetValue = if (isLoading) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else PynapliMotion.standardTween(durationMillis = PynapliMotion.FAST),
        label = "pynapliButtonLoading",
    )
    val textOnly = style == PynapliButtonStyle.Text || style == PynapliButtonStyle.Dismissive

    Box(
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .heightIn(min = size.height())
                .clip(PynapliShape.PillShape)
                .background(colors.container)
                .then(
                    if (colors.border != Color.Transparent) {
                        Modifier.border(PynapliButtonTokens.BorderWidth, colors.border, PynapliShape.PillShape)
                    } else {
                        Modifier
                    },
                ).background(colors.content.copy(alpha = stateLayerAlpha))
                .handCursor(enabled = clickable)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null, // the state layer above is the press/hover/focus feedback
                    enabled = clickable,
                    role = Role.Button,
                    onClick = {
                        // UI-6: a light tick on the one main action; silent on the web and desktop.
                        if (style == PynapliButtonStyle.Primary) haptics.press()
                        onClick()
                    },
                ).semantics { if (isLoading) stateDescription = PYNAPLI_BUTTON_LOADING_STATE }
                .padding(
                    horizontal = if (textOnly) PynapliButtonTokens.TextHorizontalPadding else size.horizontalPadding(),
                    vertical = PynapliButtonTokens.VerticalPadding,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.graphicsLayer { alpha = 1f - loadingProgress },
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = colors.content,
                    modifier = Modifier.size(PynapliButtonTokens.IconSize),
                )
                Spacer(modifier = Modifier.width(PynapliButtonTokens.IconGap))
            }
            Text(
                text = text,
                color = colors.content,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
        if (isLoading || loadingProgress > 0f) {
            CircularProgressIndicator(
                color = colors.content,
                strokeWidth = PynapliButtonTokens.SpinnerStrokeWidth,
                modifier =
                    Modifier
                        .size(PynapliButtonTokens.SpinnerSize)
                        .graphicsLayer { alpha = loadingProgress }
                        .clearAndSetSemantics {},
            )
        }
    }
}

private fun PynapliButtonSize.height(): Dp =
    when (this) {
        PynapliButtonSize.Large -> PynapliButtonTokens.LargeHeight
        PynapliButtonSize.Compact -> PynapliButtonTokens.CompactHeight
    }

private fun PynapliButtonSize.horizontalPadding(): Dp =
    when (this) {
        PynapliButtonSize.Large -> PynapliButtonTokens.LargeHorizontalPadding
        PynapliButtonSize.Compact -> PynapliButtonTokens.CompactHorizontalPadding
    }

@Immutable
private data class PynapliButtonColors(
    val container: Color,
    val content: Color,
    val border: Color,
)

/**
 * Every colour is a [PynapliColors] token. Disabled swaps tokens rather than fading the button: a
 * filled button goes to the pressed surface with tertiary text (4.51:1), an outlined one keeps a
 * hairline [PynapliColors.Border], a text button goes tertiary.
 */
private fun pynapliButtonColors(
    style: PynapliButtonStyle,
    active: Boolean,
): PynapliButtonColors =
    if (active) {
        when (style) {
            PynapliButtonStyle.Primary -> PynapliButtonColors(PynapliColors.Accent, PynapliColors.TextInverse, Color.Transparent)
            PynapliButtonStyle.Secondary -> PynapliButtonColors(Color.Transparent, PynapliColors.TextPrimary, PynapliColors.Outline)
            PynapliButtonStyle.Text -> PynapliButtonColors(Color.Transparent, PynapliColors.TextPrimary, Color.Transparent)
            PynapliButtonStyle.Dismissive -> PynapliButtonColors(Color.Transparent, PynapliColors.TextSecondary, Color.Transparent)
            PynapliButtonStyle.Destructive -> PynapliButtonColors(PynapliColors.Danger, PynapliColors.TextInverse, Color.Transparent)
        }
    } else {
        when (style) {
            PynapliButtonStyle.Primary, PynapliButtonStyle.Destructive ->
                PynapliButtonColors(PynapliColors.SurfacePressed, PynapliColors.TextTertiary, Color.Transparent)
            PynapliButtonStyle.Secondary -> PynapliButtonColors(Color.Transparent, PynapliColors.TextTertiary, PynapliColors.Border)
            PynapliButtonStyle.Text, PynapliButtonStyle.Dismissive ->
                PynapliButtonColors(Color.Transparent, PynapliColors.TextTertiary, Color.Transparent)
        }
    }
