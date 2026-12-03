package com.pynapli.app.profile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.grid.GridProfileCardUi
import kotlin.test.Test

/**
 * S2-3b: the profile opened from a Pineapple card says "Sent you a Pineapple Like", with the full note
 * when there is one; without the flag the sheet shows neither, a stray note included.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileDetailPineappleLikeTest {
    private val card = GridProfileCardUi(id = "u1", displayName = "Maya", online = false, distanceLabel = "2 km")

    private fun ComposeUiTest.setSheet(
        pineappleLike: Boolean,
        pineappleNote: String?,
    ) {
        setContent {
            PynapliTheme(themeMode = "dark") {
                Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                    ProfileDetailSheet(
                        state = ProfileDetailUiState(selectedCard = card),
                        onDismiss = {},
                        onMessage = {},
                        onSpark = {},
                        onRequestAlbum = {},
                        onViewPrivateAlbum = {},
                        onHide = {},
                        onBlock = {},
                        onReport = { _, _ -> },
                        actionMode = ProfileDetailActionMode.SwipeUnmatched,
                        pineappleLike = pineappleLike,
                        pineappleNote = pineappleNote,
                    )
                }
            }
        }
    }

    @Test
    fun aPineappleLikeWithANoteShowsTheHeaderAndTheFullNote() =
        runComposeUiTest {
            val note = "Loved your travel photos, drinks this weekend? We are in town until Sunday night."
            setSheet(pineappleLike = true, pineappleNote = note)

            onNodeWithTag(PROFILE_PINEAPPLE_LIKE_TAG, useUnmergedTree = true).assertExists()
            onNodeWithText("Sent you a Pineapple Like").assertExists()
            onNodeWithTag(PROFILE_PINEAPPLE_NOTE_TAG, useUnmergedTree = true).assertTextEquals(note)
        }

    @Test
    fun aPineappleLikeWithoutANoteStillShowsTheHeader() =
        runComposeUiTest {
            setSheet(pineappleLike = true, pineappleNote = null)

            onNodeWithTag(PROFILE_PINEAPPLE_LIKE_TAG, useUnmergedTree = true).assertExists()
            onNodeWithText("Sent you a Pineapple Like").assertExists()
            onNodeWithTag(PROFILE_PINEAPPLE_NOTE_TAG, useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun noPineappleLikeShowsNothing() =
        runComposeUiTest {
            setSheet(pineappleLike = false, pineappleNote = "stray")

            onNodeWithTag(PROFILE_PINEAPPLE_LIKE_TAG, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(PROFILE_PINEAPPLE_NOTE_TAG, useUnmergedTree = true).assertDoesNotExist()
        }
}
