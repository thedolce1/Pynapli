package com.pynapli.app.design

import androidx.compose.ui.text.font.FontWeight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// UI-2 web fallback: the web shell builds Manrope from bytes it fetched itself, and must fall back to
// the default face (never throw) when any file is missing or is not a font.
class PynapliFontBytesTest {
    private fun fontBytes(
        b0: Int,
        b1: Int,
        b2: Int,
        b3: Int,
        size: Int = 4_096,
    ): ByteArray =
        ByteArray(size).also {
            it[0] = b0.toByte()
            it[1] = b1.toByte()
            it[2] = b2.toByte()
            it[3] = b3.toByte()
        }

    private val trueType = fontBytes(0x00, 0x01, 0x00, 0x00)

    // What the site's SPA rewrite returns for a missing file: index.html with a 200.
    private val html = "<!doctype html><html>".padEnd(4_096, ' ').encodeToByteArray()

    private val weights = PynapliFontFiles.map { it.second }

    @Test
    fun recognisesTrueTypeAndOpenTypeHeaders() {
        assertTrue(looksLikeFontFile(trueType))
        assertTrue(looksLikeFontFile(fontBytes('O'.code, 'T'.code, 'T'.code, 'O'.code)))
        assertTrue(looksLikeFontFile(fontBytes('t'.code, 'r'.code, 'u'.code, 'e'.code)))
    }

    @Test
    fun rejectsHtmlEmptyTruncatedAndMissingBodies() {
        assertFalse(looksLikeFontFile(html))
        assertFalse(looksLikeFontFile(null))
        assertFalse(looksLikeFontFile(ByteArray(0)))
        assertFalse(looksLikeFontFile(fontBytes(0x00, 0x01, 0x00, 0x00, size = 16)))
        // WOFF/WOFF2 are not what we ship, and the byte-built Font needs a raw sfnt.
        assertFalse(looksLikeFontFile(fontBytes('w'.code, 'O'.code, 'F'.code, '2'.code)))
    }

    @Test
    fun buildsEveryWeightWhenAllFilesAreFonts() {
        val fonts = brandFontsOrNull(weights, weights.map { trueType }) { _, weight -> weight }
        assertEquals(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold), fonts)
    }

    @Test
    fun fallsBackWhenAnyFileIsMissingOrNotAFont() {
        var built = 0
        val make = { _: ByteArray, weight: FontWeight -> weight.also { built++ } }
        assertNull(brandFontsOrNull(weights, listOf(trueType, null, trueType, trueType), make))
        assertNull(brandFontsOrNull(weights, listOf(trueType, trueType, html, trueType), make))
        assertNull(brandFontsOrNull(weights, listOf(trueType, trueType), make))
        assertNull(brandFontsOrNull(emptyList(), emptyList(), make))
        assertEquals(0, built, "no font is built from a partial or bad set")
    }
}
