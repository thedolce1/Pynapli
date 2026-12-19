package com.pynapli.app.design

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** UI-5: PynapliTextField is the app's one text input: label above, states, semantics, password toggle. */
class PynapliTextFieldTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theLabelSitsAboveTheFieldAndIsItsAccessibleName() =
        runComposeUiTest {
            var value by mutableStateOf("")
            setContent {
                PynapliTheme {
                    PynapliTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = "Email",
                        placeholder = "you@example.com",
                        singleLine = true,
                        modifier = Modifier.width(320.dp).testTag(FIELD),
                    )
                }
            }

            // One node: the editable field carries the label (what screen readers and the QA scripts read)
            // and the caller's testTag.
            onNode(hasSetTextAction() and hasText("Email")).assertExists()
            onNodeWithTag(FIELD).assert(hasSetTextAction()).assert(hasText("Email"))

            val label = onNodeWithText("Email", useUnmergedTree = true).getBoundsInRoot()
            val placeholder = onNodeWithText("you@example.com", useUnmergedTree = true).getBoundsInRoot()
            assertTrue(label.bottom <= placeholder.top, "the label is above the field, not floating inside it")
            onNodeWithTag(FIELD).assertHeightIsAtLeast(PynapliTextFieldTokens.MinHeight)

            onNodeWithTag(FIELD).performTextInput("me@pynapli.local")
            assertEquals("me@pynapli.local", value, "typing updates the value")
            onNode(hasSetTextAction() and hasText("me@pynapli.local")).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anErrorShowsItsTextAndSetsErrorSemantics() =
        runComposeUiTest {
            var error by mutableStateOf<String?>(null)
            setContent {
                PynapliTheme {
                    Column {
                        PynapliTextField(
                            value = "nope",
                            onValueChange = {},
                            label = "Email",
                            supportingText = "The one you sign in with",
                            errorText = error,
                            modifier = Modifier.testTag(FIELD),
                        )
                        PynapliTextField(
                            value = "x".repeat(5),
                            onValueChange = {},
                            label = "Note",
                            isError = true,
                            counter = "5/4",
                            modifier = Modifier.testTag(OTHER),
                        )
                    }
                }
            }

            onNodeWithTag(FIELD).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
            onNodeWithText("The one you sign in with", useUnmergedTree = true).assertExists()

            error = "Enter a valid email"
            waitForIdle()
            onNodeWithTag(FIELD).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Enter a valid email"))
            // The error replaces the supporting text under the field.
            onNodeWithText("Enter a valid email", useUnmergedTree = true).assertExists()
            onNodeWithText("The one you sign in with", useUnmergedTree = true).assertDoesNotExist()

            // isError with no message still announces an error, and the counter stays visible.
            onNodeWithTag(OTHER).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, PYNAPLI_TEXT_FIELD_DEFAULT_ERROR))
            onNodeWithText("5/4", useUnmergedTree = true).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun thePasswordToggleFlipsVisibilityAndSaysWhatItDoes() =
        runComposeUiTest {
            var value by mutableStateOf("")
            setContent {
                PynapliTheme {
                    PynapliPasswordTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = "Password",
                        modifier = Modifier.width(320.dp).testTag(FIELD),
                    )
                }
            }

            onNodeWithTag(FIELD).performTextInput("hunter22")
            assertEquals("hunter22", value)
            onNodeWithTag(FIELD).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))

            onNodeWithContentDescription("Show password").assertHasClickAction().performClick()
            waitForIdle()
            onNodeWithContentDescription("Hide password").assertExists()
            // Compose keeps the field's Password semantics after the mask is lifted (stock Material password
            // fields do the same); the conservative outcome: screen readers still treat it as a password.

            onNodeWithContentDescription("Hide password").performClick()
            waitForIdle()
            onNodeWithContentDescription("Show password").assertExists()
            onNodeWithTag(FIELD).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            assertEquals("hunter22", value, "toggling never edits the value")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDisabledFieldIgnoresInput() =
        runComposeUiTest {
            var value by mutableStateOf("kept")
            setContent {
                PynapliTheme {
                    PynapliTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = "Type DELETE",
                        enabled = false,
                        modifier = Modifier.width(320.dp).testTag(FIELD),
                    )
                }
            }

            onNodeWithTag(FIELD).assertIsNotEnabled()
            onNodeWithTag(FIELD).performClick()
            // A disabled field takes no focus, so text input either fails or is dropped.
            runCatching { onNodeWithTag(FIELD).performTextInput("DELETE") }
            assertEquals("kept", value, "a disabled field ignores input")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theBorderTurnsAccentOnFocus() =
        runComposeUiTest {
            setContent {
                PynapliTheme {
                    // No label or supporting row, so the node is exactly the bordered box.
                    PynapliTextField(
                        value = "",
                        onValueChange = {},
                        placeholder = "Name this filter",
                        singleLine = true,
                        modifier = Modifier.width(240.dp).testTag(FIELD),
                    )
                }
            }

            assertTrue(!onNodeWithTag(FIELD).captureToImage().topEdgeIs(PynapliColors.Accent), "an idle field is not gold")

            onNodeWithTag(FIELD).performClick()
            waitForIdle()
            onNodeWithTag(FIELD).assertIsFocused()
            assertTrue(onNodeWithTag(FIELD).captureToImage().topEdgeIs(PynapliColors.Accent), "a focused field has an Accent border")
        }

    private companion object {
        const val FIELD = "pynapliTextField"
        const val OTHER = "pynapliTextFieldOther"
    }
}

/** True when the top border, sampled mid-width in its first two pixel rows (clear of the corners), is [expected]. */
private fun ImageBitmap.topEdgeIs(expected: Color): Boolean {
    val pixels = toPixelMap()
    return (0..1).any { y -> PaletteClassifier.distance(pixels[width / 2, y], expected) < 0.1f }
}
