package com.pynapli.app.design

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Check

/*
 * The app's switch, checkbox and sliders (slice UI-6, docs/DESIGN_SPEC.md "Controls"). Every colour is
 * a PynapliColors token, every size a PynapliControlTokens value. The unchecked switch and checkbox
 * edge is Outline (3.2-3.5:1 on Black, Surface and SurfaceRaised, WCAG 1.4.11); checked controls are
 * Accent (9.5:1+). Disabled states swap tokens rather than fading, like PynapliButton.
 *
 * Toggle chips are PynapliPill with a `selectionRole` (design/PynapliPrimitives.kt).
 */

/**
 * The app's switch. With [onCheckedChange] it is its own control: a 48dp touch target, the hand
 * cursor, `Role.Switch` toggle semantics (on/off for screen readers and uiautomator's `checked`) and
 * a light haptic tick. With `null` it only draws, for a row that is itself `toggleable(role =
 * Role.Switch)` (pass the row's [interactionSource] to share its hover/press halo).
 *
 * Unchecked: a [PynapliColors.TextTertiary] thumb on a [PynapliColors.SurfacePressed] track (4.51:1)
 * edged in [PynapliColors.Outline]. Checked: a [PynapliColors.TextInverse] thumb on an
 * [PynapliColors.Accent] track (10.9:1). The thumb slides and grows; under reduced motion it jumps.
 */
@Composable
fun PynapliSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val haptics = rememberPynapliHaptics()
    val colors = pynapliSwitchColors(checked = checked, enabled = enabled)
    val reducedMotion = rememberReducedMotion()
    val motion: AnimationSpec<Dp> =
        if (reducedMotion) snap() else PynapliMotion.standardTween(durationMillis = PynapliMotion.FAST)
    val trackHeight = PynapliControlTokens.SwitchTrackHeight
    val thumbDiameter by animateDpAsState(
        targetValue = if (checked) PynapliControlTokens.SwitchThumbOnSize else PynapliControlTokens.SwitchThumbOffSize,
        animationSpec = motion,
        label = "pynapliSwitchThumbSize",
    )
    val thumbCenter by animateDpAsState(
        targetValue = if (checked) PynapliControlTokens.SwitchTrackWidth - trackHeight / 2 else trackHeight / 2,
        animationSpec = motion,
        label = "pynapliSwitchThumbCenter",
    )
    val stateLayerAlpha = controlStateLayerAlpha(source, active = enabled)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val toggle =
        if (onCheckedChange != null) {
            Modifier
                .minimumInteractiveComponentSize()
                .handCursor(enabled = enabled)
                .toggleable(
                    value = checked,
                    interactionSource = source,
                    indication = null, // the halo below is the hover/focus/press feedback
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = { on ->
                        haptics.toggle(on)
                        onCheckedChange(on)
                    },
                )
        } else {
            Modifier
        }
    Box(modifier = modifier.then(toggle), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(width = PynapliControlTokens.SwitchTrackWidth, height = trackHeight)) {
            val radius = size.height / 2
            val centerX = if (rtl) size.width - thumbCenter.toPx() else thumbCenter.toPx()
            val center = Offset(centerX, radius)
            drawRoundRect(color = colors.track, cornerRadius = CornerRadius(radius))
            if (colors.border != Color.Transparent) {
                val borderWidth = PynapliControlTokens.SwitchBorderWidth.toPx()
                drawRoundRect(
                    color = colors.border,
                    topLeft = Offset(borderWidth / 2, borderWidth / 2),
                    size = Size(size.width - borderWidth, size.height - borderWidth),
                    cornerRadius = CornerRadius(radius - borderWidth / 2),
                    style = Stroke(width = borderWidth),
                )
            }
            if (stateLayerAlpha > 0f) {
                drawCircle(
                    color = colors.stateLayer.copy(alpha = stateLayerAlpha),
                    radius = PynapliControlTokens.StateLayerSize.toPx() / 2,
                    center = center,
                )
            }
            drawCircle(color = colors.thumb, radius = thumbDiameter.toPx() / 2, center = center)
        }
    }
}

/**
 * The app's checkbox: an 18dp [PynapliShape.SmallShape] box. Unchecked it is an [PynapliColors.Outline]
 * edge; checked an [PynapliColors.Accent] fill with a [PynapliColors.TextInverse] check. With
 * [onCheckedChange] it is its own `Role.Checkbox` toggle (48dp target, hand cursor, haptic tick); with
 * `null` it only draws. For a box with a text label use [PynapliCheckboxRow], which makes the label
 * part of the target and of the accessible name.
 */
@Composable
fun PynapliCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val haptics = rememberPynapliHaptics()
    val colors = pynapliCheckboxColors(checked = checked, enabled = enabled)
    val stateLayerAlpha = controlStateLayerAlpha(source, active = enabled)
    val toggle =
        if (onCheckedChange != null) {
            Modifier
                .minimumInteractiveComponentSize()
                .handCursor(enabled = enabled)
                .toggleable(
                    value = checked,
                    interactionSource = source,
                    indication = null,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { on ->
                        haptics.toggle(on)
                        onCheckedChange(on)
                    },
                )
        } else {
            Modifier
        }
    Box(modifier = modifier.then(toggle), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier
                    .size(PynapliControlTokens.CheckboxSize)
                    .drawBehind {
                        if (stateLayerAlpha > 0f) {
                            drawCircle(
                                color = colors.stateLayer.copy(alpha = stateLayerAlpha),
                                radius = PynapliControlTokens.StateLayerSize.toPx() / 2,
                            )
                        }
                    }.clip(PynapliShape.SmallShape)
                    .background(colors.fill)
                    .border(PynapliControlTokens.CheckboxBorderWidth, colors.border, PynapliShape.SmallShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = colors.check,
                    modifier = Modifier.size(PynapliControlTokens.CheckboxSize),
                )
            }
        }
    }
}

/**
 * A [PynapliCheckbox] with its [label]: the whole row is one `Role.Checkbox` toggle (at least 48dp
 * tall, hand cursor, haptic tick), so a tap on the words ticks the box and a screen reader hears
 * "label, checkbox, checked". The caller's [modifier] (and its testTag) lands on that toggle node.
 */
@Composable
fun PynapliCheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val haptics = rememberPynapliHaptics()
    Row(
        modifier =
            modifier
                .heightIn(min = PynapliLayout.MinTouchTarget)
                .clip(PynapliShape.CardShape)
                .handCursor(enabled = enabled)
                .toggleable(
                    value = checked,
                    interactionSource = source,
                    indication = null, // the checkbox halo is the feedback
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { on ->
                        haptics.toggle(on)
                        onCheckedChange(on)
                    },
                ).padding(end = PynapliControlTokens.CheckboxLabelEndPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(PynapliLayout.MinTouchTarget), contentAlignment = Alignment.Center) {
            PynapliCheckbox(checked = checked, onCheckedChange = null, enabled = enabled, interactionSource = source)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) PynapliColors.TextPrimary else PynapliColors.TextTertiary,
        )
    }
}

/**
 * The app's slider: the Material slider's input, step snapping, keyboard and range semantics, drawn as
 * a 4dp track ([PynapliColors.ControlTrack] inactive, [PynapliColors.Accent] active, no tick dots) and
 * a round 20dp Accent thumb with a hover/focus/drag halo. [steps] counts the stops between the ends,
 * as in Material.
 *
 * [title] and [valueLabel] form the row above the track (title at the start, the value at the end; the
 * value alone sits at the start). [valueLabel] is also the slider's screen-reader state, so TalkBack
 * reads "Within 25 km" rather than a percentage. [modifier] applies to the whole column.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PynapliSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    title: String? = null,
    valueLabel: String? = null,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Column(modifier = modifier) {
        PynapliSliderTitleRow(title = title, valueLabel = valueLabel, enabled = enabled)
        Slider(
            value = value,
            onValueChange = onValueChange,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .handCursor(enabled = enabled)
                    .then(if (valueLabel != null) Modifier.semantics { stateDescription = valueLabel } else Modifier),
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            interactionSource = interactionSource,
            steps = steps,
            thumb = { PynapliSliderThumb(interactionSource = interactionSource, enabled = enabled) },
            track = { state ->
                PynapliSliderTrack(
                    startFraction = 0f,
                    endFraction = fractionOf(state.value, state.valueRange),
                    enabled = enabled,
                )
            },
            valueRange = valueRange,
        )
    }
}

/**
 * Two-thumb [PynapliSlider] (an age range). The track between the thumbs is Accent. Each thumb keeps
 * Material's own range semantics; [valueLabel] is the visible value above the track.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PynapliRangeSlider(
    value: ClosedFloatingPointRange<Float>,
    onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    title: String? = null,
    valueLabel: String? = null,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val startInteractionSource = remember { MutableInteractionSource() }
    val endInteractionSource = remember { MutableInteractionSource() }
    Column(modifier = modifier) {
        PynapliSliderTitleRow(title = title, valueLabel = valueLabel, enabled = enabled)
        RangeSlider(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().handCursor(enabled = enabled),
            enabled = enabled,
            valueRange = valueRange,
            onValueChangeFinished = onValueChangeFinished,
            startInteractionSource = startInteractionSource,
            endInteractionSource = endInteractionSource,
            startThumb = { PynapliSliderThumb(interactionSource = startInteractionSource, enabled = enabled) },
            endThumb = { PynapliSliderThumb(interactionSource = endInteractionSource, enabled = enabled) },
            track = { state ->
                PynapliSliderTrack(
                    startFraction = fractionOf(state.activeRangeStart, state.valueRange),
                    endFraction = fractionOf(state.activeRangeEnd, state.valueRange),
                    enabled = enabled,
                )
            },
            steps = steps,
        )
    }
}

@Composable
private fun PynapliSliderTitleRow(
    title: String?,
    valueLabel: String?,
    enabled: Boolean,
) {
    if (title == null && valueLabel == null) return
    val valueColor = if (enabled) PynapliColors.TextSecondary else PynapliColors.TextTertiary
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) PynapliColors.TextPrimary else PynapliColors.TextTertiary,
                modifier = Modifier.weight(1f),
            )
        }
        if (valueLabel != null) {
            Text(text = valueLabel, style = MaterialTheme.typography.bodyMedium, color = valueColor)
        }
    }
}

@Composable
private fun PynapliSliderThumb(
    interactionSource: MutableInteractionSource,
    enabled: Boolean,
) {
    val stateLayerAlpha = controlStateLayerAlpha(interactionSource, active = enabled)
    val thumbColor = if (enabled) PynapliColors.Accent else PynapliColors.TextTertiary
    Spacer(
        modifier =
            Modifier
                .size(PynapliControlTokens.SliderThumbSize)
                .hoverable(interactionSource = interactionSource, enabled = enabled)
                .drawBehind {
                    if (stateLayerAlpha > 0f) {
                        drawCircle(
                            color = PynapliColors.Accent.copy(alpha = stateLayerAlpha),
                            radius = PynapliControlTokens.StateLayerSize.toPx() / 2,
                        )
                    }
                    drawCircle(color = thumbColor)
                },
    )
}

@Composable
private fun PynapliSliderTrack(
    startFraction: Float,
    endFraction: Float,
    enabled: Boolean,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val inactive = if (enabled) PynapliColors.ControlTrack else PynapliColors.Border
    val active = if (enabled) PynapliColors.Accent else PynapliColors.Outline
    Canvas(modifier = Modifier.fillMaxWidth().height(PynapliControlTokens.SliderTrackHeight)) {
        val y = size.height / 2
        val startX = size.width * (if (rtl) 1f - startFraction else startFraction)
        val endX = size.width * (if (rtl) 1f - endFraction else endFraction)
        drawLine(
            color = inactive,
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = size.height,
            cap = StrokeCap.Round,
        )
        if (endFraction > startFraction) {
            drawLine(
                color = active,
                start = Offset(startX, y),
                end = Offset(endX, y),
                strokeWidth = size.height,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Where [value] sits in [range], 0..1. */
internal fun fractionOf(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
): Float {
    val span = range.endInclusive - range.start
    return if (span <= 0f) 0f else ((value - range.start) / span).coerceIn(0f, 1f)
}

/** The hover/focus/press(drag) halo strength for a control, 0 when inactive or idle. */
@Composable
private fun controlStateLayerAlpha(
    interactionSource: InteractionSource,
    active: Boolean,
): Float {
    val pressed by interactionSource.collectIsPressedAsState()
    val dragged by interactionSource.collectIsDraggedAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    return when {
        !active -> 0f
        pressed || dragged -> PynapliControlTokens.PRESSED_STATE_LAYER_ALPHA
        focused -> PynapliControlTokens.FOCUS_STATE_LAYER_ALPHA
        hovered -> PynapliControlTokens.HOVER_STATE_LAYER_ALPHA
        else -> 0f
    }
}

@Immutable
internal data class PynapliSwitchColors(
    val track: Color,
    val border: Color,
    val thumb: Color,
    val stateLayer: Color,
)

/**
 * Measured in docs/DESIGN_SPEC.md "Controls". Disabled controls are exempt from WCAG 1.4.11, so they
 * drop to quiet tokens (a hairline Border edge, ControlTrack fills) instead of a faded alpha.
 */
internal fun pynapliSwitchColors(
    checked: Boolean,
    enabled: Boolean,
): PynapliSwitchColors =
    when {
        enabled && checked ->
            PynapliSwitchColors(
                track = PynapliColors.Accent,
                border = Color.Transparent,
                thumb = PynapliColors.TextInverse,
                stateLayer = PynapliColors.Accent,
            )
        enabled ->
            PynapliSwitchColors(
                track = PynapliColors.SurfacePressed,
                border = PynapliColors.Outline,
                thumb = PynapliColors.TextTertiary,
                stateLayer = PynapliColors.TextPrimary,
            )
        checked ->
            PynapliSwitchColors(
                track = PynapliColors.ControlTrack,
                border = Color.Transparent,
                thumb = PynapliColors.TextTertiary,
                stateLayer = Color.Transparent,
            )
        else ->
            PynapliSwitchColors(
                track = PynapliColors.SurfacePressed,
                border = PynapliColors.Border,
                thumb = PynapliColors.ControlTrack,
                stateLayer = Color.Transparent,
            )
    }

@Immutable
internal data class PynapliCheckboxColors(
    val fill: Color,
    val border: Color,
    val check: Color,
    val stateLayer: Color,
)

internal fun pynapliCheckboxColors(
    checked: Boolean,
    enabled: Boolean,
): PynapliCheckboxColors =
    when {
        enabled && checked ->
            PynapliCheckboxColors(
                fill = PynapliColors.Accent,
                border = PynapliColors.Accent,
                check = PynapliColors.TextInverse,
                stateLayer = PynapliColors.Accent,
            )
        enabled ->
            PynapliCheckboxColors(
                fill = Color.Transparent,
                border = PynapliColors.Outline,
                check = Color.Transparent,
                stateLayer = PynapliColors.TextPrimary,
            )
        checked ->
            PynapliCheckboxColors(
                fill = PynapliColors.ControlTrack,
                border = PynapliColors.ControlTrack,
                check = PynapliColors.TextTertiary,
                stateLayer = Color.Transparent,
            )
        else ->
            PynapliCheckboxColors(
                fill = Color.Transparent,
                border = PynapliColors.Border,
                check = Color.Transparent,
                stateLayer = Color.Transparent,
            )
    }
