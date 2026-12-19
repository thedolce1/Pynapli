package com.pynapli.app.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.closeOnEscape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.icons.filled.Visibility
import com.pynapli.app.design.icons.filled.VisibilityOff
import com.pynapli.app.design.pynapliIconButtonSize
import com.pynapli.app.security.LocalScreenSecurity
import com.pynapli.shared.network.dto.MessageDto

/** MC-VO: the view-once callbacks the open conversation fires; all default to no-ops. */
class ViewOnceCallbacks(
    val onPendingChange: (Boolean) -> Unit = {},
    val onOpen: (messageId: String) -> Unit = {},
    val onDismissViewer: () -> Unit = {},
)

/** MC-VO: the bubble's one line, by who is looking and whether the photo is spent (MESSAGING_SPEC "View-once photos"). */
internal fun viewOnceBubbleLabel(
    mine: Boolean,
    opened: Boolean,
): String =
    when {
        mine && opened -> "View-once photo · Opened"
        mine -> "View-once photo · Sent"
        opened -> "Opened"
        else -> "View-once photo · Tap to view"
    }

/** MC-VO: the composer helper under the "View once" chip; a browser can't block screenshots, so it says so. */
internal fun viewOnceHelperText(blocksCapture: Boolean): String =
    if (blocksCapture) {
        "Opens once for 10 seconds. Screenshots are blocked."
    } else {
        "Opens once for 10 seconds. Browsers can't block screenshots."
    }

/**
 * MC-VO: a view-once photo in the thread. A compact tile, never sized from the photo's width or height, so no
 * preview shape leaks. Only a recipient who has not opened it can tap it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ViewOnceBubble(
    message: MessageDto,
    mine: Boolean,
    onOpen: (String) -> Unit,
    // MC-6 (M30): a tappable tile takes the press itself, so it opens the message menu (Report) on a long press too.
    onLongClick: (() -> Unit)? = null,
) {
    val opened = message.viewOnceOpened
    val tappable = !mine && !opened
    val label = viewOnceBubbleLabel(mine = mine, opened = opened)
    Row(
        modifier =
            Modifier
                .width(ViewOnceBubbleWidth)
                .clip(PynapliShape.CardShape)
                .background(if (tappable) PynapliColors.SurfacePressed else PynapliColors.SurfaceRaised)
                .then(
                    if (tappable) {
                        Modifier.handCursor().combinedClickable(onLongClick = onLongClick) { onOpen(message.messageId) }
                    } else {
                        Modifier
                    },
                ).testTag(ViewOnceTestTags.bubble(message.messageId))
                .padding(horizontal = 14.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (opened) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = null,
            tint = if (tappable) PynapliColors.Accent else PynapliColors.TextTertiary,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            color = if (opened) PynapliColors.TextTertiary else PynapliColors.TextPrimary,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** MC-VO: the composer's "View once" chip for the next photo, with its one-line helper while it is on. */
@Composable
internal fun ViewOnceToggle(
    enabled: Boolean,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val blocksCapture = LocalScreenSecurity.current.blocksCapture
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // UI-6: a checkbox-role PynapliPill (was a stock FilterChip): gold when armed, a light tick on toggle.
        PynapliPill(
            text = "View once",
            selected = checked,
            onClick = { onCheckedChange(!checked) },
            enabled = enabled,
            selectionRole = Role.Checkbox,
            leading = {
                Icon(
                    imageVector = Icons.Filled.Visibility,
                    contentDescription = null,
                    tint =
                        when {
                            !enabled -> PynapliColors.TextTertiary
                            checked -> PynapliColors.Accent
                            else -> PynapliColors.TextSecondary
                        },
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier.testTag(ViewOnceTestTags.toggle),
        )
        if (checked) {
            Text(
                text = viewOnceHelperText(blocksCapture),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag(ViewOnceTestTags.helper).padding(start = 4.dp),
            )
        }
    }
}

/**
 * MC-VO: the one-time viewer. A secure, full-screen [PynapliBottomSheet]: `secure = true` makes the viewer's own
 * window secure from its creation (Android FLAG_SECURE via `SecureFlagPolicy.SecureOn`), also when it opens inside
 * the overlay conversation sheet, and holds the Activity window secure too; the photo itself draws through
 * [SecureImageSurface]. The holder counts down from ten and closes it; closing releases the bytes. It also closes
 * on any trip to the background or loss of focus, a conversation change and sign-out (ConversationViewOnceActions).
 */
@Composable
internal fun ViewOnceViewer(
    viewer: ViewOnceViewerState,
    onDismiss: () -> Unit,
) {
    PynapliBottomSheet(
        onDismiss = onDismiss,
        containerColor = PynapliColors.Black,
        compactFullScreen = true,
        secure = true,
        modifier = Modifier.testTag(ViewOnceTestTags.viewer),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(PynapliColors.Black)
                    .closeOnEscape(onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            when (val phase = viewer.phase) {
                ViewOncePhase.Loading -> CircularProgressIndicator(color = PynapliColors.Accent)
                is ViewOncePhase.Showing ->
                    SecureImageSurface(
                        bytes = phase.bytes,
                        contentDescription = "View-once photo",
                        modifier = Modifier.fillMaxSize(),
                    )
                is ViewOncePhase.Error ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Text(text = phase.message, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = onDismiss, modifier = Modifier.handCursor()) { Text("Close") }
                    }
            }
            IconButton(
                onClick = onDismiss,
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                        .size(pynapliIconButtonSize(40.dp))
                        .handCursor(),
            ) {
                Icon(imageVector = Icons.Filled.Close, contentDescription = "Close", tint = PynapliColors.TextPrimary)
            }
            (viewer.phase as? ViewOncePhase.Showing)?.let { showing ->
                ViewOnceCountdown(
                    secondsLeft = showing.secondsLeft,
                    modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
                )
            }
        }
    }
}

/** The countdown ring in the corner: the seconds left, with the ring draining toward zero. */
@Composable
private fun ViewOnceCountdown(
    secondsLeft: Int,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.size(ViewOnceCountdownSize).testTag(ViewOnceTestTags.countdown),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            progress = { secondsLeft.toFloat() / VIEW_ONCE_SECONDS },
            color = PynapliColors.Accent,
            trackColor = PynapliColors.OverlayScrim,
            strokeWidth = 3.dp,
            modifier = Modifier.fillMaxSize(),
        )
        Text(text = "$secondsLeft", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.labelLarge)
    }
}

private val ViewOnceBubbleWidth = 200.dp
private val ViewOnceCountdownSize = 40.dp

object ViewOnceTestTags {
    fun bubble(messageId: String): String = "view-once-bubble-$messageId"

    const val toggle: String = "view-once-toggle"
    const val helper: String = "view-once-helper"
    const val viewer: String = "view-once-viewer"
    const val countdown: String = "view-once-countdown"
}
