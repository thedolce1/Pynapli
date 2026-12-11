package com.pynapli.app.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SEC-3 finding 48: private-album photos and chat photos are never written to Coil's disk cache, so
 * they don't sit on the device after the viewer closes (or after sign-out). They still use the memory
 * cache while the app runs, which [ImageCacheSessionGuard] clears on sign-out and account switch.
 * Public profile photos keep the disk cache (the Grid's instant cold start depends on it).
 */
internal fun privateImageModel(
    context: PlatformContext,
    url: String?,
): Any? =
    url?.let {
        ImageRequest
            .Builder(context)
            .data(it)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }

@Composable
internal fun rememberPrivateImageModel(url: String?): Any? {
    val context = LocalPlatformContext.current
    return remember(context, url) { privateImageModel(context, url) }
}

/**
 * Decides when the image caches must be emptied: when a signed-in account signs out (including
 * account deletion and a dead session) or a different account signs in. A cold start that settles on
 * the same account clears nothing, so the Grid keeps its instant cached first paint.
 */
class ImageCacheSessionGuard {
    private var lastUserId: String? = null
    private var settled = false

    /** True when the caches must be cleared now. */
    fun onSession(
        isChecking: Boolean,
        userId: String?,
    ): Boolean {
        if (isChecking) return false
        val previous = lastUserId
        val firstSettle = !settled
        settled = true
        lastUserId = userId
        val accountLeft = previous != null && previous != userId
        // A cold start with no session: whatever a previous run left on disk belongs to nobody now.
        val coldStartSignedOut = firstSettle && userId == null
        return accountLeft || coldStartSignedOut
    }
}

/** Empties Coil's memory and disk caches (the disk cache off the main thread). */
suspend fun clearImageLoaderCaches(loader: ImageLoader) {
    loader.memoryCache?.clear()
    withContext(Dispatchers.Default) { loader.diskCache?.clear() }
}

/** Wires [ImageCacheSessionGuard] to the app's session state. */
@Composable
internal fun ClearImageCachesOnAccountChange(
    isCheckingSession: Boolean,
    userId: String?,
) {
    val context = LocalPlatformContext.current
    val guard = remember { ImageCacheSessionGuard() }
    LaunchedEffect(isCheckingSession, userId) {
        if (!guard.onSession(isCheckingSession, userId)) return@LaunchedEffect
        val loader = runCatching { SingletonImageLoader.get(context) }.getOrNull() ?: return@LaunchedEffect
        clearImageLoaderCaches(loader)
    }
}
