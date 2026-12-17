package com.pynapli.app.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.MessageDto
import kotlinx.datetime.TimeZone
import kotlin.test.Test

/**
 * MC-6 review: a message's menu (Report, Delete) is reachable without a pointer or a long press: the bubble is one
 * focusable node that opens it on Enter or Shift+F10 and carries "Message options" as an accessibility action. Also
 * the bottom pin through a viewport change (the keyboard opening) and dividers relabelling at local midnight.
 */
@OptIn(ExperimentalTestApi::class)
class ConversationMessageAccessTest {
    @Test
    fun enterOnAFocusedBubbleOpensItsMenu() =
        runComposeUiTest {
            setContent { Screen(state = stateWith(incoming)) }

            val bubble = onNodeWithTag(ConversationTestTags.messageBubble("theirs-1"))
            bubble.requestFocus()
            bubble.performKeyInput { pressKey(Key.Enter) }

            onNodeWithTag(ConversationTestTags.reportMessage("theirs-1")).assertExists()
            onNodeWithText("Report this message").assertDoesNotExist()
        }

    @Test
    fun shiftF10OnAFocusedBubbleOpensItsMenu() =
        runComposeUiTest {
            setContent { Screen(state = stateWith(incoming)) }

            val bubble = onNodeWithTag(ConversationTestTags.messageBubble("theirs-1"))
            bubble.requestFocus()
            bubble.performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }

            onNodeWithTag(ConversationTestTags.reportMessage("theirs-1")).assertExists()
        }

    @Test
    fun theBubbleIsOneFocusableNodeCarryingMessageOptions() =
        runComposeUiTest {
            setContent { Screen(state = stateWith(incoming)) }

            val bubble = onNode(hasText(incoming.body) and hasTestTag(ConversationTestTags.messageBubble("theirs-1")))
            bubble.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus))
            bubble.assert(
                SemanticsMatcher("offers Message options") { node ->
                    node.config
                        .getOrElse(SemanticsActions.CustomActions) { emptyList() }
                        .any { action -> action.label == "Message options" }
                },
            )
            bubble.performCustomAccessibilityActionWithLabel("Message options")

            onNodeWithTag(ConversationTestTags.reportMessage("theirs-1")).assertExists()
        }

    // MC-6 review: the keyboard opening shrinks the list; a list that was at the bottom stays pinned there, so their
    // reply still scrolls into view.
    @Test
    fun aReplyAfterTheViewportShrinksStillScrollsIntoView() =
        runComposeUiTest {
            val history =
                (1..40).map { index ->
                    incoming.copy(
                        messageId = "m-$index",
                        body = "History line $index",
                        createdAt = "2026-04-24T18:${(index % 60).toString().padStart(2, '0')}:00Z",
                    )
                }
            var state by mutableStateOf(stateWith(*history.toTypedArray()))
            var height by mutableStateOf(844)
            setContent { Screen(state = state, height = height) }
            onNodeWithText("History line 40").assertIsDisplayed()

            height = 420
            waitForIdle()
            state = state.copy(detail = state.detail?.copy(messages = history + incoming.copy(messageId = "reply", body = "Their reply")))
            waitForIdle()

            onNodeWithText("Their reply").assertIsDisplayed()
        }

    // MC-6 (M12): a chat left open past midnight relabels "Today" as "Yesterday".
    @Test
    fun dayDividersMoveOnWhenTheLocalDateChanges() =
        runComposeUiTest {
            var now by mutableStateOf(APRIL_24_EVENING_MILLIS)
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        MessageList(
                            messages = listOf(incoming),
                            viewerUserId = "viewer",
                            senderDisplayNames = emptyMap(),
                            hasOlderMessages = false,
                            isLoadingOlder = false,
                            isDeletingMessageIds = emptySet(),
                            revealingMessageIds = emptySet(),
                            onLoadOlder = {},
                            onDeleteMessage = {},
                            onRevealMedia = {},
                            zone = TimeZone.UTC,
                            nowMillis = now,
                        )
                    }
                }
            }
            onNodeWithText("TODAY").assertExists()

            now = APRIL_25_NOON_MILLIS
            waitForIdle()

            onNodeWithText("YESTERDAY").assertExists()
            onNodeWithText("TODAY").assertDoesNotExist()
        }

    @Composable
    private fun Screen(
        state: ConversationUiState,
        height: Int = 844,
    ) {
        PynapliTheme(themeMode = "dark") {
            Box(modifier = Modifier.size(width = 390.dp, height = height.dp)) {
                ConversationScreen(state = state, onBack = {}, onDraftChanged = {}, onSend = {}, onLoadOlder = {})
            }
        }
    }

    private fun stateWith(vararg messages: MessageDto): ConversationUiState =
        ConversationUiState(
            viewerUserId = "viewer",
            detail =
                ConversationDetailDto(
                    conversation =
                        ConversationDto(
                            conversationId = "conversation-1",
                            kind = "direct",
                            origin = "grid",
                            participants =
                                listOf(
                                    ConversationParticipantDto("viewer", "You"),
                                    ConversationParticipantDto("mira", "Mira"),
                                ),
                            unreadCount = 0,
                            updatedAt = "2026-04-24T18:10:00Z",
                        ),
                    messages = messages.toList(),
                ),
        )

    private val incoming =
        MessageDto(
            messageId = "theirs-1",
            conversationId = "conversation-1",
            senderUserId = "mira",
            body = "Saw your King West tile.",
            createdAt = "2026-04-24T18:00:00Z",
            status = "visible",
            deliveryStatus = "received",
        )
}

// 2026-04-24T20:00:00Z and 2026-04-25T12:00:00Z.
private const val APRIL_24_EVENING_MILLIS = 1_777_060_800_000L
private const val APRIL_25_NOON_MILLIS = 1_777_118_400_000L
