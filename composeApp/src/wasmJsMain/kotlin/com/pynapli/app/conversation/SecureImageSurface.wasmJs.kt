package com.pynapli.app.conversation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** MC-VO: A browser can't block screenshots; the composer copy says so. Compose draws to a canvas, so there is no <img> to save. */
@Composable
internal actual fun SecureImageSurface(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier,
) = PlainViewOnceImage(bytes = bytes, contentDescription = contentDescription, modifier = modifier)
