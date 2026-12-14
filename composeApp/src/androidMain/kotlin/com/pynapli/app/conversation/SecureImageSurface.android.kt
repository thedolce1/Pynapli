package com.pynapli.app.conversation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** MC-VO: Android: the viewer sheet holds FLAG_SECURE (AndroidScreenSecurity), which covers this window. */
@Composable
internal actual fun SecureImageSurface(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier,
) = PlainViewOnceImage(bytes = bytes, contentDescription = contentDescription, modifier = modifier)
