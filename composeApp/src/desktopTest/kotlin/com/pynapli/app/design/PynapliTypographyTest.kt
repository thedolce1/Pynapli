package com.pynapli.app.design

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.isUnspecified
import com.pynapli.app.resources.Res
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// UI-2: every type role runs in the brand face (Manrope) at one of the four weights we ship.
class PynapliTypographyTest {
    private val shippedWeights = setOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)

    private fun Typography.allStyles(): List<Pair<String, TextStyle>> =
        listOf(
            "displayLarge" to displayLarge,
            "displayMedium" to displayMedium,
            "displaySmall" to displaySmall,
            "headlineLarge" to headlineLarge,
            "headlineMedium" to headlineMedium,
            "headlineSmall" to headlineSmall,
            "titleLarge" to titleLarge,
            "titleMedium" to titleMedium,
            "titleSmall" to titleSmall,
            "bodyLarge" to bodyLarge,
            "bodyMedium" to bodyMedium,
            "bodySmall" to bodySmall,
            "labelLarge" to labelLarge,
            "labelMedium" to labelMedium,
            "labelSmall" to labelSmall,
        )

    @Test
    fun everyRoleUsesTheGivenFamilyAShippedWeightAndNoNegativeTracking() {
        val family = FontFamily.Cursive // any sentinel: the point is that no role keeps its own family
        for ((name, style) in pynapliTypography(family).allStyles()) {
            assertSame(family, style.fontFamily, "$name uses the brand family")
            assertTrue(style.fontWeight in shippedWeights, "$name weight ${style.fontWeight} is one Manrope ships")
            assertTrue(
                style.letterSpacing.isUnspecified || style.letterSpacing.value >= 0f,
                "$name has no negative letter spacing (DESIGN_SPEC)",
            )
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun themeTypographyIsManropeForBodyAndTitle() =
        runComposeUiTest {
            var typography: Typography? = null
            setContent { PynapliTheme { typography = MaterialTheme.typography } }
            waitForIdle()

            val theme = assertNotNull(typography)
            val family = theme.bodyMedium.fontFamily
            assertTrue(family is FontListFontFamily, "the brand family is a bundled font list, not a system generic")
            assertEquals(shippedWeights, family.fonts.map { it.weight }.toSet(), "the four Manrope weights")
            for (style in listOf(theme.bodyLarge, theme.bodySmall, theme.titleLarge, theme.titleMedium, theme.titleSmall)) {
                assertEquals(family, style.fontFamily)
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aShellLoadedFamilyReplacesTheResourceFonts() =
        runComposeUiTest {
            // The web shell provides the family it loaded from bytes (or FontFamily.Default when it
            // could not), so the theme must use it rather than reading resource fonts itself.
            val provided = FontFamily.Monospace
            var typography: Typography? = null
            setContent {
                CompositionLocalProvider(LocalPynapliLoadedFontFamily provides provided) {
                    PynapliTheme { typography = MaterialTheme.typography }
                }
            }
            waitForIdle()

            val theme = assertNotNull(typography)
            assertSame(provided, theme.bodyMedium.fontFamily)
            assertSame(provided, theme.titleLarge.fontFamily)
        }

    @Test
    fun everyWebFontPathIsAShippedFontFileInWeightOrder() =
        runTest {
            // The web loader reads these paths itself; a typo would quietly drop web to the fallback face.
            assertEquals(PynapliFontWeights.map { it.second }, PynapliFontFiles.map { it.second })
            for ((path, weight) in PynapliFontFiles) {
                assertTrue(looksLikeFontFile(Res.readBytes(path)), "$path ($weight) is a TrueType file")
            }
        }
}
