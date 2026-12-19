package com.pynapli.app.design

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// UI-4: the dialog shell and the confirm dialog built on it. The desktop test window is wider than
// Compact, so these run the keyboard (Medium+) path: the confirm dialog opens with focus on an action.
@OptIn(ExperimentalTestApi::class)
class PynapliDialogTest {
    @Test
    fun confirmDialogShowsTitleBodyAndStacksConfirmSecondaryThenCancel() =
        runComposeUiTest {
            val calls = mutableListOf<String>()
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Unmatch Alex?",
                        body = "Your chat with Alex ends for both of you.",
                        confirmLabel = "Unmatch",
                        onConfirm = { calls += "confirm" },
                        onDismiss = { calls += "dismiss" },
                        secondaryLabel = "Unmatch and report",
                        onSecondary = { calls += "secondary" },
                    )
                }
            }

            onNodeWithText("Unmatch Alex?")
                .assertExists()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            onNodeWithText("Your chat with Alex ends for both of you.").assertExists()
            val confirm = onNodeWithText("Unmatch").getBoundsInRoot()
            val secondary = onNodeWithText("Unmatch and report").getBoundsInRoot()
            val cancel = onNodeWithText("Cancel").getBoundsInRoot()
            assertTrue(confirm.bottom <= secondary.top, "the confirm sits on top")
            assertTrue(secondary.bottom <= cancel.top, "Cancel sits at the bottom")
            assertEquals(confirm.right - confirm.left, cancel.right - cancel.left, "the actions are full width, one per row")
            assertEquals(confirm.right - confirm.left, secondary.right - secondary.left, "the actions are full width, one per row")

            onNodeWithText("Unmatch").performClick()
            onNodeWithText("Unmatch and report").performClick()
            onNodeWithText("Cancel").performClick()
            assertEquals(listOf("confirm", "secondary", "dismiss"), calls)
        }

    @Test
    fun destructiveConfirmIsTheDangerButtonAndCancelIsNeverGold() =
        runComposeUiTest {
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Delete this photo?",
                        body = "It will be removed from your profile.",
                        confirmLabel = "Delete",
                        onConfirm = {},
                        onDismiss = {},
                        destructive = true,
                    )
                }
            }

            assertTrue(onNodeWithText("Delete").captureToImage().fillIs(PynapliColors.Danger), "a destructive confirm is the Danger fill")
            assertTrue(!onNodeWithText("Cancel").captureToImage().fillIs(PynapliColors.Accent), "Cancel is never a gold action (SYS-4)")
        }

    @Test
    fun escapeDismissesAndFocusStartsOnTheConfirm() =
        runComposeUiTest {
            var dismisses = 0
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Log out?",
                        body = "Your account stays active.",
                        confirmLabel = "Log out",
                        onConfirm = {},
                        onDismiss = { dismisses += 1 },
                    )
                }
            }
            waitForIdle()

            onNodeWithText("Log out").assertIsFocused()
            onNodeWithText("Log out").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()

            assertEquals(1, dismisses, "Esc closes the dialog once")
        }

    @Test
    fun aDestructiveDialogStartsFocusOnCancelSoAStrayEnterNeverDeletes() =
        runComposeUiTest {
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Block Alex?",
                        body = "They will not see you.",
                        confirmLabel = "Block",
                        onConfirm = {},
                        onDismiss = {},
                        destructive = true,
                    )
                }
            }
            waitForIdle()

            onNodeWithText("Cancel").assertIsFocused()
        }

    @Test
    fun anIrreversibleNonRedConfirmCanStartFocusOnCancel() =
        runComposeUiTest {
            // The one-time gender change isn't styled red but can't be undone, so it opts in.
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Change your gender to Woman?",
                        body = "You can't change it again in the app.",
                        confirmLabel = "Change",
                        onConfirm = {},
                        onDismiss = {},
                        initialFocusOnCancel = true,
                    )
                }
            }
            waitForIdle()

            onNodeWithText("Cancel").assertIsFocused()
        }

    @Test
    fun aBusyConfirmBlocksADoubleConfirmAndCancel() =
        runComposeUiTest {
            var busy by mutableStateOf(false)
            val calls = mutableListOf<String>()
            setContent {
                PynapliTheme {
                    PynapliConfirmDialog(
                        title = "Block Alex?",
                        body = "They will not see you.",
                        confirmLabel = "Block",
                        onConfirm = {
                            calls += "confirm"
                            busy = true
                        },
                        onDismiss = { calls += "dismiss" },
                        destructive = true,
                        isBusy = busy,
                        secondaryLabel = "Block and report",
                        onSecondary = { calls += "secondary" },
                    )
                }
            }

            onNodeWithText("Block").performClick()
            waitForIdle()
            onNodeWithText("Block")
                .assertIsNotEnabled()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, PYNAPLI_BUTTON_LOADING_STATE))
                .performClick()
            onNodeWithText("Block and report").assertIsNotEnabled().performClick()
            onNodeWithText("Cancel").assertIsNotEnabled().performClick()
            assertEquals(listOf("confirm"), calls, "one confirm; nothing else answers while busy")

            busy = false
            waitForIdle()
            onNodeWithText("Cancel").assertIsEnabled().performClick()
            assertEquals(listOf("confirm", "dismiss"), calls)
        }

    @Test
    fun escapeIsIgnoredWhileTheDialogIsBusy() =
        runComposeUiTest {
            var dismissible by mutableStateOf(false)
            var dismisses = 0
            setContent {
                PynapliTheme {
                    PynapliDialog(onDismiss = { dismisses += 1 }, title = "Saving", dismissible = dismissible) {
                        val focus = remember { FocusRequester() }
                        Box(
                            modifier =
                                Modifier
                                    .size(48.dp)
                                    .focusRequester(focus)
                                    .focusable()
                                    .testTag(FIELD),
                        )
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                }
            }
            waitForIdle()
            onNodeWithTag(FIELD).assertIsFocused()

            onNodeWithTag(FIELD).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(0, dismisses, "a busy dialog stays open on Esc")

            dismissible = true
            waitForIdle()
            onNodeWithTag(FIELD).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(1, dismisses, "once idle, Esc closes it")
        }

    @Test
    fun theShellRendersItsSlotsAndActions() =
        runComposeUiTest {
            var closes = 0
            setContent {
                PynapliTheme {
                    PynapliDialog(
                        onDismiss = {},
                        title = "Lifestyle terms",
                        body = "What the tags mean.",
                        actions = {
                            PynapliButton(text = "Close", onClick = { closes += 1 }, style = PynapliButtonStyle.Secondary)
                        },
                    ) {
                        Text("Soft swap")
                    }
                }
            }

            onNodeWithText("Lifestyle terms").assertExists()
            onNodeWithText("What the tags mean.").assertExists()
            onNodeWithText("Soft swap").assertExists()
            onNodeWithText("Close").performClick()
            assertEquals(1, closes)
        }

    private companion object {
        const val FIELD = "dialog-field"
    }
}

/** True when the pill's fill, sampled at mid-height inside the left padding (clear of the label), is [expected]. */
private fun ImageBitmap.fillIs(expected: Color): Boolean {
    val pixels = toPixelMap()
    val sample = pixels[height / 4, height / 2]
    return PaletteClassifier.distance(sample, expected) < 0.03f
}
