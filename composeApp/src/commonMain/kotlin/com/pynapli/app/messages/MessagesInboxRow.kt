package com.pynapli.app.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.conversation.primaryOtherParticipant
import com.pynapli.app.conversation.titleFor
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliEmptyState
import com.pynapli.app.design.PynapliPlaceholderGradients
import com.pynapli.app.design.PynapliSemantic
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.ChatBubble
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.icons.filled.People
import com.pynapli.app.design.icons.filled.Person
import com.pynapli.app.time.currentTimeMillis
import com.pynapli.app.time.relativeTimeLabel
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus

@Composable
internal fun ConversationRow(
    conversation: ConversationDto,
    viewerUserId: String?,
    isMutatingInvite: Boolean,
    onAcceptPartnerInvite: () -> Unit,
    onDeclinePartnerInvite: () -> Unit,
    onClick: () -> Unit,
    // A13: the screen's ticking clock (rememberNowMillis), so "now" / "4m" move on while the inbox stays open.
    nowMillis: Long = currentTimeMillis(),
    modifier: Modifier = Modifier,
    // MC-6 (M30): the chat open beside the inbox in the two-pane layout.
    selected: Boolean = false,
) {
    val title = conversation.titleFor(viewerUserId)
    // MC-6 (M30): the one active other person of a 1:1, as the chat header picks them; never a member who left or the
    // viewer's own invited partner. A group has none and draws the people glyph.
    val otherParticipant = conversation.primaryOtherParticipant(viewerUserId)
    val isGroup = conversation.kind == "group"
    val viewerParticipant =
        conversation.participants.firstOrNull { participant ->
            viewerUserId != null && participant.userId == viewerUserId
        }
    val isInvite = viewerParticipant?.status == ConversationParticipantStatus.INVITED
    val inviteUi = conversation.partnerInviteUiState(viewerUserId)
    val lastMessage = conversation.lastMessage
    val preview =
        when {
            inviteUi != null -> inviteUi.preview
            isInvite -> "Chat invite"
            lastMessage != null -> lastMessage.previewText(conversation, viewerUserId)
            else -> "No messages yet"
        }
    val unread = conversation.unreadCount > 0

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(if (selected) PynapliColors.SurfacePressed else Color.Transparent)
                .handCursor()
                .clickable(onClickLabel = "Open conversation", role = Role.Button, onClick = onClick)
                // Read the whole row as one item (name + unread + preview), leaving the nested
                // accept/decline invite buttons as their own focusable controls.
                .semantics(mergeDescendants = true) { if (selected) this.selected = true }
                .testTag(MessagesTestTags.row(conversation.conversationId))
                .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ThreadAvatar(
            online = otherParticipant?.online == true,
            photoUrl = otherParticipant?.photoUrl,
            isGroup = isGroup,
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (unread) {
                    UnreadBadge(count = conversation.unreadCount)
                }
                Text(
                    text = relativeTimeLabel(conversation.updatedAt, nowMillis),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            Row(
                modifier = Modifier.padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                (inviteUi?.label ?: conversation.origin.originLabel())?.let { label ->
                    ConversationOriginPill(label = label)
                }
                if (isGroup) {
                    ConversationOriginPill(label = "Group", muted = true)
                }
            }
            Text(
                text = preview,
                color = if (unread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (inviteUi?.showActions == true) {
                InviteActionRow(
                    isMutating = isMutatingInvite,
                    onAcceptPartnerInvite = onAcceptPartnerInvite,
                    onDeclinePartnerInvite = onDeclinePartnerInvite,
                    conversationId = conversation.conversationId,
                )
            }
        }
    }
}

@Composable
private fun ConversationOriginPill(
    label: String,
    muted: Boolean = false,
) {
    Surface(
        shape = CircleShape,
        color =
            if (muted) {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.62f)
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
            },
    ) {
        Text(
            text = label,
            color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun InviteActionRow(
    isMutating: Boolean,
    onAcceptPartnerInvite: () -> Unit,
    onDeclinePartnerInvite: () -> Unit,
    conversationId: String,
) {
    Row(
        modifier = Modifier.padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = onDeclinePartnerInvite,
            enabled = !isMutating,
            modifier = Modifier.testTag(MessagesTestTags.declineInvite(conversationId)).handCursor(enabled = !isMutating),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(text = "Decline", modifier = Modifier.padding(start = 6.dp))
        }
        Button(
            onClick = onAcceptPartnerInvite,
            enabled = !isMutating,
            modifier = Modifier.testTag(MessagesTestTags.acceptInvite(conversationId)).handCursor(enabled = !isMutating),
        ) {
            if (isMutating) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(text = "Accept", modifier = Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun UnreadBadge(count: Int) {
    Box(
        modifier =
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                // Announce the count plainly ("3 unread") rather than the visual "9+" glyph.
                .clearAndSetSemantics { contentDescription = "$count unread" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (count > 9) "9+" else count.toString(),
            color = MaterialTheme.colorScheme.onPrimary,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

@Composable
private fun ThreadAvatar(
    online: Boolean,
    photoUrl: String?,
    isGroup: Boolean,
) {
    Box(
        modifier = Modifier.size(46.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(PynapliPlaceholderGradients.messagingAvatar)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (photoUrl != null && !isGroup) {
                AsyncImage(
                    model = photoUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            } else {
                Icon(
                    imageVector = if (isGroup) Icons.Filled.People else Icons.Filled.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
        if (online) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(PynapliSemantic.Online)
                        .border(1.dp, PynapliColors.Black, CircleShape)
                        .semantics { contentDescription = "Online" },
            )
        }
    }
}

/** MC-6 (M30): the empty inbox points at the Grid, with a button to go there when the shell offers one. */
@Composable
internal fun EmptyMessagesState(
    modifier: Modifier = Modifier,
    onBrowseGrid: (() -> Unit)? = null,
) {
    PynapliEmptyState(
        icon = Icons.Filled.ChatBubble,
        title = "No messages yet.",
        subtitle = "Start from the grid.",
        actionLabel = "Browse the Grid".takeIf { onBrowseGrid != null },
        onAction = onBrowseGrid,
        modifier = modifier,
    )
}
