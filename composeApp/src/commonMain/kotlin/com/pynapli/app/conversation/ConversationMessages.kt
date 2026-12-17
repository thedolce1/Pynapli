package com.pynapli.app.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.app.design.icons.filled.DoneAll
import com.pynapli.app.design.icons.filled.Lock
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MessageType
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@Composable
internal fun MessageList(
    messages: List<MessageDto>,
    viewerUserId: String?,
    senderDisplayNames: Map<String, String>,
    hasOlderMessages: Boolean,
    isLoadingOlder: Boolean,
    isDeletingMessageIds: Set<String>,
    revealingMessageIds: Set<String>,
    onLoadOlder: () -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRevealMedia: (String) -> Unit,
    modifier: Modifier = Modifier,
    reportedMessageIds: Set<String> = emptySet(),
    onReportMessage: (String) -> Unit = {},
    onOpenViewOnce: (String) -> Unit = {},
    // MC-3 (M3): a group labels the first incoming bubble of each run with its sender's name.
    isGroup: Boolean = false,
    // MC-6 (M31): the viewer's unconfirmed sends, drawn after the thread, with Retry when they failed.
    pendingMessages: List<PendingMessageUi> = emptyList(),
    pendingActions: PendingMessageActions = PendingMessageActions(),
    // MC-6 (M12): the zone times and day dividers are shown in (the device's own).
    zone: TimeZone = TimeZone.currentSystemDefault(),
) {
    // Lazy so a long thread composes only the visible bubbles. Keyed rows also keep the reading
    // position when "Older messages" prepends a page.
    val listState = rememberLazyListState()
    val rows =
        remember(messages, viewerUserId, isGroup, zone) {
            messages.toThreadRows(viewerUserId, isGroup, zone = zone)
        }
    val lastOwnMessageId =
        remember(messages, viewerUserId) {
            messages.lastOrNull { message -> message.senderUserId == viewerUserId }?.messageId
        }
    val lastMessage = messages.lastOrNull()
    val lastPendingKey = pendingMessages.lastOrNull()?.idempotencyKey
    val emptyThread = messages.isEmpty() && pendingMessages.isEmpty()
    val threadItems = if (emptyThread) 1 else rows.size
    val itemCount = (if (hasOlderMessages) 1 else 0) + threadItems + pendingMessages.size

    // MC-6 (M30): a new message pulls the thread to the bottom only when it is the viewer's own (sent or pending), on
    // the first load, or when they were already reading the bottom; someone scrolled up into history stays there.
    // "At the bottom" is read only from layouts with the same item count, so the item that just arrived (which is
    // below the screen) never counts against it; any scroll, by finger, wheel, keys or accessibility, updates it.
    var followNewest by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var previousTotal = -1
        snapshotFlow {
            val layout = listState.layoutInfo
            layout.totalItemsCount to (layout.visibleItemsInfo.lastOrNull()?.index ?: -1)
        }.collect { (total, lastVisible) ->
            if (total == previousTotal) followNewest = lastVisible >= total - 1
            previousTotal = total
        }
    }
    var seenMessageId by remember { mutableStateOf<String?>(null) }
    var seenPendingKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lastMessage?.messageId, lastPendingKey) {
        if (lastMessage == null && lastPendingKey == null) return@LaunchedEffect
        val firstLoad = seenMessageId == null && seenPendingKey == null
        val newPending = lastPendingKey != null && lastPendingKey != seenPendingKey
        val newOwnMessage =
            lastMessage != null && lastMessage.messageId != seenMessageId && lastMessage.senderUserId == viewerUserId
        seenMessageId = lastMessage?.messageId
        seenPendingKey = lastPendingKey
        if (firstLoad || newPending || newOwnMessage || followNewest) {
            // itemCount is current here; layoutInfo can still describe the previous frame.
            listState.scrollToItem(itemCount - 1)
            followNewest = true
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (hasOlderMessages) {
            item(key = OLDER_MESSAGES_KEY, contentType = OLDER_MESSAGES_KEY) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(
                        onClick = onLoadOlder,
                        enabled = !isLoadingOlder,
                        modifier = Modifier.handCursor(enabled = !isLoadingOlder),
                    ) {
                        if (isLoadingOlder) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Text(text = "Older messages")
                        }
                    }
                }
            }
        }

        if (emptyThread) {
            item(key = EMPTY_THREAD_KEY, contentType = EMPTY_THREAD_KEY) {
                Text(
                    text = "No messages yet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 18.dp),
                )
            }
        } else {
            items(
                items = rows,
                key = { row -> row.key },
                contentType = { row -> row.contentType },
            ) { row ->
                when (row) {
                    is ThreadRow.Day -> DayDivider(label = row.label)
                    is ThreadRow.Message -> {
                        val message = row.message
                        if (message.messageType == MessageType.SYSTEM) {
                            SystemNotice(text = message.body)
                        } else {
                            val mine = message.senderUserId == viewerUserId
                            MessageBubble(
                                message = message,
                                mine = mine,
                                senderDisplayName = senderDisplayNames[message.senderUserId],
                                showSenderLabel = row.showSenderLabel,
                                showDeliveryStatus = mine && message.messageId == lastOwnMessageId,
                                isDeleting = message.messageId in isDeletingMessageIds,
                                isRevealing = message.messageId in revealingMessageIds,
                                onDeleteMessage = onDeleteMessage,
                                onRevealMedia = onRevealMedia,
                                reported = message.messageId in reportedMessageIds,
                                onReportMessage = onReportMessage,
                                onOpenViewOnce = onOpenViewOnce,
                                zone = zone,
                            )
                        }
                    }
                }
            }
        }
        items(
            items = pendingMessages,
            key = { pending -> "pending-${pending.idempotencyKey}" },
            contentType = { "pending" },
        ) { pending ->
            PendingMessageBubble(pending = pending, actions = pendingActions)
        }
    }
}

/** MC-6 (M31): what a "Not sent" bubble can do. */
class PendingMessageActions(
    val onRetry: (idempotencyKey: String) -> Unit = {},
    val onDiscard: (idempotencyKey: String) -> Unit = {},
)

// MC-6 (M31): an unconfirmed (or failed) bubble is drawn dimmed; "Not sent" under it says which.
private const val PENDING_BUBBLE_ALPHA = 0.6f

private const val OLDER_MESSAGES_KEY = "older-messages"
private const val EMPTY_THREAD_KEY = "empty-thread"

/** One row of the thread: a day divider, or a message (bubble or system notice). */
internal sealed interface ThreadRow {
    val key: String
    val contentType: String

    /** Keyed by the first message of the day, so the key stays unique even for out-of-order input. */
    data class Day(
        val firstMessageId: String,
        val label: String,
    ) : ThreadRow {
        override val key: String get() = "day-$firstMessageId"
        override val contentType: String get() = "day"
    }

    /** [showSenderLabel]: MC-3 (M3), the first incoming bubble of a run from one sender in a group. */
    data class Message(
        val message: MessageDto,
        val showSenderLabel: Boolean = false,
    ) : ThreadRow {
        override val key: String get() = "message-${message.messageId}"
        override val contentType: String get() = if (message.messageType == MessageType.SYSTEM) "system" else "bubble"
    }
}

/**
 * Interleaves a day divider before the first message of each calendar day: the viewer's local day in [zone], labelled
 * "Today" / "Yesterday" against [nowMillis] (MC-6, M12). In a group ([isGroup]), MC-3 (M3) marks the first incoming
 * bubble of each run from one sender for a name label; a day divider, a system notice or the viewer's own message ends
 * a run.
 */
@OptIn(ExperimentalTime::class)
internal fun List<MessageDto>.toThreadRows(
    viewerUserId: String? = null,
    isGroup: Boolean = false,
    zone: TimeZone = TimeZone.currentSystemDefault(),
    nowMillis: Long = currentTimeMillis(),
): List<ThreadRow> {
    val rows = ArrayList<ThreadRow>(size + 4)
    val today = Instant.fromEpochMilliseconds(nowMillis).toLocalDateTime(zone).date
    var lastDate: LocalDate? = null
    var runSenderUserId: String? = null
    forEach { message ->
        val date = message.createdAt.messageLocalDate(zone)
        if (date != null && date != lastDate) {
            rows += ThreadRow.Day(firstMessageId = message.messageId, label = date.messageDayLabel(today))
            lastDate = date
            runSenderUserId = null
        }
        val incoming = isGroup && message.messageType != MessageType.SYSTEM && message.senderUserId != viewerUserId
        rows += ThreadRow.Message(message, showSenderLabel = incoming && message.senderUserId != runSenderUserId)
        runSenderUserId = if (incoming) message.senderUserId else null
    }
    return rows
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageMedia(
    message: MessageDto,
    isRevealing: Boolean,
    onRevealMedia: (String) -> Unit,
    // MC-6 (M30): the locked tile takes the press itself, so it opens the message menu on a long press too.
    onLongClick: (() -> Unit)? = null,
) {
    val url = message.mediaUrl
    Box(
        modifier =
            Modifier
                .widthIn(max = 240.dp)
                .size(width = 240.dp, height = 240.dp)
                .clip(PynapliShape.CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .then(
                    if (url == null) {
                        Modifier.handCursor(enabled = !isRevealing).combinedClickable(
                            enabled = !isRevealing,
                            onLongClick = onLongClick,
                            onClick = { onRevealMedia(message.messageId) },
                        )
                    } else {
                        Modifier
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (url != null) {
            AsyncImage(
                // SEC-3: a chat photo is never written to the disk cache.
                model =
                    com.pynapli.app.media
                        .rememberPrivateImageModel(url),
                contentDescription = "Photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isRevealing) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                } else {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(26.dp),
                    )
                }
                Text(
                    text = if (isRevealing) "Loading…" else "Tap to reveal photo",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun SystemNotice(text: String) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            modifier =
                Modifier
                    .clip(PynapliShape.PillShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun DayDivider(label: String) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label.uppercase(),
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Read-receipt glyph on the viewer's own latest message: a single check once delivered,
 * a double check tinted with the info accent once the recipient has read it (handoff style,
 * replacing the previous "Sent" / "Read" text label). Message payloads keep moderation `status`
 * separate from this delivery `deliveryStatus` (sent / received / read).
 */
@Composable
private fun DeliveryReceipt(deliveryStatus: String) {
    val read = deliveryStatus == "read"
    Icon(
        imageVector = if (read) Icons.Filled.DoneAll else Icons.Filled.Check,
        contentDescription = if (read) "Read" else "Sent",
        tint = if (read) PynapliColors.Info else PynapliColors.TextTertiary,
        modifier = Modifier.size(15.dp),
    )
}

@Composable
private fun MessageBubble(
    message: MessageDto,
    mine: Boolean,
    senderDisplayName: String?,
    showDeliveryStatus: Boolean,
    showSenderLabel: Boolean,
    isDeleting: Boolean,
    isRevealing: Boolean,
    onDeleteMessage: (String) -> Unit,
    onRevealMedia: (String) -> Unit,
    reported: Boolean = false,
    onReportMessage: (String) -> Unit = {},
    onOpenViewOnce: (String) -> Unit = {},
    zone: TimeZone = TimeZone.currentSystemDefault(),
) {
    val deleted = message.deletedAt != null
    val timeLabel = message.createdAt.messageTimeLabel(zone)
    // MC-VO: a view-once photo is a tile, whatever media facts the server sent along.
    val viewOnce = message.viewOnce && !deleted
    val hasMedia = (message.mediaAssetId != null || viewOnce) && !deleted
    val bubbleText =
        if (deleted) {
            "${if (mine) "You" else senderDisplayName ?: "Someone"} deleted a message"
        } else {
            message.body
        }
    val bubbleColor =
        when {
            deleted -> PynapliColors.SurfacePressed
            mine -> PynapliColors.Accent
            else -> PynapliColors.SurfaceRaised
        }
    val textColor =
        when {
            deleted -> PynapliColors.TextTertiary
            mine -> PynapliColors.TextInverse
            else -> PynapliColors.TextPrimary
        }
    // MC-6 (M30): Delete (your own) and Report (theirs) live in a menu on a long press or a secondary click, not as
    // an icon under every line. A message already reported says so under it instead.
    val canDelete = mine && !deleted
    val canReport = !mine && !deleted && !reported
    var menuOpen by remember(message.messageId) { mutableStateOf(false) }
    val openMenu: (() -> Unit)? = if (canDelete || canReport) ({ menuOpen = true }) else null

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(0.86f),
            contentAlignment = if (mine) Alignment.TopEnd else Alignment.TopStart,
        ) {
            Column(
                modifier =
                    Modifier
                        .messageOptionsGesture(openMenu)
                        .testTag(ConversationTestTags.messageBubble(message.messageId)),
                horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // MC-3 (M3): who said it, above the media or text of a group run's first bubble (view-once tiles too).
                val senderLabel = senderDisplayName?.takeIf { showSenderLabel && !mine && it.isNotBlank() }
                if (senderLabel != null) {
                    Text(
                        text = senderLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier =
                            Modifier
                                .padding(start = 4.dp)
                                .testTag(ConversationTestTags.senderLabel(message.messageId)),
                    )
                }
                if (viewOnce) {
                    // MC-VO: never an image or a URL here, for anyone; the recipient opens it once in the viewer.
                    ViewOnceBubble(message = message, mine = mine, onOpen = onOpenViewOnce, onLongClick = openMenu)
                } else if (hasMedia) {
                    MessageMedia(
                        message = message,
                        isRevealing = isRevealing,
                        onRevealMedia = onRevealMedia,
                        onLongClick = openMenu,
                    )
                }
                // Skip the empty caption bubble for photo-only messages.
                if (!hasMedia || bubbleText.isNotEmpty()) {
                    Text(
                        text = bubbleText,
                        color = textColor,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier =
                            Modifier
                                .widthIn(max = 312.dp)
                                .clip(bubbleShape(mine))
                                .background(bubbleColor)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
                Row(
                    modifier =
                        Modifier.padding(top = 2.dp, end = if (mine) 2.dp else 0.dp, start = if (mine) 0.dp else 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (timeLabel.isNotEmpty()) {
                        Text(
                            text = timeLabel,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    if (mine && showDeliveryStatus && !deleted) {
                        DeliveryReceipt(deliveryStatus = message.deliveryStatus)
                    }
                    if (isDeleting) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(12.dp))
                    }
                    if (!mine && !deleted && reported) {
                        Text(
                            text = "Reported",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (canDelete) {
                    DropdownMenuItem(
                        text = { Text("Delete message") },
                        onClick = {
                            menuOpen = false
                            onDeleteMessage(message.messageId)
                        },
                        enabled = !isDeleting,
                        modifier =
                            Modifier
                                .handCursor(enabled = !isDeleting)
                                .testTag(ConversationTestTags.deleteMessage(message.messageId)),
                    )
                }
                if (canReport) {
                    DropdownMenuItem(
                        text = { Text("Report message") },
                        onClick = {
                            menuOpen = false
                            onReportMessage(message.messageId)
                        },
                        modifier =
                            Modifier
                                .handCursor()
                                .testTag(ConversationTestTags.reportMessage(message.messageId)),
                    )
                }
            }
        }
    }
}

/**
 * MC-6 (M31): the viewer's own message on its way. Dimmed with "Sending…" until the server confirms it (then the real
 * bubble replaces it); "Not sent" with Retry (same idempotency key) and Delete once it failed.
 */
@Composable
private fun PendingMessageBubble(
    pending: PendingMessageUi,
    actions: PendingMessageActions,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag(ConversationTestTags.pendingMessage(pending.idempotencyKey)),
        horizontalArrangement = Arrangement.End,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(0.86f),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = pending.body,
                color = PynapliColors.TextInverse,
                style = MaterialTheme.typography.bodyMedium,
                modifier =
                    Modifier
                        .widthIn(max = 312.dp)
                        .alpha(PENDING_BUBBLE_ALPHA)
                        .clip(bubbleShape(mine = true))
                        .background(PynapliColors.Accent)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
            )
            if (pending.failed) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Not sent",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(
                        onClick = { actions.onDiscard(pending.idempotencyKey) },
                        modifier =
                            Modifier
                                .handCursor()
                                .testTag(ConversationTestTags.discardMessage(pending.idempotencyKey)),
                    ) {
                        Text(text = "Delete", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = { actions.onRetry(pending.idempotencyKey) },
                        modifier =
                            Modifier
                                .handCursor()
                                .testTag(ConversationTestTags.retryMessage(pending.idempotencyKey)),
                    ) {
                        Text(text = "Retry", style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else {
                Text(
                    text = "Sending…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(end = 2.dp),
                )
            }
        }
    }
}

// Sheet-radius bubble with a small "tail" corner on the sender's side (handoff chat style).
// Both radii come from the shape scale so bubbles track it if the scale ever moves.
private fun bubbleShape(mine: Boolean): RoundedCornerShape =
    if (mine) {
        RoundedCornerShape(
            topStart = PynapliShape.Sheet,
            topEnd = PynapliShape.Sheet,
            bottomEnd = PynapliShape.Small,
            bottomStart = PynapliShape.Sheet,
        )
    } else {
        RoundedCornerShape(
            topStart = PynapliShape.Sheet,
            topEnd = PynapliShape.Sheet,
            bottomEnd = PynapliShape.Sheet,
            bottomStart = PynapliShape.Small,
        )
    }

/**
 * MC-6 (M30): opens a message's menu on a long press (touch), a secondary click (mouse), or the accessibility
 * long-click action. A clickable photo tile inside passes the same [onOpen] to its own long click, since it takes
 * the press first.
 * Null: the message has nothing to offer, so no gesture.
 */
@Composable
private fun Modifier.messageOptionsGesture(onOpen: (() -> Unit)?): Modifier {
    if (onOpen == null) return this
    val open by rememberUpdatedState(onOpen)
    return this
        .semantics {
            onLongClick(label = "Message options") {
                open()
                true
            }
        }.pointerInput(Unit) { detectTapGestures(onLongPress = { open() }) }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        event.changes.forEach { change -> change.consume() }
                        open()
                    }
                }
            }
        }
}
