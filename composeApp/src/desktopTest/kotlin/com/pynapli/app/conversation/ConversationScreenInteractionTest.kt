package com.pynapli.app.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.profile.BlockDialogTestTags
import com.pynapli.app.testsupport.PaletteClassifier
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.ReportCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConversationScreenInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun conversationScreenUsesPremiumFullScreenSurface() =
        runComposeUiTest {
            var backCount = 0
            var sendCount = 0
            val state =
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
                                            ConversationParticipantDto("viewer", "You", online = true),
                                            ConversationParticipantDto("mira", "Mira", online = true),
                                        ),
                                    unreadCount = 0,
                                    updatedAt = "2026-04-24T18:10:00Z",
                                ),
                            messages =
                                listOf(
                                    MessageDto(
                                        messageId = "message-1",
                                        conversationId = "conversation-1",
                                        senderUserId = "mira",
                                        body = "Saw your King West tile.",
                                        // Midday UTC: the same local day (APR 24) from UTC-11 to UTC+11 (M12).
                                        createdAt = "2026-04-24T12:02:00Z",
                                        status = "visible",
                                        deliveryStatus = "read",
                                    ),
                                    MessageDto(
                                        messageId = "message-2",
                                        conversationId = "conversation-1",
                                        senderUserId = "viewer",
                                        body = "Returning the smile. Drinks this week?",
                                        createdAt = "2026-04-24T12:08:00Z",
                                        status = "visible",
                                        deliveryStatus = "read",
                                    ),
                                ),
                        ),
                    draft = "Thursday works.",
                )

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = { backCount += 1 },
                            onDraftChanged = {},
                            onSend = { sendCount += 1 },
                            onLoadOlder = {},
                            onDeleteMessage = {},
                        )
                    }
                }
            }

            onNodeWithTag(ConversationTestTags.fullScreen).assertExists()
            onNodeWithTag(ConversationTestTags.fullScreenHeader).assertExists()
            onNodeWithText("Mira").assertExists()
            onNodeWithText("Online").assertExists()
            // MC-6 (P4): no context strip ("FROM GRID" + "Updated HH:mm") under the header.
            onNodeWithText("FROM GRID").assertDoesNotExist()
            onNodeWithText("Updated", substring = true).assertDoesNotExist()
            // The year joins the label once it is not this year's (M12), so match the day only.
            onNodeWithText("APR 24", substring = true).assertExists()
            onNodeWithText("Saw your King West tile.").assertExists()
            onNodeWithText("Returning the smile. Drinks this week?").assertExists()
            onNodeWithTag(ConversationTestTags.fullScreen)
                .captureToImage()
                .assertConversationVisualSignature()

            onNodeWithContentDescription("Back").performClick()
            assertEquals(1, backCount)

            onNodeWithContentDescription("Send message").performClick()
            assertEquals(1, sendCount)
        }

    // MC-6 (M29): presence isn't filled for chat seats yet, so an offline (or unknown) 1:1 shows no presence line at
    // all; it used to say "Active recently" for everyone, a deleted member included.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun noActiveRecentlyCopy() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = safetyState(kind = "direct"),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                        )
                    }
                }
            }

            onNodeWithText("Mira").assertExists()
            onNodeWithText("Active recently").assertDoesNotExist()
            onNodeWithText("Online").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun deletingAMessageAsksFirstAndOnlyDeletesOnConfirm() =
        runComposeUiTest {
            val deleted = mutableListOf<String>()
            val state =
                ConversationUiState(
                    viewerUserId = "viewer",
                    detail =
                        ConversationDetailDto(
                            conversation =
                                ConversationDto(
                                    conversationId = "conversation-1",
                                    kind = "direct",
                                    origin = "grid",
                                    participants = listOf(ConversationParticipantDto("viewer", "You"), ConversationParticipantDto("mira", "Mira")),
                                    unreadCount = 0,
                                    updatedAt = "2026-04-24T18:10:00Z",
                                ),
                            messages =
                                listOf(
                                    MessageDto(
                                        messageId = "mine-1",
                                        conversationId = "conversation-1",
                                        senderUserId = "viewer",
                                        body = "Oops, wrong chat",
                                        createdAt = "2026-04-24T18:08:00Z",
                                        status = "visible",
                                        deliveryStatus = "read",
                                    ),
                                ),
                        ),
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onDeleteMessage = { deleted += it },
                        )
                    }
                }
            }

            // MC-6 (M30): no Delete icon under the bubble; it lives in the long-press menu.
            onNodeWithContentDescription("Delete message").assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.messageBubble("mine-1"))
                .performSemanticsAction(SemanticsActions.OnLongClick)
            onNodeWithTag(ConversationTestTags.reportMessage("mine-1")).assertDoesNotExist()
            onNodeWithText("Delete message").performClick()
            onNodeWithText("Delete this message?").assertExists()
            assertTrue(deleted.isEmpty(), "nothing is deleted before confirming")

            onNodeWithText("Cancel").performClick()
            assertTrue(deleted.isEmpty())

            onNodeWithTag(ConversationTestTags.messageBubble("mine-1"))
                .performSemanticsAction(SemanticsActions.OnLongClick)
            onNodeWithText("Delete message").performClick()
            onNodeWithText("Delete").performClick()
            assertEquals(listOf("mine-1"), deleted)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun longPressOnTheirLockedPhotoOffersReportWithoutRevealingIt() =
        runComposeUiTest {
            val revealed = mutableListOf<String>()
            val photo =
                MessageDto(
                    messageId = "photo-1",
                    conversationId = "conversation-1",
                    senderUserId = "mira",
                    body = "",
                    createdAt = "2026-04-24T18:08:00Z",
                    status = "visible",
                    deliveryStatus = "received",
                    mediaAssetId = "asset-1",
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = singleMessageState(photo),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onRevealMedia = { revealed += it },
                        )
                    }
                }
            }

            onNodeWithContentDescription("Report message").assertDoesNotExist()
            // The locked tile is its own clickable node (merged tree), so its long click is the one under the finger.
            onNodeWithText("Tap to reveal photo").performSemanticsAction(SemanticsActions.OnLongClick)
            onNodeWithTag(ConversationTestTags.reportMessage("photo-1")).assertExists()
            onNodeWithTag(ConversationTestTags.deleteMessage("photo-1")).assertDoesNotExist()
            assertTrue(revealed.isEmpty(), "a long press never loads the photo")
            onNodeWithText("Report message").performClick()
            onNodeWithText("Report this message").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aFailedSendShowsNotSentWithRetryAndDelete() =
        runComposeUiTest {
            val retried = mutableListOf<String>()
            val discarded = mutableListOf<String>()
            val state =
                singleMessageState(null).copy(
                    pendingMessages =
                        listOf(
                            PendingMessageUi(idempotencyKey = "key-1", body = "On my way"),
                            PendingMessageUi(idempotencyKey = "key-2", body = "Wrong door?", failed = true),
                        ),
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            pendingMessageActions =
                                PendingMessageActions(onRetry = { retried += it }, onDiscard = { discarded += it }),
                        )
                    }
                }
            }

            onNodeWithText("On my way").assertExists()
            onNodeWithText("No messages yet.").assertDoesNotExist()
            onNodeWithText("Sending…").assertExists()
            onNodeWithTag(ConversationTestTags.retryMessage("key-1")).assertDoesNotExist()
            onNodeWithText("Wrong door?").assertExists()
            onNodeWithText("Not sent").assertExists()
            onNodeWithTag(ConversationTestTags.retryMessage("key-2")).performClick()
            onNodeWithTag(ConversationTestTags.discardMessage("key-2")).performClick()
            assertEquals(listOf("key-2"), retried)
            assertEquals(listOf("key-2"), discarded)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theComposerStaysEnabledWhileASendIsInFlight() =
        runComposeUiTest {
            val state =
                singleMessageState(null).copy(
                    isSending = true,
                    draft = "and another",
                    pendingMessages = listOf(PendingMessageUi(idempotencyKey = "key-1", body = "first")),
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                        )
                    }
                }
            }

            onNode(hasSetTextAction()).assertIsEnabled()
            onNodeWithContentDescription("Send message").assertIsEnabled()
        }

    // MC-6 (M30): reading history is never yanked to the bottom by their message; your own always scrolls down.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theirNewMessageNeverYanksYouOutOfHistoryButYourOwnScrollsDown() =
        runComposeUiTest {
            val history =
                (1..40).map { index ->
                    MessageDto(
                        messageId = "m-$index",
                        conversationId = "conversation-1",
                        senderUserId = "mira",
                        body = "History line $index",
                        createdAt = "2026-04-24T18:${(index % 60).toString().padStart(2, '0')}:00Z",
                        status = "visible",
                        deliveryStatus = "received",
                    )
                }
            var state by mutableStateOf(singleMessageState(null).withMessages(history))
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(state = state, onBack = {}, onDraftChanged = {}, onSend = {}, onLoadOlder = {})
                    }
                }
            }

            onNodeWithText("History line 40").assertIsDisplayed()
            onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            waitForIdle()
            onNodeWithText("History line 1").assertIsDisplayed()

            state = state.withMessages(history + history.last().copy(messageId = "their-new", body = "Their new line"))
            waitForIdle()
            onNodeWithText("History line 1").assertIsDisplayed()
            onNodeWithText("Their new line").assertDoesNotExist()

            val mine = history.last().copy(messageId = "mine-new", senderUserId = "viewer", body = "My new line")
            state = state.withMessages(state.detail?.messages.orEmpty() + mine)
            waitForIdle()
            onNodeWithText("My new line").assertIsDisplayed()
        }

    private fun ConversationUiState.withMessages(messages: List<MessageDto>): ConversationUiState = copy(detail = detail?.copy(messages = messages))

    private fun singleMessageState(message: MessageDto?): ConversationUiState =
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
                    messages = listOfNotNull(message),
                ),
        )

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun directOverflowOffersBlockAndReport() =
        runComposeUiTest {
            var blocks = 0
            val reports = mutableListOf<String>()
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = safetyState(kind = "direct"),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onBlockParticipant = { blocks += 1 },
                            onReportParticipant = { reports += it },
                        )
                    }
                }
            }

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.blockMenuItem).performClick()
            onNodeWithText("Block Mira?").assertExists()
            // The chat has no profile loaded, so it never offers to block a partner.
            onNodeWithTag(BlockDialogTestTags.alsoBlockPartner).assertDoesNotExist()
            assertEquals(0, blocks, "nothing is blocked before confirming")
            onNodeWithText("Block").performClick()
            assertEquals(1, blocks)

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.reportMenuItem).performClick()
            onNodeWithText("Report Mira").assertExists()
            onNodeWithText("Spam or fake profile").performClick()
            onNodeWithText("Submit").performClick()
            assertEquals(listOf(ReportCategory.SPAM_OR_FAKE_PROFILE), reports)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun groupOverflowHasNoBlockOrReport() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = safetyState(kind = "group"),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onBlockParticipant = {},
                            onReportParticipant = {},
                        )
                    }
                }
            }

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.blockMenuItem).assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.reportMenuItem).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun groupShowsSenderNames() =
        runComposeUiTest {
            val messages =
                listOf(
                    groupMessage("g1", "mira", "Hey both"),
                    groupMessage("g2", "mira", "Still on for Friday?"),
                    groupMessage("g3", "viewer", "Yes!"),
                    groupMessage("g4", "alex", "Count us in"),
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = groupState(messages = messages),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                        )
                    }
                }
            }

            onNodeWithTag(ConversationTestTags.senderLabel("g1"), useUnmergedTree = true).assertTextEquals("Mira")
            onNodeWithTag(ConversationTestTags.senderLabel("g2")).assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.senderLabel("g3")).assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.senderLabel("g4"), useUnmergedTree = true).assertTextEquals("Alex")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun groupOverflowOffersLeaveOnFullScreen() =
        runComposeUiTest {
            var leaves = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = groupState(),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onLeaveConversation = { leaves += 1 },
                        )
                    }
                }
            }

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.leaveMenuItem).performClick()
            onNodeWithText("Leave this chat?").assertExists()
            assertEquals(0, leaves, "nothing happens before confirming")
            onNodeWithText("Cancel").performClick()
            assertEquals(0, leaves)

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.leaveMenuItem).performClick()
            onNodeWithText("Leave").performClick()
            assertEquals(1, leaves)
        }

    // MC-3 (M4): while the leave request runs, the header says "Leaving…" and the item is disabled, so the
    // confirmation can't be opened again.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun leaveInFlightShowsLeavingAndDisablesTheItem() =
        runComposeUiTest {
            var leaves = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = groupState().copy(isLeaving = true),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onLeaveConversation = { leaves += 1 },
                        )
                    }
                }
            }

            onNodeWithTag(ConversationTestTags.leavingStatus, useUnmergedTree = true).assertTextEquals("Leaving…")
            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.leaveMenuItem).assertIsNotEnabled()
            onNodeWithText("Leave chat").assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.leaveMenuItem).performClick()
            onNodeWithText("Leave this chat?").assertDoesNotExist()
            assertEquals(0, leaves)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun noLeavingStatusWhileIdle() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(state = groupState(), onBack = {}, onDraftChanged = {}, onSend = {}, onLoadOlder = {})
                    }
                }
            }

            onNodeWithTag(ConversationTestTags.leavingStatus, useUnmergedTree = true).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun leaveIsNotOfferedForADirectChat() = assertNoLeaveItem(safetyState(kind = "direct"))

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun leaveIsNotOfferedToAnInvitedViewer() = assertNoLeaveItem(groupState(viewerStatus = ConversationParticipantStatus.INVITED))

    @OptIn(ExperimentalTestApi::class)
    private fun assertNoLeaveItem(state: ConversationUiState) =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onLeaveConversation = {},
                        )
                    }
                }
            }

            onNodeWithTag(MetInPersonTestTags.overflow).performClick()
            onNodeWithTag(ConversationTestTags.leaveMenuItem).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun groupHeaderOpensMemberListEachWithProfile() =
        runComposeUiTest {
            val opened = mutableListOf<String>()
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = groupState(),
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onOpenParticipantProfile = { opened += it.userId },
                        )
                    }
                }
            }

            // A group has no single presence line, and its header never opens one member's profile directly.
            onNodeWithText("Active recently").assertDoesNotExist()
            onNodeWithText("Online").assertDoesNotExist()
            onNodeWithContentDescription("People in this chat").performClick()
            assertTrue(opened.isEmpty())
            onNodeWithTag(ConversationTestTags.groupMembersSheet, useUnmergedTree = true).assertExists()
            onNodeWithTag(ConversationTestTags.groupMember("mira")).assertExists()
            onNodeWithTag(ConversationTestTags.groupMember("alex")).assertExists()
            // Never the viewer, a member who left, or one only invited.
            onNodeWithTag(ConversationTestTags.groupMember("viewer")).assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.groupMember("sam")).assertDoesNotExist()
            onNodeWithTag(ConversationTestTags.groupMember("jo")).assertDoesNotExist()

            onNodeWithTag(ConversationTestTags.groupMember("alex")).performClick()
            assertEquals(listOf("alex"), opened)
            onNodeWithTag(ConversationTestTags.groupMembersSheet, useUnmergedTree = true).assertDoesNotExist()
        }

    // MC-3 (M7): a member sheet closed because nobody else was left to list stays closed when someone becomes
    // active again in the same chat; it never pops up unasked.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun memberSheetDoesNotReopenAfterTheListEmptiesAndRefills() =
        runComposeUiTest {
            var state by mutableStateOf(groupState())
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ConversationScreen(
                            state = state,
                            onBack = {},
                            onDraftChanged = {},
                            onSend = {},
                            onLoadOlder = {},
                            onOpenParticipantProfile = {},
                        )
                    }
                }
            }

            onNodeWithContentDescription("People in this chat").performClick()
            onNodeWithTag(ConversationTestTags.groupMembersSheet, useUnmergedTree = true).assertExists()

            state = groupState(othersStatus = ConversationParticipantStatus.LEFT)
            waitForIdle()
            onNodeWithTag(ConversationTestTags.groupMembersSheet, useUnmergedTree = true).assertDoesNotExist()

            state = groupState()
            waitForIdle()
            onNodeWithTag(ConversationTestTags.groupMembersSheet, useUnmergedTree = true).assertDoesNotExist()
        }

    private fun groupMessage(
        messageId: String,
        sender: String,
        body: String,
    ) = MessageDto(
        messageId = messageId,
        conversationId = "group-1",
        senderUserId = sender,
        body = body,
        createdAt = "2026-04-24T18:02:00Z",
        status = "visible",
        deliveryStatus = "sent",
    )

    private fun groupState(
        messages: List<MessageDto> = emptyList(),
        viewerStatus: String = ConversationParticipantStatus.ACTIVE,
        othersStatus: String = ConversationParticipantStatus.ACTIVE,
    ) = ConversationUiState(
        viewerUserId = "viewer",
        detail =
            ConversationDetailDto(
                conversation =
                    ConversationDto(
                        conversationId = "group-1",
                        kind = "group",
                        origin = "grid",
                        participants =
                            listOf(
                                ConversationParticipantDto("viewer", "You", status = viewerStatus),
                                ConversationParticipantDto("mira", "Mira", status = othersStatus),
                                ConversationParticipantDto("alex", "Alex", status = othersStatus),
                                ConversationParticipantDto("sam", "Sam", status = ConversationParticipantStatus.LEFT),
                                ConversationParticipantDto("jo", "Jo", status = ConversationParticipantStatus.INVITED),
                            ),
                        unreadCount = 0,
                        updatedAt = "2026-04-24T18:10:00Z",
                    ),
                messages = messages,
            ),
        metInPersonOffers = emptyList(),
    )

    private fun safetyState(kind: String) =
        ConversationUiState(
            viewerUserId = "viewer",
            detail =
                ConversationDetailDto(
                    conversation =
                        ConversationDto(
                            conversationId = "conversation-1",
                            kind = kind,
                            origin = "grid",
                            participants = listOf(ConversationParticipantDto("viewer", "You"), ConversationParticipantDto("mira", "Mira")),
                            unreadCount = 0,
                            updatedAt = "2026-04-24T18:10:00Z",
                        ),
                    messages = emptyList(),
                ),
            metInPersonOffers = emptyList(),
        )
}

private fun ImageBitmap.assertConversationVisualSignature() {
    val signature = conversationVisualSignature()

    assertTrue(signature.darkRatio > 0.48f, "Conversation should keep a dark premium base: $signature")
    // Floor 0.03 -> 0.02 on 2026-12-18 (UI-1a): the composer's field outline moved off the ladder Border onto the
    // visible Outline token, so it no longer counts as a raised fill. Measured 0.0255 on Windows.
    assertTrue(signature.surfaceRatio > 0.02f, "Conversation should render subdued raised surfaces: $signature")
    assertTrue(signature.goldPixels > 35, "Conversation should keep the gold outgoing-message accent: $signature")
    assertTrue(signature.greenPixels > 2, "Conversation should render online presence: $signature")
    assertTrue(signature.brightRatio > 0.006f, "Conversation should contain readable text/icons: $signature")
}

private fun ImageBitmap.conversationVisualSignature(sampleStep: Int = 4): ConversationVisualSignature {
    val pixels = toPixelMap()
    var sampled = 0
    var dark = 0
    var surface = 0
    var gold = 0
    var green = 0
    var bright = 0

    var y = 0
    while (y < pixels.height) {
        var x = 0
        while (x < pixels.width) {
            val color = pixels[x, y]
            val luminance = color.luminanceApprox()

            sampled += 1
            if (luminance < 0.13f) dark += 1
            // Subdued raised surfaces (incoming bubbles use surfaceVariant = SurfaceRaised) and the
            // gold outgoing accent are classified by distance from the live tokens
            // (testsupport/PaletteClassifier, UI-1 plum night): the app bg and plain Surface stay
            // excluded, so this still isolates raised fills, and a palette tune needs no edit here.
            if (PaletteClassifier.isRaisedSurface(color)) surface += 1
            if (PaletteClassifier.isAccent(color)) gold += 1
            if (color.green > 0.62f && color.red < 0.24f && color.blue in 0.22f..0.62f) green += 1
            // Bright = light text/icons or the gold accent (the old #FFC928, lum ~0.79, cleared the 0.74 cut on its own;
            // honey gold #F5B544, lum ~0.73, does not, so it is counted by token distance since UI-1a).
            if (luminance > 0.74f || PaletteClassifier.isAccent(color)) bright += 1

            x += sampleStep
        }
        y += sampleStep
    }

    return ConversationVisualSignature(
        darkRatio = dark.toFloat() / sampled,
        surfaceRatio = surface.toFloat() / sampled,
        goldPixels = gold,
        greenPixels = green,
        brightRatio = bright.toFloat() / sampled,
    )
}

private fun Color.luminanceApprox(): Float = (0.2126f * red) + (0.7152f * green) + (0.0722f * blue)

private data class ConversationVisualSignature(
    val darkRatio: Float,
    val surfaceRatio: Float,
    val goldPixels: Int,
    val greenPixels: Int,
    val brightRatio: Float,
)
