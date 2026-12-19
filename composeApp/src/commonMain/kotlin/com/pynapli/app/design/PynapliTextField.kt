package com.pynapli.app.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Error

/**
 * The fill a [PynapliTextField] draws when it sits on a surface. The default, [PynapliColors.SurfaceRaised],
 * reads as a filled field on the app background, sheets and Surface cards. [PynapliDialog] provides
 * [PynapliColors.Black] instead: its card is already SurfaceRaised, so a field there is an inset well
 * rather than a box that vanishes into the card.
 */
internal val LocalPynapliTextFieldFill = staticCompositionLocalOf { PynapliColors.SurfaceRaised }

/** Read to screen readers when a field is in error but carries no message of its own. */
internal const val PYNAPLI_TEXT_FIELD_DEFAULT_ERROR = "Invalid input"

/**
 * The app's one text input (slice UI-5, docs/DESIGN_SPEC.md "Text fields"). Feature code never calls
 * Material `OutlinedTextField` / `TextField`: their floating label, 4dp corners and baseline colours are
 * what SYS-9 / PROF-12 found.
 *
 * Top to bottom: the [label] (`labelMedium`, [PynapliColors.TextSecondary]) **above** the field; a filled
 * [PynapliShape.CardShape] box at least 48dp tall with a 1dp border ([PynapliColors.Outline] idle, 3.2-3.5:1,
 * [PynapliColors.TextTertiary] hovered, [PynapliColors.Accent] focused, [PynapliColors.Danger] in error);
 * then one supporting row with the [supportingText] (or the error, with an error icon so it is never
 * colour alone) and the [counter] right-aligned, both `bodySmall`. Text is `bodyLarge`
 * [PynapliColors.TextPrimary], the [placeholder] [PynapliColors.TextTertiary], the cursor and the
 * selection handles [PynapliColors.Accent].
 *
 * Built on the `value: String` [BasicTextField], the same input path the stock fields used, so IME,
 * hardware Enter, paste, autofill and the Wasm text input behave exactly as before. The label, box and
 * supporting row are all drawn in its decoration box, so the whole component is **one** text-field node:
 * - [modifier] lands on that node, as it did on `OutlinedTextField`: `weight`, `fillMaxWidth`,
 *   `focusRequester`, `testTag`, key handlers and the autofill `contentType` semantics
 *   (`Modifier.autofillContentType`) all keep working unchanged;
 * - the label, supporting text and counter merge into it, so the label is the field's accessible name
 *   (and the text QA scripts find it by), and a tap on the label focuses the field;
 * - [isError] sets the `error()` semantics, read with [errorText] (or the supporting text).
 *
 * [errorText] puts the field in error and shows that message in place of [supportingText]; [isError]
 * alone (a counter over its limit, a server error shown elsewhere) turns the border and counter red and
 * shows [supportingText] as the error. [focusRequester] is a convenience for `Modifier.focusRequester`.
 * [enabled] false dims label, text and border to the tertiary tokens and ignores input; [readOnly] keeps
 * the normal look and focus but ignores edits. For passwords use [PynapliPasswordTextField].
 */
@Composable
fun PynapliTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    errorText: String? = null,
    isError: Boolean = errorText != null,
    counter: String? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    focusRequester: FocusRequester? = null,
    interactionSource: MutableInteractionSource? = null,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val fill = LocalPynapliTextFieldFill.current
    val colors = pynapliTextFieldColors(enabled = enabled, isError = isError, focused = focused, hovered = hovered)
    val supporting = if (isError) errorText ?: supportingText else supportingText
    val errorDescription = errorText ?: supportingText ?: PYNAPLI_TEXT_FIELD_DEFAULT_ERROR
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.text)
    val horizontalPadding = PynapliTextFieldTokens.HorizontalPadding
    val iconGap = PynapliTextFieldTokens.IconGap
    val selectionColors =
        remember {
            TextSelectionColors(
                handleColor = PynapliColors.Accent,
                backgroundColor = PynapliColors.Accent.copy(alpha = PynapliTextFieldTokens.SELECTION_ALPHA),
            )
        }

    CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier =
                modifier
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                    .semantics { if (isError) error(errorDescription) }
                    .defaultMinSize(minWidth = PynapliTextFieldTokens.MinWidth),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            visualTransformation = visualTransformation,
            interactionSource = source,
            cursorBrush = SolidColor(PynapliColors.Accent),
            decorationBox = { innerTextField ->
                Column {
                    if (label != null) {
                        Text(
                            text = label,
                            color = colors.label,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Spacer(modifier = Modifier.height(PynapliTextFieldTokens.LabelGap))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = PynapliTextFieldTokens.MinHeight)
                                .clip(PynapliShape.CardShape)
                                .background(fill)
                                .border(PynapliTextFieldTokens.BorderWidth, colors.border, PynapliShape.CardShape)
                                .hoverable(source, enabled = enabled),
                    ) {
                        CompositionLocalProvider(LocalContentColor provides colors.icon) {
                            if (leadingIcon != null) {
                                Box(modifier = Modifier.padding(start = PynapliTextFieldTokens.HorizontalPadding)) { leadingIcon() }
                            }
                            Box(
                                contentAlignment = Alignment.CenterStart,
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .padding(
                                            start = if (leadingIcon != null) iconGap else horizontalPadding,
                                            end = if (trailingIcon != null) iconGap else horizontalPadding,
                                            top = PynapliTextFieldTokens.VerticalPadding,
                                            bottom = PynapliTextFieldTokens.VerticalPadding,
                                        ),
                            ) {
                                if (value.isEmpty() && placeholder != null) {
                                    Text(
                                        text = placeholder,
                                        color = PynapliColors.TextTertiary,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                                    )
                                }
                                innerTextField()
                            }
                            if (trailingIcon != null) {
                                // A 48dp slot, so a bare icon or spinner sits where an IconButton's glyph does.
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier =
                                        Modifier
                                            .padding(end = PynapliTextFieldTokens.TrailingEndPadding)
                                            .sizeIn(minWidth = PynapliTextFieldTokens.MinHeight, minHeight = PynapliTextFieldTokens.MinHeight),
                                ) { trailingIcon() }
                            }
                        }
                    }
                    if (supporting != null || counter != null) {
                        Spacer(modifier = Modifier.height(PynapliTextFieldTokens.SupportingGap))
                        PynapliTextFieldSupportingRow(
                            supporting = supporting,
                            counter = counter,
                            isError = isError,
                            enabled = enabled,
                        )
                    }
                }
            },
        )
    }
}

/**
 * A [PynapliTextField] for passwords: masked with [PasswordVisualTransformation] (so the node carries
 * the password semantics), a show/hide [PynapliPasswordVisibilityToggle] ("Show password" / "Hide
 * password", hand cursor) and a password keyboard. Visibility is remembered per field, or hoisted with
 * [passwordVisible] + [onPasswordVisibleChange] when one toggle drives several fields (change password).
 */
@Composable
fun PynapliPasswordTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    errorText: String? = null,
    isError: Boolean = errorText != null,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    focusRequester: FocusRequester? = null,
    passwordVisible: Boolean? = null,
    onPasswordVisibleChange: ((Boolean) -> Unit)? = null,
) {
    var localVisible by rememberSaveable { mutableStateOf(false) }
    val visible = passwordVisible ?: localVisible
    val mask = remember { PasswordVisualTransformation() }
    PynapliTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        placeholder = placeholder,
        supportingText = supportingText,
        errorText = errorText,
        isError = isError,
        trailingIcon = {
            PynapliPasswordVisibilityToggle(visible = visible) {
                if (onPasswordVisibleChange != null) {
                    onPasswordVisibleChange(!visible)
                } else {
                    localVisible = !visible
                }
            }
        },
        enabled = enabled,
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else mask,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        focusRequester = focusRequester,
    )
}

@Composable
private fun PynapliTextFieldSupportingRow(
    supporting: String?,
    counter: String?,
    isError: Boolean,
    enabled: Boolean,
) {
    val color =
        when {
            !enabled -> PynapliColors.TextTertiary
            isError -> PynapliColors.Danger
            else -> PynapliColors.TextSecondary
        }
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth().padding(horizontal = PynapliTextFieldTokens.SupportingHorizontalPadding),
    ) {
        if (supporting != null) {
            if (isError) {
                // The icon makes the error readable without colour; screen readers get it from error().
                Icon(
                    imageVector = Icons.Filled.Error,
                    contentDescription = null,
                    tint = color,
                    modifier =
                        Modifier
                            .padding(top = PynapliTextFieldTokens.SupportingGap / 2)
                            .size(PynapliTextFieldTokens.ErrorIconSize),
                )
                Spacer(modifier = Modifier.width(PynapliTextFieldTokens.ErrorIconGap))
            }
            Text(
                text = supporting,
                color = color,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
        if (counter != null) {
            Text(
                text = counter,
                color = color,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = PynapliTextFieldTokens.CounterGap),
            )
        }
    }
}

private data class PynapliTextFieldColors(
    val border: Color,
    val label: Color,
    val text: Color,
    val icon: Color,
)

/**
 * Every colour is a [PynapliColors] token. Disabled swaps to the tertiary text and the soft border
 * rather than fading; error wins over focus so a focused field in error stays red.
 */
private fun pynapliTextFieldColors(
    enabled: Boolean,
    isError: Boolean,
    focused: Boolean,
    hovered: Boolean,
): PynapliTextFieldColors =
    if (!enabled) {
        PynapliTextFieldColors(
            border = PynapliColors.BorderSoft,
            label = PynapliColors.TextTertiary,
            text = PynapliColors.TextTertiary,
            icon = PynapliColors.TextTertiary,
        )
    } else {
        PynapliTextFieldColors(
            border =
                when {
                    isError -> PynapliColors.Danger
                    focused -> PynapliColors.Accent
                    hovered -> PynapliColors.TextTertiary
                    else -> PynapliColors.Outline
                },
            label = PynapliColors.TextSecondary,
            text = PynapliColors.TextPrimary,
            icon = PynapliColors.TextSecondary,
        )
    }
