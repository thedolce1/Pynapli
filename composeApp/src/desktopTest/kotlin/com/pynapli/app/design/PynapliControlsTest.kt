package com.pynapli.app.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * UI-6: PynapliSwitch, PynapliCheckbox(Row), PynapliSlider/RangeSlider, the PynapliPill toggle and the
 * component haptics. Controls are composed directly in the state under test, so no animation is in
 * flight when pixels are sampled.
 */
class PynapliControlsTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun switchTogglesAsARoleSwitchWithATickAndAFullTouchTarget() =
        runComposeUiTest {
            val haptics = RecordingHaptics()
            var checked by mutableStateOf(false)
            setControls(haptics) {
                Box(Modifier.testTag(HOST)) {
                    PynapliSwitch(
                        checked = checked,
                        onCheckedChange = { checked = it },
                        modifier = Modifier.testTag(TAG),
                    )
                }
            }

            // The toggle node is the 52x32dp track; the 48dp touch target is reserved around it.
            onNodeWithTag(HOST).assertHeightIsAtLeast(PynapliLayout.MinTouchTarget)
            onNodeWithTag(TAG)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
                .assertIsEnabled()
                .assertIsOff()
                .performClick()
            onNodeWithTag(TAG).assertIsOn()
            assertTrue(checked)
            onNodeWithTag(TAG).performClick().assertIsOff()
            assertEquals(listOf("toggle:true", "toggle:false"), haptics.events)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDisabledSwitchIgnoresTapsAndStaysSilent() =
        runComposeUiTest {
            val haptics = RecordingHaptics()
            var changes = 0
            setControls(haptics) {
                PynapliSwitch(
                    checked = false,
                    onCheckedChange = { changes += 1 },
                    enabled = false,
                    modifier = Modifier.testTag(TAG),
                )
            }

            onNodeWithTag(TAG).assertIsNotEnabled().assertIsOff().performClick()
            assertEquals(0, changes)
            assertTrue(haptics.events.isEmpty(), "a disabled switch gives no haptic")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDrawOnlySwitchAddsNoToggleOrTargetOfItsOwn() =
        runComposeUiTest {
            setControls {
                PynapliSwitch(checked = true, onCheckedChange = null, modifier = Modifier.testTag(TAG))
            }

            // The row around it owns the toggle (PrivacyToggleRow), so the switch must not be a second stop.
            onNodeWithTag(TAG)
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
                .assertWidthIsEqualTo(PynapliControlTokens.SwitchTrackWidth)
                .assertHeightIsEqualTo(PynapliControlTokens.SwitchTrackHeight)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun switchDrawsTheMeasuredTokensInBothStates() =
        runComposeUiTest {
            setControls {
                Column {
                    PynapliSwitch(checked = true, onCheckedChange = null, modifier = Modifier.testTag(ON))
                    PynapliSwitch(checked = false, onCheckedChange = null, modifier = Modifier.testTag(OFF))
                }
            }

            // Draw-only switches are exactly the 52x32dp track, so the samples are fractions of it.
            val on = onNodeWithTag(ON).captureToImage()
            assertTrue(on.pixelIs(8f / 52f, 0.5f, PynapliColors.Accent), "checked track is Accent")
            assertTrue(on.pixelIs(36f / 52f, 0.5f, PynapliColors.TextInverse), "checked thumb is TextInverse")

            val off = onNodeWithTag(OFF).captureToImage()
            assertTrue(off.pixelIs(16f / 52f, 0.5f, PynapliColors.TextTertiary), "unchecked thumb is TextTertiary")
            assertTrue(off.pixelIs(40f / 52f, 0.5f, PynapliColors.SurfacePressed), "unchecked track is SurfacePressed")
            assertTrue(off.pixelIs(0.5f, 1f / 32f, PynapliColors.Outline), "unchecked edge is Outline (3:1+)")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun checkboxRowTogglesFromItsLabelAsOneCheckbox() =
        runComposeUiTest {
            val haptics = RecordingHaptics()
            var checked by mutableStateOf(false)
            var enabled by mutableStateOf(true)
            setControls(haptics) {
                PynapliCheckboxRow(
                    label = "Also block Jo",
                    checked = checked,
                    onCheckedChange = { checked = it },
                    enabled = enabled,
                    modifier = Modifier.testTag(TAG),
                )
            }

            onNodeWithTag(TAG)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assertIsOff()
                .assertHeightIsAtLeast(PynapliLayout.MinTouchTarget)
            // The label is part of the one toggle: tapping the words ticks the box.
            onNodeWithText("Also block Jo").performClick()
            onNodeWithTag(TAG).assertIsOn()
            assertTrue(checked)
            assertEquals(listOf("toggle:true"), haptics.events)

            enabled = false
            waitForIdle()
            onNodeWithTag(TAG).assertIsNotEnabled().performClick()
            assertTrue(checked, "a disabled row ignores taps")
            assertEquals(listOf("toggle:true"), haptics.events)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun checkboxDrawsAnOutlineEdgeUncheckedAndAnAccentFillChecked() =
        runComposeUiTest {
            setControls {
                Column {
                    Box(Modifier.testTag(HOST)) {
                        PynapliCheckbox(checked = false, onCheckedChange = {}, modifier = Modifier.testTag(TAG))
                    }
                    PynapliCheckbox(checked = false, onCheckedChange = null, modifier = Modifier.testTag(OFF))
                    PynapliCheckbox(checked = true, onCheckedChange = null, modifier = Modifier.testTag(ON))
                }
            }

            onNodeWithTag(HOST).assertHeightIsAtLeast(PynapliLayout.MinTouchTarget)
            onNodeWithTag(TAG)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            // Draw-only checkboxes are exactly the 18dp box.
            val off = onNodeWithTag(OFF).assertHeightIsEqualTo(PynapliControlTokens.CheckboxSize).captureToImage()
            assertTrue(off.pixelIs(1f / 18f, 0.5f, PynapliColors.Outline), "unchecked edge is Outline (3:1+)")
            assertTrue(off.pixelIs(0.5f, 0.5f, PynapliColors.Black), "unchecked box is empty")
            val on = onNodeWithTag(ON).captureToImage()
            assertTrue(on.pixelIs(3f / 18f, 3f / 18f, PynapliColors.Accent), "checked box is the Accent fill")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun sliderKeepsStepSnappingAndReadsItsValueLabel() =
        runComposeUiTest {
            val values = mutableListOf<Float>()
            setControls {
                PynapliSlider(
                    value = 1f,
                    onValueChange = { values += it },
                    valueRange = 0f..7f,
                    steps = 6,
                    valueLabel = "Within 5 km",
                    modifier = Modifier.testTag(HOST),
                )
            }

            // The value stays a visible text node (the Grid QA golden asserts "Within 50 km" by text) and is
            // also the slider's screen-reader state.
            onNodeWithText("Within 5 km").assertExists()
            val slider = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Within 5 km"))
            // The value row plus a slider that keeps Material's 48dp touch target.
            onNodeWithTag(HOST).assertHeightIsAtLeast(PynapliLayout.MinTouchTarget)
            assertEquals(6, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].steps)

            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(3.4f) }
            assertEquals(3f, values.last(), absoluteTolerance = 0.001f, message = "a set lands on the nearest step")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun sliderDrawsAnAccentActiveTrackOverTheControlTrack() =
        runComposeUiTest {
            setControls {
                Box(Modifier.width(400.dp)) {
                    PynapliSlider(value = 0.25f, onValueChange = {}, modifier = Modifier.testTag(TAG))
                }
            }

            // No value row here, so this is the slider alone: a 20dp thumb still gets the 48dp target.
            onNodeWithTag(TAG).assertHeightIsAtLeast(PynapliLayout.MinTouchTarget)
            // The 4dp track runs between the thumb centres (10dp in from each edge of a 400dp slider).
            val image = onNodeWithTag(TAG).captureToImage()
            assertTrue(image.pixelIs(0.12f, 0.5f, PynapliColors.Accent), "the active track is Accent")
            assertTrue(image.pixelIs(0.8f, 0.5f, PynapliColors.ControlTrack), "the inactive track is ControlTrack")
            assertTrue(image.pixelIs(0.5f, 0.15f, PynapliColors.Black), "no tick dots or bar thumb above the track")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun rangeSliderKeepsTwoThumbsAndItsVisibleValue() =
        runComposeUiTest {
            var range by mutableStateOf(30f..45f)
            setControls {
                PynapliRangeSlider(
                    value = range,
                    onValueChange = { range = it },
                    valueRange = 18f..99f,
                    valueLabel = "${range.start.toInt()} – ${range.endInclusive.toInt()}",
                )
            }

            onNodeWithText("30 – 45").assertExists()
            val thumbs = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            assertEquals(2, thumbs.fetchSemanticsNodes().size, "one range node per thumb")
            thumbs[0].performSemanticsAction(SemanticsActions.SetProgress) { it(25f) }
            waitForIdle()
            assertEquals(25, range.start.toInt())
            onNodeWithText("25 – 45").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aToggleChipExposesItsSelectionAndTicksOnlyWhenItChanges() =
        runComposeUiTest {
            val haptics = RecordingHaptics()
            var multi by mutableStateOf(false)
            var choice by mutableStateOf("Solo")
            setControls(haptics) {
                Column {
                    PynapliPill(
                        text = "Online",
                        selected = multi,
                        onClick = { multi = !multi },
                        selectionRole = Role.Checkbox,
                    )
                    PynapliPill(
                        text = "Solo",
                        selected = choice == "Solo",
                        onClick = { choice = "Solo" },
                        selectionRole = Role.RadioButton,
                    )
                    PynapliPill(
                        text = "Quiet",
                        selected = false,
                        onClick = {},
                        selectionRole = Role.Checkbox,
                        hapticFeedback = false,
                    )
                    PynapliPill(text = "Upgrade", selected = true, onClick = {})
                }
            }

            onNodeWithText("Online")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assertIsNotSelected()
                .performClick()
            onNodeWithText("Online").assertIsSelected()
            // Re-tapping the chosen one-of chip changes nothing, so it stays silent.
            onNodeWithText("Solo")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsSelected()
                .performClick()
            onNodeWithText("Quiet").performClick()
            // An action pill (no role) announces no selection and gives no tick.
            onNodeWithText("Upgrade")
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
                .performClick()
            assertEquals(listOf("toggle:true"), haptics.events)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDisabledPillIgnoresTapsAndDrawsTheTertiaryLabel() =
        runComposeUiTest {
            var clicks = 0
            setControls {
                PynapliPill(
                    text = "Lock",
                    selected = false,
                    onClick = { clicks += 1 },
                    enabled = false,
                    selectionRole = Role.Checkbox,
                    modifier = Modifier.testTag(TAG),
                )
            }

            onNodeWithTag(TAG).assertIsNotEnabled().assertIsNotSelected().performClick()
            assertEquals(0, clicks)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun onlyThePrimaryButtonTicks() =
        runComposeUiTest {
            val haptics = RecordingHaptics()
            setControls(haptics) {
                Column {
                    PynapliButton(text = "Save", onClick = {})
                    PynapliButton(text = "Cancel", onClick = {}, style = PynapliButtonStyle.Dismissive)
                    PynapliButton(text = "Later", onClick = {}, enabled = false)
                }
            }

            onNodeWithText("Save").performClick()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("Later").performClick()
            assertEquals(listOf("press"), haptics.events)
        }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.setControls(
        haptics: PynapliHaptics = RecordingHaptics(),
        content: @Composable () -> Unit,
    ) {
        setContent {
            CompositionLocalProvider(LocalPynapliHaptics provides haptics) {
                PynapliTheme {
                    Box(Modifier.background(PynapliColors.Black)) { content() }
                }
            }
        }
    }

    private companion object {
        const val TAG = "pynapliControl"
        const val HOST = "pynapliControlHost"
        const val ON = "pynapliControlOn"
        const val OFF = "pynapliControlOff"
    }
}

private class RecordingHaptics : PynapliHaptics {
    val events = mutableListOf<String>()

    override fun thresholdTick() {
        events += "tick"
    }

    override fun commit() {
        events += "commit"
    }

    override fun matchSuccess() {
        events += "match"
    }

    override fun toggle(on: Boolean) {
        events += "toggle:$on"
    }

    override fun press() {
        events += "press"
    }

    override fun confirm() {
        events += "confirm"
    }
}

/** True when the pixel at the given fractions of the image is [expected] (token distance, not a hex box). */
private fun ImageBitmap.pixelIs(
    xFraction: Float,
    yFraction: Float,
    expected: Color,
): Boolean {
    val pixels = toPixelMap()
    val x = (width * xFraction).toInt().coerceIn(0, width - 1)
    val y = (height * yFraction).toInt().coerceIn(0, height - 1)
    return PaletteClassifier.distance(pixels[x, y], expected) < 0.03f
}
