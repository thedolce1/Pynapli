package com.pynapli.app.grid

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.conversation.SampleConversationRepository
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.app.profile.SamplePublicProfileRepository
import com.pynapli.app.testsupport.PaletteClassifier
import kotlin.test.Test
import kotlin.test.assertTrue

class GridScreenVisualRegressionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun gridScreenKeepsPremiumDarkVisualSignature() =
        runComposeUiTest {
            val cards = visualRegressionCards()
            val gridStateHolder = GridStateHolder(StaticGridVisualRepository(cards))
            val profileDetailStateHolder = ProfileDetailStateHolder(SamplePublicProfileRepository())
            val gridState = LazyGridState()

            setContent {
                PynapliTheme {
                    Box(
                        modifier =
                            Modifier
                                .size(width = 390.dp, height = 844.dp)
                                .testTag(GRID_VISUAL_ROOT_TAG),
                    ) {
                        GridScreen(
                            stateHolder = gridStateHolder,
                            profileDetailStateHolder = profileDetailStateHolder,
                            conversationStateHolder = ConversationStateHolder(SampleConversationRepository()),
                            profileImageUrl = null,
                            gridState = gridState,
                        )
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { gridStateHolder.state.value.cards.size == cards.size }
            waitForIdle()

            onNodeWithTag(GRID_VISUAL_ROOT_TAG)
                .captureToImage()
                .assertGridVisualSignature(label = "initial grid")

            onNodeWithTag(GridFilterTags.OPEN_SHEET).performClick()
            waitForIdle()

            onNodeWithTag(GRID_VISUAL_ROOT_TAG)
                .captureToImage()
                .assertFilterSheetVisualSignature()
        }
}

private const val GRID_VISUAL_ROOT_TAG = "grid-visual-root"

private fun visualRegressionCards(): List<GridProfileCardUi> =
    (0 until 54).map { index ->
        GridProfileCardUi(
            id = "visual-card-$index",
            displayName =
                when (index % 6) {
                    0 -> "Maya"
                    1 -> "Alex"
                    2 -> "Noa"
                    3 -> "Sage"
                    4 -> "Rae"
                    else -> "Quinn"
                },
            online = index % 2 == 0,
            distanceLabel = "${index + 1} km",
            linkedPartner =
                if (index % 5 == 0) {
                    GridLinkedPartnerUi(
                        userId = "partner-$index",
                        displayName = "Partner $index",
                    )
                } else {
                    null
                },
            linkedPartnerTone = LinkedPartnerTone.entries[index % LinkedPartnerTone.entries.size],
            distanceMeters = (index + 1) * 1_000,
        )
    }

private class StaticGridVisualRepository(
    private val cards: List<GridProfileCardUi>,
) : GridFeedRepository {
    override suspend fun loadGrid(
        filters: GridFilters,
        cursor: String?,
    ): GridFeedUi = GridFeedUi(cards = cards)
}

private fun ImageBitmap.assertGridVisualSignature(label: String) {
    val signature = visualSignature()

    assertTrue(signature.darkRatio > 0.20f, "$label should keep a black-background base: $signature")
    // Combined dark + subdued-surface coverage. Threshold recalibrated 2026-05-31 when the
    // palette was refined to the design handoff (PynapliColors): the raised surface dropped from
    // #1A1A1A (lum 0.10, which fell in BOTH the dark <0.13 and sheetSurface 0.09-0.22 bands and
    // was double-counted) to the then raised surface (lum ~0.086, counted once as dark). The
    // screen is just as subdued; the sum shrank only because the band overlap shrank. 0.52 still asserts a
    // majority-dark premium surface.
    assertTrue(signature.darkRatio + signature.sheetSurfaceRatio > 0.52f, "$label should remain predominantly dark/subdued: $signature")
    // Recalibrated 2026-11-24 (plan G11): no-photo tiles are one neutral raised surface with a
    // silhouette instead of a coloured gradient picked by list position, so the old mid-tone
    // "tone block" check (> 0.25) no longer applies. The tiles now register in the subdued-surface
    // band (SurfaceRaised); their top halves (above the bottom scrim) must still cover a visible
    // share.
    assertTrue(signature.sheetSurfaceRatio > 0.15f, "$label should contain visible neutral Grid tiles: $signature")
    assertTrue(signature.brightRatio > 0.006f, "$label should contain legible light text/icons: $signature")
    // Threshold lowered 8 -> 4 (Grid handoff refinement): the per-tile online dot shrank from 8dp
    // to a compact, photo-first 7dp, so fewer green pixels register at this sample step. Lowered
    // again 4 -> 1 on 2026-06-22 (Phase 4): the new density/context strip under the quick-filter row
    // pushes the grid down ~one strip height, so the fixed 390x844 capture samples one fewer row of
    // online dots. >1 still asserts presence dots render across the online cards.
    assertTrue(signature.onlineGreenPixels > 1, "$label should render online indicators: $signature")
    // Gold threshold lowered 5 -> 2 on 2026-06-01 (slice 1.2): the quick-filter row moved from
    // solid-gold AssistChips to restrained PynapliPills (accent border + small leading icon, no
    // gold fill) per FRONTEND_DESIGN_DIRECTION_SPEC ("gold should be a premium accent, not the
    // whole brand"). On the initial grid with no active filter, gold survives only as the two
    // leading filter-pill icons. The accent is still present, just no longer a loud fill.
    assertTrue(signature.goldPixels > 2, "$label should retain the Pynapli gold accent: $signature")
}

private fun ImageBitmap.assertFilterSheetVisualSignature() {
    val signature = visualSignature()

    assertTrue(signature.darkRatio > 0.50f, "filter sheet should preserve dark premium surface: $signature")
    // The desktop test window is wide, so Filters opens as a side panel that lies mostly outside this
    // 390 dp capture; what the band sees is the scrim-dimmed Grid behind it. Since Section 2 (plan G11)
    // no-photo tiles are a neutral silhouette instead of a bright gradient, and they dim to near-black,
    // so the surface share fell (0.048 measured on Windows). The gold, bright and dark checks below
    // still prove the sheet renders; this one guards against the overlay disappearing entirely.
    // Floor 0.02 -> 0.012 on 2026-12-18 (UI-1a): surfaces are matched by distance to the plum ladder tokens
    // (PaletteClassifier) instead of a luminance band, so anti-aliased edges no longer count. Measured 0.0175 on Windows.
    assertTrue(signature.sheetSurfaceRatio > 0.012f, "filter sheet should render a visible subdued surface: $signature")
    assertTrue(signature.goldPixels > 50, "filter sheet should keep primary action/accent visible: $signature")
    // Floor 0.012 -> 0.005 on 2026-12-19 (UI-6): bright counts Accent pixels too, and the Pynapli slider's 4dp track
    // replaced Material's 16dp one, so less gold reaches this band. Measured 0.0068 on Windows.
    assertTrue(signature.brightRatio > 0.005f, "filter sheet should contain readable controls: $signature")
}

private fun ImageBitmap.visualSignature(sampleStep: Int = 4): VisualSignature {
    val pixels = toPixelMap()
    var sampled = 0
    var dark = 0
    var midTone = 0
    var bright = 0
    var onlineGreen = 0
    var gold = 0
    var sheetSurface = 0

    var y = 0
    while (y < pixels.height) {
        var x = 0
        while (x < pixels.width) {
            val color = pixels[x, y]
            val red = color.red
            val green = color.green
            val blue = color.blue
            val luminance = color.luminanceApprox()

            sampled += 1
            if (luminance < 0.13f) dark += 1
            if (luminance in 0.16f..0.56f && maxOf(red, green, blue) - minOf(red, green, blue) > 0.08f) {
                midTone += 1
            }
            // Bright = light text/icons or the gold accent (the old #FFC928, lum ~0.79, cleared the 0.74 cut on its own;
            // honey gold #F5B544, lum ~0.73, does not, so it is counted by token distance since UI-1a).
            if (luminance > 0.74f || PaletteClassifier.isAccent(color)) bright += 1
            if (green > 0.62f && red < 0.24f && blue in 0.22f..0.62f) onlineGreen += 1
            // Accent and subdued-surface pixels are classified by distance from the live tokens
            // (testsupport/PaletteClassifier, UI-1 plum night), so a palette tune needs no edit here.
            if (PaletteClassifier.isAccent(color)) gold += 1
            if (PaletteClassifier.isRaisedSurface(color)) sheetSurface += 1

            x += sampleStep
        }
        y += sampleStep
    }

    return VisualSignature(
        sampledPixels = sampled,
        darkRatio = dark.toFloat() / sampled,
        midToneRatio = midTone.toFloat() / sampled,
        brightRatio = bright.toFloat() / sampled,
        onlineGreenPixels = onlineGreen,
        goldPixels = gold,
        sheetSurfaceRatio = sheetSurface.toFloat() / sampled,
    )
}

private fun Color.luminanceApprox(): Float = (0.2126f * red) + (0.7152f * green) + (0.0722f * blue)

private data class VisualSignature(
    val sampledPixels: Int,
    val darkRatio: Float,
    val midToneRatio: Float,
    val brightRatio: Float,
    val onlineGreenPixels: Int,
    val goldPixels: Int,
    val sheetSurfaceRatio: Float,
)
