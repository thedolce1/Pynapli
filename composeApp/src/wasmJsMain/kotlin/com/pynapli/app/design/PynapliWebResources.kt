package com.pynapli.app.design

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.configureWebResources
import org.jetbrains.compose.resources.preloadFont

/**
 * Serves compose resources (the Manrope fonts, the map style, sign-in logos) from the site root.
 * The library's default mapping is relative to the page, so a deep link such as /messages/{id}
 * would fetch /messages/composeResources/... and get index.html back. Absolute for the same reason
 * index.html loads /pynapli.js absolutely. Call once, before ComposeViewport.
 */
@OptIn(ExperimentalResourceApi::class)
fun configurePynapliWebResources() {
    configureWebResources { resourcePathMapping { path -> "/$path" } }
}

/**
 * True once every Manrope weight has downloaded (UI-2). On Wasm, compose resource fonts load
 * asynchronously, so a frame drawn before this would use the fallback face and then visibly swap.
 * The web shell draws nothing and keeps its boot splash up until this turns true (with a timeout,
 * so a font that never arrives degrades to the fallback face instead of a stuck splash).
 * preloadFont goes through the same Font(resource) cache the theme reads, so the theme's family
 * resolves straight away afterwards.
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun rememberPynapliFontsReady(): Boolean {
    val loaded = PynapliFontWeights.map { (resource, weight) -> preloadFont(resource, weight).value }
    return loaded.all { it != null }
}
