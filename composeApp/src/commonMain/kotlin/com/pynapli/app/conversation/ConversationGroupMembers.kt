package com.pynapli.app.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliPlaceholderGradients
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor
import com.pynapli.shared.network.dto.ConversationParticipantDto

/**
 * MC-3 (M7): the group header's member list ([ConversationUiState.groupMembers]). Returns the action that opens
 * it, or null for a 1:1, with nobody to list, or when the caller can't open a profile. Tapping a member closes the
 * sheet, then opens their profile, where Block, Report and Hide live (ProfileDetailSheet).
 */
@Composable
internal fun rememberGroupMembersAction(
    state: ConversationUiState,
    onOpenParticipantProfile: ((ConversationParticipantDto) -> Unit)?,
): (() -> Unit)? {
    val members = state.groupMembers
    val listable = onOpenParticipantProfile != null && members.isNotEmpty()
    // Keyed on the conversation, so a sheet left open never reappears over the next chat, and on whether anyone is
    // listable: a sheet closed because the list emptied starts closed when someone joins, never popping up unasked.
    var open by remember(state.detail?.conversation?.conversationId, listable) { mutableStateOf(false) }
    if (onOpenParticipantProfile == null || !listable) return null
    if (open) {
        GroupMembersSheet(
            members = members,
            onDismiss = { open = false },
            onOpenMember = { member ->
                open = false
                onOpenParticipantProfile(member)
            },
        )
    }
    return { open = true }
}

@Composable
private fun GroupMembersSheet(
    members: List<ConversationParticipantDto>,
    onDismiss: () -> Unit,
    onOpenMember: (ConversationParticipantDto) -> Unit,
) {
    PynapliBottomSheet(onDismiss = onDismiss) {
        PynapliSheetColumn(modifier = Modifier.testTag(ConversationTestTags.groupMembersSheet), spacing = 8.dp) {
            PynapliSheetTitle(text = "People in this chat")
            members.forEach { member ->
                GroupMemberRow(member = member, onClick = { onOpenMember(member) })
            }
        }
    }
}

@Composable
private fun GroupMemberRow(
    member: ConversationParticipantDto,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .handCursor()
                .clickable(onClick = onClick)
                .testTag(ConversationTestTags.groupMember(member.userId))
                .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(PynapliPlaceholderGradients.messagingAvatar)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            val photoUrl = member.photoUrl
            if (photoUrl != null) {
                AsyncImage(
                    model = photoUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            } else {
                Text(
                    text =
                        member.displayName
                            .trim()
                            .firstOrNull()
                            ?.uppercaseChar()
                            ?.toString()
                            .orEmpty(),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Text(
            text = member.displayName,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
