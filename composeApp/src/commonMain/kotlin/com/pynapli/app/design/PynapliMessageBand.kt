package com.pynapli.app.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/**
 * An inline result band (slice UI-4, docs/DESIGN_SPEC.md "Message band"), promoted from the Profile
 * hub's `ProfileHubMessageBand`: a full-width [PynapliShape.CardShape] band under the thing that
 * produced it, [PynapliColors.DangerContainer] with a [PynapliColors.Danger] border when [isError],
 * [PynapliColors.SuccessContainer] with [PynapliColors.SuccessBorder] otherwise, `bodyMedium`
 * [PynapliColors.TextPrimary] text. A tap anywhere on it calls [onDismiss] (some callers pass a no-op).
 *
 * Use it for a result that must stay until read (a failed save, an error to act on); a passing
 * confirmation that can leave on its own is a [PynapliToastBus] toast instead.
 */
@Composable
fun PynapliMessageBand(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(if (isError) PynapliColors.DangerContainer else PynapliColors.SuccessContainer)
                .border(
                    width = 1.dp,
                    color = if (isError) PynapliColors.Danger else PynapliColors.SuccessBorder,
                    shape = PynapliShape.CardShape,
                ).handCursor()
                .clickable(onClick = onDismiss)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}
