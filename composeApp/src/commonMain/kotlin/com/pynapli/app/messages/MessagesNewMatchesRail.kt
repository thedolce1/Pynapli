package com.pynapli.app.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.conversation.primaryOtherParticipant
import com.pynapli.app.conversation.titleFor
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPlaceholderGradients
import com.pynapli.app.design.handCursor
import com.pynapli.shared.network.dto.ConversationDto

internal object NewMatchesRailTags {
    const val RAIL = "messages-new-matches-rail"

    fun avatar(conversationId: String): String = "messages-new-match-$conversationId"
}

/**
 * New matches ride a Tinder-style horizontal rail at the top of Messages (founder direction,
 * 2026-06-07). The server decides which conversations are new matches for this viewer
 * ([ConversationDto.newMatch]: a match with no messages yet, or a match with people you had already
 * talked to, until you open it). A server that predates the field sends null: fall back to the old
 * rule, swipe-origin conversations with no messages yet.
 */
internal fun ConversationDto.isNewMatch(): Boolean = newMatch ?: (origin == "swipe" && lastMessage == null)

internal object NewMatchesHint {
    const val SAY_HI = "Say hi to your new matches to start a conversation."
    const val OPEN = "Tap a new match to open your conversation."
}

/**
 * The hint under a rail-only inbox. "Say hi" only fits when every match is still empty; a match with
 * someone you had already talked to has history, so the hint just points at opening it.
 */
internal fun List<ConversationDto>.newMatchesHint(): String = if (all { match -> match.lastMessage == null }) NewMatchesHint.SAY_HI else NewMatchesHint.OPEN

/**
 * One rail avatar. MC-6 (M17): the match's public profile photo over the gradient, as Tinder's rail shows; initials
 * only when there is no photo. MC-6 (M30): the person is the chat's one active other seat (primaryOtherParticipant),
 * never a member who left or the viewer's own partner.
 */
internal data class NewMatchRailItem(
    val conversationId: String,
    val name: String,
    val photoUrl: String?,
    val online: Boolean,
)

internal fun ConversationDto.newMatchRailItem(viewerUserId: String?): NewMatchRailItem {
    val other = primaryOtherParticipant(viewerUserId)
    return NewMatchRailItem(
        conversationId = conversationId,
        name = titleFor(viewerUserId),
        photoUrl = other?.photoUrl,
        online = other?.online == true,
    )
}

/** Splits the inbox into rail items (first) and list rows (second), keeping the server's order. */
internal fun List<ConversationDto>.partitionNewMatches(): Pair<List<ConversationDto>, List<ConversationDto>> = partition { conversation -> conversation.isNewMatch() }

@Composable
internal fun MessagesNewMatchesRail(
    matches: List<ConversationDto>,
    viewerUserId: String?,
    onMatchSelected: (ConversationDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (matches.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth().testTag(NewMatchesRailTags.RAIL),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "New Matches",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 18.dp, top = 6.dp),
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(
                items = matches,
                key = { match -> match.conversationId },
                contentType = { "new-match-avatar" },
            ) { match ->
                NewMatchAvatar(
                    item = match.newMatchRailItem(viewerUserId),
                    onClick = { onMatchSelected(match) },
                    modifier = Modifier.testTag(NewMatchesRailTags.avatar(match.conversationId)),
                )
            }
        }
    }
}

@Composable
private fun NewMatchAvatar(
    item: NewMatchRailItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = item.name
    val brush = remember(item.conversationId) { avatarBrush(item.conversationId) }
    Column(
        modifier =
            modifier
                .width(68.dp)
                .handCursor()
                .clickable(onClickLabel = "Open conversation", role = Role.Button, onClick = onClick)
                // Read each match as one item (name + online); the avatar glyph is decorative.
                .semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(modifier = Modifier.size(64.dp)) {
            Box(
                modifier =
                    Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(brush)
                        .border(2.dp, PynapliColors.Accent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = name.initials(),
                    color = PynapliColors.OnPhotoPrimary,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clearAndSetSemantics {},
                )
                if (item.photoUrl != null) {
                    // Drawn over the initials: until it loads (or if it fails) the initials still show.
                    AsyncImage(
                        model = item.photoUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(CircleShape),
                    )
                }
            }
            if (item.online) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(15.dp)
                            .clip(CircleShape)
                            .background(PynapliColors.Success)
                            .border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                            .semantics { contentDescription = "Online" },
                )
            }
        }
        Text(
            text = name,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

private fun String.initials(): String =
    trim()
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
        .take(2)
        .joinToString("") { it.first().uppercase() }
        .ifBlank { "?" }

// Reuses shared card tones (Warm, Slate, Rust, DeepGreen, Bronze, Rose) by ordinal.
private fun avatarBrush(seed: String): Brush {
    val tones = listOf(0, 1, 2, 3, 4, 7).map { PynapliPlaceholderGradients.cardTones[it] }
    return tones[seed.fold(0) { total, char -> total + char.code }.mod(tones.size)]
}
