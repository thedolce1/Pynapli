package com.pynapli.app.conversation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** MC-VO: The dev-only desktop shell can't protect the screen. */
@Composable
internal actual fun SecureImageSurface(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier,
) = PlainViewOnceImage(bytes = bytes, contentDescription = contentDescription, modifier = modifier)
