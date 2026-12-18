package com.pynapli.app.profile

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliContentWidth
import com.pynapli.app.design.PynapliFullScreenViewer
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.ChatBubble
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.pynapliIconButtonSize
import com.pynapli.app.design.rememberReducedMotion
import com.pynapli.app.media.rememberCachedImageModel
import kotlinx.coroutines.launch

/** One photo the hero and the viewer share: its URL and the server's stable cache key (null = cache by URL). */
internal data class HeroPhoto(
    val url: String,
    val cacheKey: String?,
)

/** The hero's photos: the profile's photos with their keys, else the single profile photo, else none. */
internal fun heroPhotos(
    photoUrls: List<String>,
    profilePhotoUrl: String?,
    photoCacheKeys: List<String>,
    profilePhotoCacheKey: String?,
): List<HeroPhoto> =
    when {
        photoUrls.isEmpty() -> listOfNotNull(profilePhotoUrl?.let { HeroPhoto(it, profilePhotoCacheKey) })
        photoCacheKeys.size == photoUrls.size -> photoUrls.zip(photoCacheKeys) { url, key -> HeroPhoto(url, key) }
        else -> photoUrls.map { HeroPhoto(it, null) }
    }

/** What the viewer's Message button does; it mirrors the profile's own Message (hidden when that is hidden or off). */
internal enum class ViewerMessageTarget { None, Message, FocusComposer }

internal fun viewerMessageTarget(
    actionMode: ProfileDetailActionMode,
    profileLoaded: Boolean,
    isOwnProfile: Boolean,
    allowGridMessages: Boolean,
    hasComposer: Boolean,
): ViewerMessageTarget =
    when {
        !profileLoaded || isOwnProfile -> ViewerMessageTarget.None
        actionMode == ProfileDetailActionMode.SwipeMatched -> ViewerMessageTarget.Message
        actionMode == ProfileDetailActionMode.SwipeUnmatched -> ViewerMessageTarget.None
        // Grid: Message is disabled (or replaced by Verify to message) when grid messages are off.
        !allowGridMessages -> ViewerMessageTarget.None
        hasComposer -> ViewerMessageTarget.FocusComposer
        else -> ViewerMessageTarget.Message
    }

/** Zoom of the photo on screen: [offset] is the translation from centred, in pixels. */
internal data class PhotoZoom(
    val scale: Float = 1f,
    val offset: Offset = Offset.Zero,
)

/**
 * The viewer's zoom rules, pure so they are testable: scale 1x..4x, pan clamped to the photo's own edges.
 * [content] is the photo as drawn at 1x (ContentScale.Fit, see [fittedSize]); a letterboxed photo can't be
 * panned into its black bands.
 */
internal object PhotoZoomRules {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 4f
    const val DOUBLE_TAP_SCALE = 2.5f

    // A pinch released this close to 1x snaps back, so the pager (which only swipes at exactly 1x) isn't stuck.
    private const val SNAP_TO_FIT_BELOW = 1.05f

    val Reset = PhotoZoom()

    fun clampScale(scale: Float): Float = scale.coerceIn(MIN_SCALE, MAX_SCALE)

    /** The size a photo of [intrinsic] size is drawn at with ContentScale.Fit; the [container] while it is unknown. */
    fun fittedSize(
        intrinsic: Size?,
        container: Size,
    ): Size {
        if (intrinsic == null || !intrinsic.isSpecified || intrinsic.width <= 0f || intrinsic.height <= 0f) return container
        val fit = minOf(container.width / intrinsic.width, container.height / intrinsic.height)
        return Size(intrinsic.width * fit, intrinsic.height * fit)
    }

    /** At [scale] the photo may move by however far its zoomed size overhangs the container, half each way. */
    fun clampOffset(
        offset: Offset,
        scale: Float,
        container: Size,
        content: Size = container,
    ): Offset {
        val maxX = ((content.width * scale - container.width) / 2f).coerceAtLeast(0f)
        val maxY = ((content.height * scale - container.height) / 2f).coerceAtLeast(0f)
        return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
    }

    /** Zooms by [zoomChange] keeping the point under [centroid] still (unspecified = the centre), then pans by [pan]. */
    fun transform(
        current: PhotoZoom,
        container: Size,
        centroid: Offset,
        zoomChange: Float,
        pan: Offset,
        content: Size = container,
    ): PhotoZoom {
        val scale = clampScale(current.scale * zoomChange)
        if (scale == MIN_SCALE) return Reset
        val focus = if (centroid.isSpecified) centroid - Offset(container.width / 2f, container.height / 2f) else Offset.Zero
        val offset = focus + pan - (focus - current.offset) * (scale / current.scale)
        return PhotoZoom(scale, clampOffset(offset, scale, container, content))
    }

    /** Double tap: zoomed in at the tapped point, or back to fit. */
    fun doubleTap(
        current: PhotoZoom,
        container: Size,
        tap: Offset,
        content: Size = container,
    ): PhotoZoom = if (current.scale > MIN_SCALE) Reset else transform(current, container, tap, DOUBLE_TAP_SCALE / current.scale, Offset.Zero, content)

    fun settle(current: PhotoZoom): PhotoZoom = if (current.scale < SNAP_TO_FIT_BELOW) Reset else current
}

internal object ProfilePhotoViewerTags {
    const val VIEWER = "profile-photo-viewer"
    const val MESSAGE = "profile-photo-viewer-message"
}

/**
 * Full-window, screen-protected viewer over the profile's photos (opened by tapping the hero). Pinch,
 * Ctrl+wheel or a double tap zooms; a drag pans while zoomed; at 1x a horizontal swipe changes photo and a
 * downward drag closes. Back, Esc and the close button close it too; Left/Right change photo.
 * [onPageChange] reports every page so the hero follows whatever way the viewer closes.
 * [onMessage] null hides the Message button.
 */
@Composable
internal fun ProfilePhotoViewer(
    photos: List<HeroPhoto>,
    initialPage: Int,
    onPageChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onMessage: (() -> Unit)? = null,
) {
    if (photos.isEmpty()) return
    val reducedMotion = rememberReducedMotion()
    val pagerState = rememberPagerState(initialPage = initialPage.coerceIn(0, photos.lastIndex), pageCount = { photos.size })
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableStateOf(PhotoZoomRules.Reset) }
    var container by remember { mutableStateOf(Size.Zero) }
    // Each photo's own size, once Coil has it: pan stops at the photo's edges, not the screen's.
    var photoSizes by remember { mutableStateOf(emptyMap<Int, Size>()) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val closeDistance = with(LocalDensity.current) { DragToCloseDistance.toPx() }
    val currentOnPageChange by rememberUpdatedState(onPageChange)
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            zoom = PhotoZoomRules.Reset
            currentOnPageChange(page)
        }
    }
    val transformState =
        rememberTransformableState { centroid, zoomChange, pan, _ ->
            val content = PhotoZoomRules.fittedSize(photoSizes[pagerState.currentPage], container)
            zoom = PhotoZoomRules.transform(zoom, container, centroid, zoomChange, pan, content)
        }
    LaunchedEffect(transformState.isTransformInProgress) {
        if (!transformState.isTransformInProgress) zoom = PhotoZoomRules.settle(zoom)
    }
    val fadeIn = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) { if (!reducedMotion) fadeIn.animateTo(1f, tween(FADE_IN_MILLIS)) }
    val focus = remember { FocusRequester() }

    fun step(delta: Int) {
        val target = pagerState.currentPage + delta
        if (target !in photos.indices) return
        scope.launch { if (reducedMotion) pagerState.scrollToPage(target) else pagerState.animateScrollToPage(target) }
    }
    val page = pagerState.currentPage
    val atFit = zoom.scale == PhotoZoomRules.MIN_SCALE

    PynapliFullScreenViewer(onDismiss = onDismiss, secure = true) {
        // Inside the viewer's window, so the node is attached when it asks: Left/Right and Esc work at once.
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = fadeIn.value }
                    .onSizeChanged { container = it.toSize() }
                    .focusRequester(focus)
                    .focusable()
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (event.key) {
                            Key.Escape -> currentOnDismiss()
                            Key.DirectionLeft -> step(-1)
                            Key.DirectionRight -> step(1)
                            else -> return@onKeyEvent false
                        }
                        true
                    }.semantics {
                        customActions =
                            listOfNotNull(
                                CustomAccessibilityAction("Previous photo") {
                                    step(-1)
                                    true
                                }.takeIf { page > 0 },
                                CustomAccessibilityAction("Next photo") {
                                    step(1)
                                    true
                                }.takeIf { page < photos.lastIndex },
                            )
                    }.testTag(ProfilePhotoViewerTags.VIEWER),
        ) {
            HorizontalPager(
                state = pagerState,
                // Swiping between photos only at 1x; zoomed, a one-finger drag pans instead.
                userScrollEnabled = atFit,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .draggable(
                            state = rememberDraggableState { delta -> dragY = (dragY + delta).coerceAtLeast(0f) },
                            orientation = Orientation.Vertical,
                            enabled = atFit,
                            onDragStopped = { if (dragY > closeDistance) currentOnDismiss() else dragY = 0f },
                        ),
            ) { index ->
                val current = index == page
                val pageZoom = if (current) zoom else PhotoZoomRules.Reset
                // Zoom gestures sit inside the pager (on an unscaled box, so points are screen points): they see
                // a pinch before the pager's or the close drag's slop can claim it. At 1x a one-finger drag isn't
                // a pan (canPan), so it falls through to the pager or the close drag.
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .transformable(transformState, canPan = { zoom.scale > PhotoZoomRules.MIN_SCALE }, enabled = current)
                            .then(
                                if (current) {
                                    Modifier.pointerInput(Unit) {
                                        detectTapGestures(onDoubleTap = { tap ->
                                            zoom = PhotoZoomRules.doubleTap(zoom, container, tap, PhotoZoomRules.fittedSize(photoSizes[index], container))
                                        })
                                    }
                                } else {
                                    Modifier
                                },
                            ),
                ) {
                    AsyncImage(
                        model = rememberCachedImageModel(url = photos[index].url, cacheKey = photos[index].cacheKey),
                        contentDescription = "Photo ${index + 1} of ${photos.size}",
                        contentScale = ContentScale.Fit,
                        onSuccess = { success -> photoSizes = photoSizes + (index to success.painter.intrinsicSize) },
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = pageZoom.scale
                                    scaleY = pageZoom.scale
                                    translationX = pageZoom.offset.x
                                    translationY = pageZoom.offset.y + if (current) dragY else 0f
                                },
                    )
                }
            }

            Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                if (photos.size > 1) {
                    Row(
                        modifier =
                            Modifier
                                .align(Alignment.TopStart)
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 64.dp, top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        photos.indices.forEach { index ->
                            Box(
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .height(3.dp)
                                        .clip(PynapliShape.PillShape)
                                        .background(if (index == page) PynapliColors.OnPhotoStroke else PynapliColors.OnPhotoIndicatorInactive),
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier =
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(pynapliIconButtonSize(42.dp))
                            .clip(CircleShape)
                            .background(PynapliColors.OverlayScrim)
                            .handCursor(),
                ) {
                    Icon(imageVector = Icons.Filled.Close, contentDescription = "Close photo", tint = PynapliColors.OnPhotoPrimary)
                }
                if (onMessage != null) {
                    Button(
                        onClick = onMessage,
                        modifier =
                            Modifier
                                .align(Alignment.BottomCenter)
                                .widthIn(max = PynapliContentWidth.Form)
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 18.dp)
                                .handCursor()
                                .testTag(ProfilePhotoViewerTags.MESSAGE),
                    ) {
                        Icon(imageVector = Icons.Filled.ChatBubble, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(text = "Message", modifier = Modifier.padding(start = 6.dp), maxLines = 1)
                    }
                }
            }
        }
    }
}

private val DragToCloseDistance = 120.dp
private const val FADE_IN_MILLIS = 150
