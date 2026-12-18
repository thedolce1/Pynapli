package com.pynapli.app.profile

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.security.CountingScreenSecurity
import com.pynapli.app.security.ProvideScreenSecurity
import com.pynapli.shared.network.dto.PublicProfileDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfilePhotoViewerTest {
    private val card = GridProfileCardUi(id = "u1", displayName = "Maya", online = false, distanceLabel = "2 km")
    private val container = Size(400f, 800f)

    private fun profile(
        photos: Int,
        allowGridMessages: Boolean = true,
    ) = PublicProfileDto(
        userId = "u1",
        displayName = "Maya",
        discoveryStyle = "both",
        photoUrls = (1..photos).map { "https://photos.invalid/$it.jpg" },
        allowGridMessages = allowGridMessages,
        allowFlirts = true,
        allowAlbumRequests = true,
    )

    // --- Zoom rules ---

    @Test
    fun scaleStaysBetweenOneAndFour() {
        assertEquals(4f, PhotoZoomRules.transform(PhotoZoom(), container, Offset.Unspecified, 10f, Offset.Zero).scale)
        assertEquals(PhotoZoomRules.Reset, PhotoZoomRules.transform(PhotoZoom(2f), container, Offset.Unspecified, 0.1f, Offset(50f, 50f)))
        assertEquals(1f, PhotoZoomRules.clampScale(0.5f))
        assertEquals(2.5f, PhotoZoomRules.clampScale(2.5f))
    }

    @Test
    fun panStopsAtTheImageEdges() {
        // At 2x a 400x800 photo has 200 x 400 of extra size each way: half of it on each side.
        assertEquals(Offset(200f, -400f), PhotoZoomRules.clampOffset(Offset(999f, -999f), 2f, container))
        assertEquals(Offset(50f, 60f), PhotoZoomRules.clampOffset(Offset(50f, 60f), 2f, container))
        assertEquals(Offset.Zero, PhotoZoomRules.clampOffset(Offset(80f, 80f), 1f, container))
        val panned = PhotoZoomRules.transform(PhotoZoom(2f), container, Offset.Unspecified, 1f, Offset(5000f, 0f))
        assertEquals(Offset(200f, 0f), panned.offset)
    }

    @Test
    fun aLetterboxedPhotoPansOnlyToItsOwnEdges() {
        // A 4:5 photo fits a 400x800 screen at 400x500, with black bands above and below.
        val fitted = PhotoZoomRules.fittedSize(Size(800f, 1000f), container)
        assertEquals(Size(400f, 500f), fitted)
        // At 2x it is 800x1000: 200 to spare each side, but only (1000 - 800) / 2 = 100 up and down.
        assertEquals(Offset(200f, -100f), PhotoZoomRules.clampOffset(Offset(999f, -999f), 2f, container, fitted))
        // At 1.5x it is 750 tall, shorter than the screen: no vertical pan at all.
        assertEquals(Offset(100f, 0f), PhotoZoomRules.clampOffset(Offset(999f, 999f), 1.5f, container, fitted))
        val panned = PhotoZoomRules.transform(PhotoZoom(2f), container, Offset.Unspecified, 1f, Offset(0f, 5000f), fitted)
        assertEquals(Offset(0f, 100f), panned.offset)
        // Until the photo's size is known it counts as filling the screen.
        assertEquals(container, PhotoZoomRules.fittedSize(null, container))
        assertEquals(container, PhotoZoomRules.fittedSize(Size.Unspecified, container))
    }

    @Test
    fun zoomKeepsThePinchPointStill() {
        // Zooming 2x around (300, 400) (100 right of centre) moves the photo 100 left, so that point stays put.
        val zoomed = PhotoZoomRules.transform(PhotoZoom(), container, Offset(300f, 400f), 2f, Offset.Zero)
        assertEquals(PhotoZoom(2f, Offset(-100f, 0f)), zoomed)
    }

    @Test
    fun doubleTapZoomsInThenResets() {
        val zoomed = PhotoZoomRules.doubleTap(PhotoZoom(), container, Offset(200f, 400f))
        assertEquals(PhotoZoom(PhotoZoomRules.DOUBLE_TAP_SCALE, Offset.Zero), zoomed)
        assertEquals(PhotoZoomRules.Reset, PhotoZoomRules.doubleTap(zoomed, container, Offset(10f, 10f)))
        assertEquals(PhotoZoom(1f, Offset.Zero), PhotoZoomRules.Reset)
        assertEquals(PhotoZoomRules.Reset, PhotoZoomRules.settle(PhotoZoom(1.02f, Offset(3f, 3f))))
        assertEquals(PhotoZoom(1.5f, Offset(3f, 3f)), PhotoZoomRules.settle(PhotoZoom(1.5f, Offset(3f, 3f))))
    }

    @Test
    fun theViewersMessageMirrorsTheProfilesMessage() {
        fun target(
            mode: ProfileDetailActionMode = ProfileDetailActionMode.Grid,
            loaded: Boolean = true,
            own: Boolean = false,
            allow: Boolean = true,
            composer: Boolean = false,
        ) = viewerMessageTarget(mode, loaded, own, allow, composer)
        assertEquals(ViewerMessageTarget.Message, target())
        assertEquals(ViewerMessageTarget.FocusComposer, target(composer = true))
        assertEquals(ViewerMessageTarget.None, target(allow = false))
        assertEquals(ViewerMessageTarget.None, target(allow = false, composer = true))
        assertEquals(ViewerMessageTarget.None, target(loaded = false))
        assertEquals(ViewerMessageTarget.None, target(own = true))
        assertEquals(ViewerMessageTarget.None, target(mode = ProfileDetailActionMode.SwipeUnmatched))
        assertEquals(ViewerMessageTarget.Message, target(mode = ProfileDetailActionMode.SwipeMatched))
    }

    // --- Viewer ---

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.showSheet(
        profile: PublicProfileDto,
        onMessage: () -> Unit = {},
    ) = setContent {
        PynapliTheme(themeMode = "dark") {
            Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                ProfileDetailSheet(
                    state = ProfileDetailUiState(selectedCard = card, profile = profile),
                    onDismiss = {},
                    onMessage = onMessage,
                    onSpark = {},
                    onRequestAlbum = {},
                    onViewPrivateAlbum = {},
                    onHide = {},
                    onBlock = {},
                    onReport = { _, _ -> },
                )
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.assertHeroOn(description: String) = onNodeWithTag(ProfileDetailTags.HERO, useUnmergedTree = true).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description))

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tappingTheHeroOpensTheViewerAndClosingKeepsItsPhoto() =
        runComposeUiTest {
            showSheet(profile(photos = 4))

            assertHeroOn("Photo 1 of 4")
            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertExists()
            onNodeWithContentDescription("Photo 1 of 4").assertExists()
            // Focused on open, so the arrow keys work without a click first.
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertIsFocused()

            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            onNodeWithContentDescription("Photo 2 of 4").assertExists()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).performCustomAccessibilityActionWithLabel("Next photo")
            waitForIdle()
            onNodeWithContentDescription("Photo 3 of 4").assertExists()

            onNodeWithContentDescription("Close photo").performClick()
            waitForIdle()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()
            assertHeroOn("Photo 3 of 4")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun onTheGridPagerTheMiddleThirdOpensAndTheSidesChangePhotos() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ProfileDetailContent(
                            state = ProfileDetailUiState(selectedCard = card, profile = profile(photos = 3)),
                            onDismiss = {},
                            onMessage = {},
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            photosByTap = true,
                        )
                    }
                }
            }

            onNodeWithContentDescription("Next photo").performClick()
            assertHeroOn("Photo 2 of 3")
            onNodeWithContentDescription("Previous photo").performClick()
            assertHeroOn("Photo 1 of 3")
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()

            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertExists()
            onNodeWithContentDescription("Photo 1 of 3").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSinglePhotoOnTheGridPagerStillOpens() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ProfileDetailContent(
                            state = ProfileDetailUiState(selectedCard = card, profile = profile(photos = 1)),
                            onDismiss = {},
                            onMessage = {},
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            photosByTap = true,
                        )
                    }
                }
            }

            onNodeWithTag(ProfileDetailTags.PHOTO_TAP_ZONES).assertDoesNotExist()
            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithContentDescription("Photo 1 of 1").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun closingTheViewerHandsKeyboardFocusBackToTheHost() =
        runComposeUiTest {
            val hostFocus = FocusRequester()
            var closedCalls = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    // Stands in for the Grid pager's focusable surface (its Left/Right/Esc).
                    Box(
                        modifier =
                            Modifier
                                .size(width = 390.dp, height = 844.dp)
                                .focusRequester(hostFocus)
                                .focusable()
                                .testTag("host"),
                    ) {
                        ProfileDetailContent(
                            state = ProfileDetailUiState(selectedCard = card, profile = profile(photos = 2)),
                            onDismiss = {},
                            onMessage = {},
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            photosByTap = true,
                            onPhotoViewerClosed = {
                                closedCalls += 1
                                hostFocus.requestFocus()
                            },
                        )
                    }
                }
            }

            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertIsFocused()
            onNodeWithContentDescription("Close photo").performClick()
            waitForIdle()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()
            assertTrue(closedCalls >= 1, "the hand-back ran")
            onNodeWithTag("host").assertIsFocused()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPinchZoomsAndHoldsTheSwipeUntilADoubleTapResets() =
        runComposeUiTest {
            var page = 0
            var closed = false
            setContent {
                PynapliTheme(themeMode = "dark") {
                    ProfilePhotoViewer(
                        photos = (1..3).map { HeroPhoto("https://photos.invalid/$it.jpg", null) },
                        initialPage = 0,
                        onPageChange = { page = it },
                        onDismiss = { closed = true },
                    )
                }
            }
            val viewer = onNodeWithTag(ProfilePhotoViewerTags.VIEWER)

            // At 1x a swipe changes photo.
            viewer.performTouchInput { swipeLeft() }
            waitForIdle()
            assertEquals(1, page)

            // A sideways pinch zooms (it isn't taken by the pager), and zoomed, a swipe pans instead of paging.
            viewer.performTouchInput {
                pinch(center - Offset(20f, 0f), center - Offset(200f, 0f), center + Offset(20f, 0f), center + Offset(200f, 0f))
            }
            waitForIdle()
            viewer.performTouchInput { swipeLeft() }
            waitForIdle()
            assertEquals(1, page)

            // A double tap goes back to fit, and the swipe pages again.
            viewer.performTouchInput { doubleClick(center) }
            waitForIdle()
            viewer.performTouchInput { swipeLeft() }
            waitForIdle()
            assertEquals(2, page)

            // At 1x a downward drag closes.
            assertFalse(closed)
            viewer.performTouchInput { swipe(center, center + Offset(0f, 500f), durationMillis = 300) }
            waitForIdle()
            assertTrue(closed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theViewerHoldsScreenProtectionOnlyWhileOpen() =
        runComposeUiTest {
            var showing by mutableStateOf(true)
            val security = CountingScreenSecurity { }
            setContent {
                PynapliTheme(themeMode = "dark") {
                    ProvideScreenSecurity(security) {
                        if (showing) {
                            ProfilePhotoViewer(
                                photos = listOf(HeroPhoto("https://photos.invalid/1.jpg", null)),
                                initialPage = 0,
                                onPageChange = {},
                                onDismiss = { showing = false },
                            )
                        }
                    }
                }
            }

            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertExists()
            assertTrue(security.isSecure)

            onNodeWithContentDescription("Close photo").performClick()
            waitForIdle()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()
            assertFalse(security.isSecure)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun noMessageButtonWhenGridMessagesAreOff() =
        runComposeUiTest {
            showSheet(profile(photos = 2, allowGridMessages = false))

            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertExists()
            onNodeWithTag(ProfilePhotoViewerTags.MESSAGE).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun messageClosesTheViewerAndMessages() =
        runComposeUiTest {
            var messages = 0
            showSheet(profile(photos = 2), onMessage = { messages += 1 })

            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.MESSAGE).performClick()
            waitForIdle()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()
            assertEquals(1, messages)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun withTheGridComposerMessageFocusesTheField() =
        runComposeUiTest {
            var messages = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ProfileDetailContent(
                            state = ProfileDetailUiState(selectedCard = card, profile = profile(photos = 2)),
                            onDismiss = {},
                            onMessage = { messages += 1 },
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            composer = ProfileComposerUi("", canSend = false, isSending = false, errorMessage = null, onDraftChange = {}, onSend = {}),
                        )
                    }
                }
            }

            onNodeWithContentDescription(OPEN_PHOTO_LABEL).performClick()
            onNodeWithTag(ProfilePhotoViewerTags.MESSAGE).performClick()
            waitForIdle()
            onNodeWithTag(ProfilePhotoViewerTags.VIEWER).assertDoesNotExist()
            onNodeWithTag(ProfileComposerTags.FIELD).assertIsFocused()
            assertEquals(0, messages)
        }
}
