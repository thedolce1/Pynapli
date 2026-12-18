package com.pynapli.app.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.security.CountingScreenSecurity
import com.pynapli.app.security.ProvideScreenSecurity
import com.pynapli.app.security.ScreenSecurity
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.MessageDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** MC-VO: the view-once bubble table, the composer chip copy, and the viewer's screen protection. */
class ViewOnceInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theBubbleReadsByWhoIsLookingAndOnlyAnUnopenedReceivedPhotoOpens() =
        runComposeUiTest {
            val opened = mutableListOf<String>()
            val state =
                threadState(
                    viewOnce(messageId = "in-new", senderUserId = "mira", opened = false),
                    viewOnce(messageId = "in-opened", senderUserId = "mira", opened = true),
                    viewOnce(messageId = "out-sent", senderUserId = "viewer", opened = false),
                    viewOnce(messageId = "out-opened", senderUserId = "viewer", opened = true),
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
                            viewOnceCallbacks = ViewOnceCallbacks(onOpen = { opened += it }),
                        )
                    }
                }
            }

            onNodeWithText("View-once photo · Tap to view").assertExists()
            onNodeWithText("Opened").assertExists()
            onNodeWithText("View-once photo · Sent").assertExists()
            onNodeWithText("View-once photo · Opened").assertExists()

            onNodeWithTag(ViewOnceTestTags.bubble("in-opened"), useUnmergedTree = true).performClick()
            onNodeWithTag(ViewOnceTestTags.bubble("out-sent"), useUnmergedTree = true).performClick()
            onNodeWithTag(ViewOnceTestTags.bubble("out-opened"), useUnmergedTree = true).performClick()
            assertEquals(emptyList(), opened)

            onNodeWithTag(ViewOnceTestTags.bubble("in-new")).performClick()
            assertEquals(listOf("in-new"), opened)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theComposerChipSaysWhetherScreenshotsAreBlocked() =
        runComposeUiTest {
            var pending by mutableStateOf(false)
            val security = FixedCaptureSecurity(blocksCapture = true)
            setContent {
                PynapliTheme(themeMode = "dark") {
                    ProvideScreenSecurity(security) {
                        Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                            ConversationScreen(
                                state = threadState().copy(pendingPhotoViewOnce = pending),
                                onBack = {},
                                onDraftChanged = {},
                                onSend = {},
                                onLoadOlder = {},
                                viewOnceCallbacks = ViewOnceCallbacks(onPendingChange = { pending = it }),
                            )
                        }
                    }
                }
            }

            onNodeWithTag(ViewOnceTestTags.helper).assertDoesNotExist()
            onNodeWithTag(ViewOnceTestTags.toggle).performClick()
            assertTrue(pending)
            onNodeWithText("Opens once for 10 seconds. Screenshots are blocked.").assertExists()
        }

    @Test
    fun aBrowserSaysItCannotBlockScreenshots() {
        assertEquals("Opens once for 10 seconds. Browsers can't block screenshots.", viewOnceHelperText(blocksCapture = false))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theViewerHoldsScreenProtectionOnlyWhileShown() =
        runComposeUiTest {
            var showing by mutableStateOf(true)
            val security = CountingScreenSecurity { }
            setContent {
                PynapliTheme(themeMode = "dark") {
                    ProvideScreenSecurity(security) {
                        if (showing) {
                            ViewOnceViewer(
                                viewer = ViewOnceViewerState(messageId = "in-new", phase = ViewOncePhase.Loading),
                                onDismiss = { showing = false },
                            )
                        }
                    }
                }
            }

            onNodeWithTag(ViewOnceTestTags.viewer).assertExists()
            assertTrue(security.isSecure)

            showing = false
            waitForIdle()
            assertFalse(security.isSecure)
        }
}

private class FixedCaptureSecurity(
    override val blocksCapture: Boolean,
) : ScreenSecurity {
    override fun acquire() = Unit

    override fun release() = Unit
}

private fun threadState(vararg messages: MessageDto): ConversationUiState =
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
                messages = messages.toList(),
            ),
    )

private fun viewOnce(
    messageId: String,
    senderUserId: String,
    opened: Boolean,
): MessageDto =
    MessageDto(
        messageId = messageId,
        conversationId = "conversation-1",
        senderUserId = senderUserId,
        body = "",
        createdAt = "2026-04-24T18:02:00Z",
        status = "visible",
        deliveryStatus = "sent",
        mediaAssetId = "asset-$messageId",
        mediaContentType = "image/jpeg",
        viewOnce = true,
        viewOnceOpened = opened,
    )
