package com.pynapli.app.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.pynapli.app.resources.Res
import com.pynapli.app.resources.manrope_bold
import com.pynapli.app.resources.manrope_medium
import com.pynapli.app.resources.manrope_regular
import com.pynapli.app.resources.manrope_semibold
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.FontResource

/*
 * The brand typeface (UI-2, founder 2026-12-18): Manrope, the same face pynapli.com uses, so the
 * app and the site read as one brand. Four static weights cut from Google Fonts' Manrope[wght]
 * (SIL OFL 1.1, licence in composeResources/files/licenses/manrope-OFL.txt), in commonMain
 * resources so every target gets them.
 *
 * Only these four weights exist. Don't ask for Thin/ExtraLight/Light or ExtraBold/Black: font
 * matching would quietly substitute Regular or Bold. Use Normal, Medium, SemiBold or Bold.
 */
internal val PynapliFontWeights: List<Pair<FontResource, FontWeight>> =
    listOf(
        Res.font.manrope_regular to FontWeight.Normal,
        Res.font.manrope_medium to FontWeight.Medium,
        Res.font.manrope_semibold to FontWeight.SemiBold,
        Res.font.manrope_bold to FontWeight.Bold,
    )

/**
 * The same four files as [PynapliFontWeights], as paths for `Res.readBytes` (relative to the
 * module's compose resource directory). The web shell reads the bytes itself (see
 * rememberPynapliWebFontFamily in wasmJsMain); desktopTest checks every path is a real font.
 */
internal val PynapliFontFiles: List<Pair<String, FontWeight>> =
    listOf(
        "font/manrope_regular.ttf" to FontWeight.Normal,
        "font/manrope_medium.ttf" to FontWeight.Medium,
        "font/manrope_semibold.ttf" to FontWeight.SemiBold,
        "font/manrope_bold.ttf" to FontWeight.Bold,
    )

/**
 * A family a shell has already loaded for the theme to use instead of the resource fonts. Only the
 * web shell sets it: there `Font(resource)` fetches over the network, and in Compose Multiplatform
 * 1.11 a failed fetch is an uncaught coroutine exception rather than a fallback, so the web shell
 * loads the bytes itself and always provides a family (Manrope, or [FontFamily.Default] when the
 * files could not be had). Null everywhere else, where resource fonts are local and cannot fail
 * that way.
 */
internal val LocalPynapliLoadedFontFamily: ProvidableCompositionLocal<FontFamily?> = staticCompositionLocalOf { null }

/**
 * Manrope as a [FontFamily]: the shell-loaded family when one is provided (web), otherwise the
 * compose resource fonts (Android, iOS, desktop), which read synchronously from the app bundle.
 */
@Composable
internal fun pynapliFontFamily(): FontFamily =
    LocalPynapliLoadedFontFamily.current
        ?: FontFamily(PynapliFontWeights.map { (resource, weight) -> Font(resource, weight) })

/**
 * True when [bytes] start like a TrueType/OpenType file and are big enough to be one. Guards the
 * web byte loader: the site rewrites every unknown path to index.html with a 200, so a missing or
 * misplaced font arrives as HTML, and a Font built from that would only fail later, during text
 * layout, outside any error handling.
 */
internal fun looksLikeFontFile(bytes: ByteArray?): Boolean {
    if (bytes == null || bytes.size < MIN_FONT_FILE_BYTES) return false
    val tag =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
    return tag == SFNT_TRUETYPE || tag == SFNT_OPENTYPE_CFF || tag == SFNT_APPLE_TRUE
}

/**
 * Every brand weight built with [makeFont], or null unless all of [bytes] (index-aligned with
 * [weights]) look like font files. All or nothing: a family missing some weights would mix
 * Manrope with synthesized or substituted faces, which reads worse than one consistent fallback.
 */
internal fun <F> brandFontsOrNull(
    weights: List<FontWeight>,
    bytes: List<ByteArray?>,
    makeFont: (ByteArray, FontWeight) -> F,
): List<F>? {
    if (weights.isEmpty() || bytes.size != weights.size) return null
    if (!bytes.all(::looksLikeFontFile)) return null
    return weights.mapIndexed { index, weight -> makeFont(bytes[index]!!, weight) }
}

// The smallest real font is far bigger; this only rules out truncated or empty bodies.
private const val MIN_FONT_FILE_BYTES = 1_024
private const val SFNT_TRUETYPE = 0x00010000
private const val SFNT_OPENTYPE_CFF = 0x4F54544F // "OTTO"
private const val SFNT_APPLE_TRUE = 0x74727565 // "true"
