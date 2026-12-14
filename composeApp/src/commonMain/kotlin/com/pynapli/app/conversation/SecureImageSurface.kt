package com.pynapli.app.conversation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest

/**
 * MC-VO: draws a view-once photo from its bytes. iOS hosts it in a secure layer that screenshots and recordings
 * capture as black, and fails closed (draws nothing of the photo) when that layer can't be found; Android relies on
 * the viewer sheet's FLAG_SECURE; web and the desktop dev shell can't protect the screen and draw it plainly (the
 * composer copy says so on web).
 */
@Composable
internal expect fun SecureImageSurface(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier = Modifier,
)

/**
 * The plain drawing: Coil decodes the in-memory bytes with both caches off, so nothing is kept after the viewer
 * closes, and no URL, network fetcher or HTTP cache is ever involved. Coil stays the only image loader.
 */
@Composable
internal fun PlainViewOnceImage(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalPlatformContext.current
    val request =
        remember(context, bytes) {
            ImageRequest
                .Builder(context)
                .data(bytes)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        modifier = modifier.fillMaxSize(),
    )
}
