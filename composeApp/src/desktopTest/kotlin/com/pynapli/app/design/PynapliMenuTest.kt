package com.pynapli.app.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** UI-4: PynapliMenu is the token-styled popup menu; its items click, disable and mark destructive ones in Danger. */
@OptIn(ExperimentalTestApi::class)
class PynapliMenuTest {
    @Test
    fun itemsClickAndADisabledItemDoesNot() =
        runComposeUiTest {
            var expanded by mutableStateOf(true)
            val clicked = mutableListOf<String>()
            setContent {
                PynapliTheme {
                    Box {
                        PynapliMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            PynapliMenuItem(
                                text = "Report",
                                onClick = {
                                    clicked += "report"
                                    expanded = false
                                },
                                modifier = Modifier.testTag(REPORT),
                            )
                            PynapliMenuItem(text = "Leaving…", onClick = { clicked += "leave" }, enabled = false, modifier = Modifier.testTag(LEAVE))
                        }
                    }
                }
            }

            onNodeWithTag(LEAVE).assertIsNotEnabled().performClick()
            assertEquals(emptyList<String>(), clicked, "a disabled item ignores clicks")

            onNodeWithTag(REPORT).assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(listOf("report"), clicked)
            onNodeWithTag(REPORT).assertDoesNotExist()
        }

    @Test
    fun aDestructiveItemIsDangerAndAPlainOneIsNot() =
        runComposeUiTest {
            // Items drawn in place (outside the popup) so their pixels can be read reliably, at 3x so a
            // glyph stroke has solid (not anti-aliased) pixels to sample.
            setContent {
                PynapliTheme {
                    CompositionLocalProvider(LocalDensity provides Density(3f)) {
                        Column {
                            PynapliMenuItem(text = "Block", onClick = {}, destructive = true)
                            PynapliMenuItem(text = "Report", onClick = {})
                        }
                    }
                }
            }

            assertTrue(onNodeWithText("Block").captureToImage().hasPixelNear(PynapliColors.Danger), "Block is drawn in Danger")
            assertFalse(onNodeWithText("Report").captureToImage().hasPixelNear(PynapliColors.Danger), "Report is not")
        }

    private companion object {
        const val REPORT = "menu-report"
        const val LEAVE = "menu-leave"
    }
}

/** True when some pixel (a glyph's solid core) is within [tolerance] of [expected]. */
private fun ImageBitmap.hasPixelNear(
    expected: Color,
    tolerance: Float = 0.12f,
): Boolean {
    val pixels = toPixelMap()
    for (x in 0 until width) {
        for (y in 0 until height) {
            if (PaletteClassifier.distance(pixels[x, y], expected) < tolerance) return true
        }
    }
    return false
}
