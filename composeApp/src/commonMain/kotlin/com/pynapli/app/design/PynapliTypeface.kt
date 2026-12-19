package com.pynapli.app.design

import androidx.compose.runtime.Composable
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
 * Manrope as a [FontFamily]. Compose resource fonts are composable to read; on Wasm they load
 * asynchronously, so the web shell holds its boot splash until they are in (see
 * rememberPynapliFontsReady in wasmJsMain).
 */
@Composable
internal fun pynapliFontFamily(): FontFamily = FontFamily(PynapliFontWeights.map { (resource, weight) -> Font(resource, weight) })
