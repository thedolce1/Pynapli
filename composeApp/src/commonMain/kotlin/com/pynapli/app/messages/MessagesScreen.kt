package com.pynapli.app.messages

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliErrorState
import com.pynapli.app.design.PynapliHeaderActionButton
import com.pynapli.app.design.PynapliHeaderAvatar
import com.pynapli.app.design.PynapliListSkeleton
import com.pynapli.app.design.PynapliMotion
import com.pynapli.app.design.PynapliScreenHeader
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.icons.filled.Refresh
import com.pynapli.app.design.pynapliEntrance
import com.pynapli.app.design.pynapliWideControls
import com.pynapli.app.grid.GridPullToRefresh
import com.pynapli.app.grid.PullableFill
import com.pynapli.app.time.currentTimeMillis
import com.pynapli.app.time.rememberNowMillis
import com.pynapli.shared.network.dto.ConversationDto
import kotlinx.coroutines.launch

@Composable
fun MessagesScreen(
    viewerUserId: String?,
    onThreadSelected: (ConversationDto) -> Unit,
    onProfileIconClick: () -> Unit = {},
    profileImageUrl: String? = null,
    modifier: Modifier = Modifier,
    stateHolder: MessagesStateHolder,
    // The app is visible: the rows' "how long ago" clock ticks only then.
    appVisible: Boolean = true,
    // MC-6 (M30): the chat open beside the inbox (two-pane layout), highlighted in the list; null when none.
    selectedConversationId: String? = null,
    // MC-6 (M30): the empty inbox's "Browse the Grid"; null hides the button.
    onBrowseGrid: (() -> Unit)? = null,
) {
    val state by stateHolder.state.collectAsState()
    val scope = rememberCoroutineScope()
    // A13: one clock for every row's "how long ago", moving on each minute while the inbox is open.
    val nowMillis = rememberNowMillis(active = appVisible)

    LaunchedEffect(stateHolder) {
        stateHolder.load()
    }

    MessagesScreenContent(
        state = state,
        viewerUserId = viewerUserId,
        onThreadSelected = onThreadSelected,
        onProfileIconClick = onProfileIconClick,
        profileImageUrl = profileImageUrl,
        onRefresh = { scope.launch { stateHolder.load() } },
        onPullRefresh = { scope.launch { stateHolder.pullToRefresh() } },
        onDismissError = stateHolder::clearError,
        onLoadMore = { scope.launch { stateHolder.loadMore() } },
        onAcceptPartnerInvite = { conversationId ->
            scope.launch { stateHolder.acceptPartnerInvite(conversationId, viewerUserId) }
        },
        onDeclinePartnerInvite = { conversationId ->
            scope.launch { stateHolder.declinePartnerInvite(conversationId, viewerUserId) }
        },
        nowMillis = nowMillis,
        selectedConversationId = selectedConversationId,
        onBrowseGrid = onBrowseGrid,
        modifier = modifier,
    )
}

@Composable
private fun MessagesScreenContent(
    state: MessagesUiState,
    viewerUserId: String?,
    onThreadSelected: (ConversationDto) -> Unit,
    onProfileIconClick: () -> Unit,
    profileImageUrl: String?,
    onRefresh: () -> Unit,
    onPullRefresh: () -> Unit,
    onDismissError: () -> Unit,
    onAcceptPartnerInvite: (String) -> Unit,
    onDeclinePartnerInvite: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLoadMore: () -> Unit = {},
    nowMillis: Long = currentTimeMillis(),
    selectedConversationId: String? = null,
    onBrowseGrid: (() -> Unit)? = null,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        MessagesTopArea(
            onProfileIconClick = onProfileIconClick,
            profileImageUrl = profileImageUrl,
            onRefresh = onRefresh,
        )
        // MC-6 (M16): an error with a list on screen (a failed invite Accept or Decline, a failed pull) shows above it;
        // with nothing listed, the full error state below says it instead.
        val inlineError = state.errorMessage?.takeIf { state.conversations.isNotEmpty() }
        if (inlineError != null) {
            MessagesErrorBanner(message = inlineError, onDismiss = onDismissError)
        }

        val phase =
            when {
                state.isLoading && state.conversations.isEmpty() -> MessagesPhase.Loading
                state.errorMessage != null && state.conversations.isEmpty() -> MessagesPhase.Error
                state.conversations.isEmpty() -> MessagesPhase.Empty
                else -> MessagesPhase.Content
            }
        // MC-6: pull to refresh, as on the Grid and Activity. The header button stays on tablets and computers, where a
        // mouse can't pull; a phone pulls instead.
        GridPullToRefresh(
            refreshing = state.isPullRefreshing,
            onRefresh = onPullRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            Crossfade(
                targetState = phase,
                animationSpec = PynapliMotion.standardTween(),
                label = "messagesPhase",
            ) { current ->
                when (current) {
                    MessagesPhase.Loading -> PynapliListSkeleton(modifier = Modifier.fillMaxSize())

                    MessagesPhase.Error ->
                        PullableFill { fill ->
                            PynapliErrorState(
                                title = "Couldn't load messages",
                                message = state.errorMessage,
                                onRetry = onRefresh,
                                modifier = fill,
                            )
                        }

                    MessagesPhase.Empty ->
                        PullableFill { fill ->
                            EmptyMessagesState(modifier = fill, onBrowseGrid = onBrowseGrid)
                        }

                    MessagesPhase.Content -> {
                        // New matches (server-decided, ConversationDto.newMatch) ride a Tinder-style rail
                        // at the top; they are kept out of the conversation list until acted on.
                        val conversationGroups =
                            remember(state.conversations) { state.conversations.partitionNewMatches() }
                        val newMatches = conversationGroups.first
                        val listConversations = conversationGroups.second
                        var revealed by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { revealed = true }
                        LazyColumn(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .testTag(MessagesTestTags.LIST),
                        ) {
                            if (newMatches.isNotEmpty()) {
                                item(
                                    key = "new-matches-rail",
                                    contentType = "new-matches-rail",
                                ) {
                                    MessagesNewMatchesRail(
                                        matches = newMatches,
                                        viewerUserId = viewerUserId,
                                        onMatchSelected = onThreadSelected,
                                        modifier = Modifier.padding(bottom = 6.dp),
                                    )
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                                }
                            }
                            itemsIndexed(
                                items = listConversations,
                                key = { _, conversation -> conversation.conversationId },
                                contentType = { _, _ -> "conversation-row" },
                            ) { index, conversation ->
                                ConversationRow(
                                    conversation = conversation,
                                    viewerUserId = viewerUserId,
                                    isMutatingInvite = conversation.conversationId in state.mutatingPartnerInviteConversationIds,
                                    onClick = { onThreadSelected(conversation) },
                                    onAcceptPartnerInvite = { onAcceptPartnerInvite(conversation.conversationId) },
                                    onDeclinePartnerInvite = { onDeclinePartnerInvite(conversation.conversationId) },
                                    nowMillis = nowMillis,
                                    selected = conversation.conversationId == selectedConversationId,
                                    modifier = Modifier.pynapliEntrance(visible = revealed, index = index),
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                            }
                            // Older threads: this footer loads the next page as soon as it scrolls into view.
                            if (state.nextCursor != null) {
                                item(key = "load-more", contentType = "load-more") {
                                    LaunchedEffect(state.nextCursor) { onLoadMore() }
                                    Box(
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 20.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            color = MaterialTheme.colorScheme.primary,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                            if (listConversations.isEmpty() && newMatches.isNotEmpty()) {
                                item(
                                    key = "new-matches-only-hint",
                                    contentType = "new-matches-only-hint",
                                ) {
                                    Text(
                                        text = newMatches.newMatchesHint(),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 28.dp, vertical = 24.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The inbox header. MC-6 (P3): no "N conversations · M unread" subtitle (it counted loaded pages only, and
 * neither Grindr nor Tinder shows a running count); the tab badge carries unread. The Refresh button shows only on
 * tablets and computers (pynapliWideControls), where a mouse can't pull to refresh.
 */
@Composable
private fun MessagesTopArea(
    onProfileIconClick: () -> Unit,
    profileImageUrl: String?,
    onRefresh: () -> Unit,
) {
    val showRefresh = pynapliWideControls()
    PynapliScreenHeader(
        leading = {
            PynapliHeaderAvatar(
                onClick = onProfileIconClick,
                imageUrl = profileImageUrl,
                online = true,
            )
        },
        title = "Messages",
        actions =
            if (showRefresh) {
                {
                    PynapliHeaderActionButton(
                        icon = Icons.Filled.Refresh,
                        contentDescription = "Refresh messages",
                        onClick = onRefresh,
                    )
                }
            } else {
                null
            },
    )
}

/** MC-6 (M16): an inbox error over a list (a failed invite Accept or Decline, a failed refresh), with a close button. */
@Composable
private fun MessagesErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.DangerContainer)
                .padding(start = 14.dp, top = 4.dp, bottom = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(MessagesTestTags.ERROR_BANNER),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss, modifier = Modifier.handCursor()) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Dismiss",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private enum class MessagesPhase { Loading, Error, Empty, Content }

internal object MessagesTestTags {
    const val LIST = "messages-list"
    const val ERROR_BANNER = "messages-error-banner"

    fun row(conversationId: String): String = "messages-row-$conversationId"

    fun acceptInvite(conversationId: String): String = "messages-invite-accept-$conversationId"

    fun declineInvite(conversationId: String): String = "messages-invite-decline-$conversationId"
}
