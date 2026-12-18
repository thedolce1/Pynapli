package com.pynapli.app.testsupport

import androidx.compose.ui.graphics.Color
import com.pynapli.app.design.PynapliColors
import kotlin.math.sqrt

/**
 * Pixel classification for the visual-signature tests, by distance from the live [PynapliColors]
 * tokens rather than by hard-coded channel thresholds.
 *
 * Why: the old classifiers counted "gold" as `red > 0.82 && green > 0.62 && blue < 0.24` and
 * "surface" as a low chroma spread. Honey gold #F5B544 (UI-1, replaced #FFC928) has blue ≈ 0.267,
 * so it counted as zero gold, and the plum ladder carries more chroma than the old near-black.
 * Reading the tokens means a future palette tune moves the classifiers with it; only the ratio
 * thresholds in the tests need recalibrating, never the colour definitions.
 *
 * Distances are Euclidean in sRGB channel space (0..1 per channel). Antialiased edges blend toward
 * the background, so a tight accent match counts fewer edge pixels than the old open-ended box did.
 */
object PaletteClassifier {
    fun distance(
        a: Color,
        b: Color,
    ): Float {
        val red = a.red - b.red
        val green = a.green - b.green
        val blue = a.blue - b.blue
        return sqrt(red * red + green * green + blue * blue)
    }

    /**
     * Tokens an accent-coloured pixel must not be confused with. A pixel is accent only when Accent
     * is its nearest token among Accent and these, so Warning (≈0.09 away) never counts as gold.
     */
    private val accentNeighbours: List<Color> =
        listOf(
            PynapliColors.Warning,
            PynapliColors.Danger,
            PynapliColors.Success,
            PynapliColors.TextPrimary,
            PynapliColors.TextSecondary,
            PynapliColors.OnPhotoPrimary,
            PynapliColors.OnPhotoSecondary,
            PynapliColors.PartnerLilac,
            PynapliColors.PartnerPink,
            PynapliColors.Offline,
        )

    /**
     * Upper bound on the distance from Accent: half the gap to the nearest neighbour other than
     * Warning (≈0.2, close to the old channel box). Warning is left out of the cap on purpose: half
     * of its ≈0.09 gap would only admit near-fully-covered pixels and drop the anti-aliased edges
     * of small gold icons; the nearest-token rule already keeps Warning pixels out.
     */
    val accentTolerance: Float =
        accentNeighbours
            .filter { it != PynapliColors.Warning }
            .minOf { distance(PynapliColors.Accent, it) } / 2f

    fun isAccent(color: Color): Boolean {
        val toAccent = distance(color, PynapliColors.Accent)
        return toAccent < accentTolerance && accentNeighbours.all { toAccent < distance(color, it) }
    }

    /** The dark base ladder, darkest first, plus the border tones that sit just above it. */
    private val baseLadder: List<Color> =
        listOf(
            PynapliColors.Black,
            PynapliColors.Surface,
            PynapliColors.SurfaceRaised,
            PynapliColors.BorderSoft,
            PynapliColors.SurfacePressed,
            PynapliColors.Border,
        )

    /** Base and plain surface: what a "raised" fill must stand apart from. */
    private val baseLevels: Set<Color> = setOf(PynapliColors.Black, PynapliColors.Surface)

    /**
     * How far a pixel may sit from its nearest ladder token and still count as that surface: the
     * widest step in the ladder, so subdued fills between or just past the tokens (gradients, dimmed
     * tiles) still register while photos, text and accents do not.
     */
    private val surfaceTolerance: Float =
        baseLadder.zipWithNext { lower, upper -> distance(lower, upper) }.max()

    /**
     * A subdued raised fill (cards, tiles, incoming bubbles, sheet surfaces): the nearest ladder token
     * is SurfaceRaised or lighter, within [surfaceTolerance]. The app background and plain Surface
     * are excluded, as the old luminance floor excluded them.
     */
    fun isRaisedSurface(color: Color): Boolean {
        val nearest = baseLadder.minBy { distance(color, it) }
        return nearest !in baseLevels && distance(color, nearest) <= surfaceTolerance
    }
}
