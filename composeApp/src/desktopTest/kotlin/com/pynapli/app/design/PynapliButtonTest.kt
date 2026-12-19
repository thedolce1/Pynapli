package com.pynapli.app.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Refresh
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** UI-3: PynapliButton is the app's one button: styles, sizes, loading and disabled states. */
class PynapliButtonTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun loadingKeepsTheSizeBlocksClicksAndSaysLoading() =
        runComposeUiTest {
            var loading by mutableStateOf(false)
            var clicks = 0
            setContent {
                PynapliTheme {
                    Box(Modifier.testTag(HOST)) {
                        PynapliButton(text = "Sign in", onClick = { clicks += 1 }, isLoading = loading)
                    }
                }
            }

            val idle = onNodeWithTag(HOST).getBoundsInRoot()
            val idleButton = onNodeWithText("Sign in").getBoundsInRoot()
            onNodeWithText("Sign in").assertIsEnabled().performClick()
            assertEquals(1, clicks)

            loading = true
            waitForIdle()

            val busy = onNodeWithTag(HOST).getBoundsInRoot()
            val busyButton = onNodeWithText("Sign in").getBoundsInRoot()
            assertEquals(idle.right - idle.left, busy.right - busy.left, "the button keeps its width while loading")
            assertEquals(idle.bottom - idle.top, busy.bottom - busy.top, "the button keeps its height while loading")
            assertEquals(idleButton.right - idleButton.left, busyButton.right - busyButton.left, "the pill keeps its width while loading")
            assertEquals(idleButton.bottom - idleButton.top, busyButton.bottom - busyButton.top, "the pill keeps its height while loading")
            onNodeWithText("Sign in")
                .assertIsNotEnabled()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, PYNAPLI_BUTTON_LOADING_STATE))
                .performClick()
            assertEquals(1, clicks, "a loading button ignores clicks")
            // Loading is "busy", not "unavailable": the primary keeps its gold fill.
            assertTrue(onNodeWithText("Sign in").captureToImage().fillIs(PynapliColors.Accent), "a loading primary keeps its fill")

            loading = false
            waitForIdle()
            onNodeWithText("Sign in")
                .assertIsEnabled()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
                .performClick()
            assertEquals(2, clicks, "clicks work again once loading ends")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun disabledBlocksClicksAndDrawsTheDisabledTokens() =
        runComposeUiTest {
            var clicks = 0
            setContent {
                PynapliTheme {
                    PynapliButton(text = "Next", onClick = { clicks += 1 }, enabled = false)
                }
            }

            onNodeWithText("Next").assertIsNotEnabled().performClick()
            assertEquals(0, clicks, "a disabled button ignores clicks")
            assertTrue(onNodeWithText("Next").captureToImage().fillIs(PynapliColors.SurfacePressed), "disabled fill is the pressed surface, not faded gold")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun everyStyleRendersAsAnEnabledButtonAtTheLargeHeight() =
        runComposeUiTest {
            val clicked = mutableListOf<PynapliButtonStyle>()
            setContent {
                PynapliTheme {
                    Column {
                        PynapliButtonStyle.entries.forEach { style ->
                            PynapliButton(
                                text = style.name,
                                onClick = { clicked += style },
                                style = style,
                                leadingIcon = if (style == PynapliButtonStyle.Secondary) Icons.Filled.Refresh else null,
                            )
                        }
                    }
                }
            }

            // Colours first: a click can leave hover/focus state layers on the clicked button.
            assertTrue(onNodeWithText("Primary").captureToImage().fillIs(PynapliColors.Accent), "Primary is the honey gold fill")
            assertTrue(
                onNodeWithText("Destructive").captureToImage().fillIs(PynapliColors.Danger),
                "Destructive is the Danger fill (TextInverse on it is 6.1:1)",
            )
            assertTrue(
                !onNodeWithText("Secondary").captureToImage().fillIs(PynapliColors.Accent) &&
                    !onNodeWithText("Text").captureToImage().fillIs(PynapliColors.Accent) &&
                    !onNodeWithText("Dismissive").captureToImage().fillIs(PynapliColors.Accent),
                "only Primary is gold",
            )

            PynapliButtonStyle.entries.forEach { style ->
                onNodeWithText(style.name)
                    .assertIsEnabled()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    .assertHeightIsEqualTo(PynapliButtonTokens.LargeHeight)
                    .performClick()
            }
            assertEquals(PynapliButtonStyle.entries.toList(), clicked)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun compactIsThirtySixDpButKeepsAFortyEightDpTouchTarget() =
        runComposeUiTest {
            var clicks = 0
            setContent {
                PynapliTheme {
                    Box(Modifier.testTag(HOST)) {
                        PynapliButton(
                            text = "Approve",
                            onClick = { clicks += 1 },
                            style = PynapliButtonStyle.Secondary,
                            size = PynapliButtonSize.Compact,
                        )
                    }
                }
            }

            onNodeWithText("Approve").assertHeightIsEqualTo(PynapliButtonTokens.CompactHeight)
            onNodeWithTag(HOST).assertHeightIsAtLeast(48.dp)
            onNodeWithText("Approve").performClick()
            assertEquals(1, clicks)
        }

    private companion object {
        const val HOST = "pynapliButtonHost"
    }
}

/**
 * True when the pill's fill, sampled at mid-height inside the left padding (clear of the label and
 * the anti-aliased edge), is [expected].
 */
private fun ImageBitmap.fillIs(expected: Color): Boolean {
    val pixels = toPixelMap()
    val sample = pixels[height / 4, height / 2]
    return PaletteClassifier.distance(sample, expected) < 0.03f
}
