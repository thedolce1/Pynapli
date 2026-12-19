package com.pynapli.app.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import com.pynapli.app.resources.Res
import com.pynapli.shared.core.result.runCatchingCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.configureWebResources

/**
 * Serves compose resources (the Manrope fonts, the map style, sign-in logos) from the site root:
 * `/composeResources/com.pynapli.app.resources/...`. The library's default mapping is relative to
 * the page, so a deep link such as /messages/{id} would fetch /messages/composeResources/... and get
 * index.html back. Absolute for the same reason index.html loads /pynapli.js absolutely. Call once,
 * before ComposeViewport. sw.js precaches the four font files at those exact paths.
 */
@OptIn(ExperimentalResourceApi::class)
fun configurePynapliWebResources() {
    configureWebResources { resourcePathMapping { path -> "/$path" } }
}

/**
 * The brand family for the web shell (UI-2): null while the four Manrope files download, then
 * Manrope, or [FontFamily.Default] if any file could not be had (offline with nothing cached, a
 * failed fetch, or HTML served in a font's place). Never throws.
 *
 * Why not `Font(resource)` as on the other targets: on Wasm in Compose Multiplatform 1.11 that
 * fetches over the network inside the composition without an error handler, so a failed fetch is
 * an uncaught coroutine exception, not a fallback face (preloadFont goes the same way). Here the
 * bytes are read with [runCatchingCancellable], checked to be font files, and only then turned
 * into fonts, which are local from that point on.
 *
 * The shell hands the result to [ProvidePynapliWebFontFamily] and draws nothing (index.html keeps
 * its boot splash up) until it is non-null or its own wait runs out.
 */
@Composable
fun rememberPynapliWebFontFamily(): FontFamily? {
    val family by produceState<FontFamily?>(initialValue = null) { value = loadPynapliWebFontFamily() }
    return family
}

/**
 * Makes [family] the one every [PynapliTheme] below uses, so the theme never reads compose resource
 * fonts on the web. The web shell must wrap everything it composes in this; pass
 * [FontFamily.Default] while giving up on Manrope.
 */
@Composable
fun ProvidePynapliWebFontFamily(
    family: FontFamily,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalPynapliLoadedFontFamily provides family, content = content)
}

private suspend fun loadPynapliWebFontFamily(): FontFamily {
    val bytes =
        coroutineScope {
            PynapliFontFiles
                .map { (path, _) -> async { runCatchingCancellable { Res.readBytes(path) }.getOrNull() } }
                .awaitAll()
        }
    val fonts =
        brandFontsOrNull(PynapliFontFiles.map { it.second }, bytes) { data, weight ->
            Font(identity = "pynapli-manrope-${weight.weight}", data = data, weight = weight)
        }
    return fonts?.let { runCatchingCancellable { FontFamily(it) }.getOrNull() } ?: FontFamily.Default
}
