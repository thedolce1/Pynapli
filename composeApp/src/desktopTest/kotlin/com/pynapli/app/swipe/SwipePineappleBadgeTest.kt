package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlin.test.Test

/**
 * S2-3b: a card whose person sent the viewer a Pineapple Like says so openly (badge, and the note when
 * there is one); a card without one, an ordinary liker's included, shows neither.
 */
@OptIn(ExperimentalTestApi::class)
class SwipePineappleBadgeTest {
    private fun card(
        id: String,
        pineappleLike: Boolean,
        pineappleNote: String? = null,
        beyondReach: Boolean = false,
    ) = SwipeCardDto(
        userId = id,
        displayName = "Sam $id",
        displayAge = 31,
        rankToken = "swipe:v1:$id",
        beyondReach = beyondReach,
        pineappleLike = pineappleLike,
        pineappleNote = pineappleNote,
    )

    private fun ComposeUiTest.setDeck(state: SwipeUiState) {
        setContent {
            PynapliTheme(themeMode = "dark") {
                Box(modifier = Modifier.size(width = 400.dp, height = 800.dp)) {
                    SwipeScreenContent(
                        state = state,
                        travelCityName = null,
                        requestedAction = null,
                        distanceUnit = "metric",
                        onOpenFilters = {},
                        onOpenTravel = {},
                        onOpenStore = {},
                        onFilterSelected = {},
                        onRetryDeck = {},
                        onActionConsumed = {},
                        onOpenProfile = {},
                        onLinkedPartnerTap = {},
                        onSwiped = { _, _ -> },
                        onRetryPendingActions = {},
                        onRewind = {},
                        onPass = {},
                        onPineappleLike = {},
                        onLike = {},
                    )
                }
            }
        }
    }

    @Test
    fun aPineappleCardShowsTheBadgeAndItsNote() =
        runComposeUiTest {
            val note = "Loved your travel photos, drinks this weekend?"
            setDeck(SwipeUiState(cards = listOf(card("a", pineappleLike = true, pineappleNote = note))))

            onNodeWithTag(SwipeTestTags.PINEAPPLE_BADGE).assertIsDisplayed()
            onNodeWithContentDescription("Sent you a Pineapple Like").assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.PINEAPPLE_NOTE)
                .assertIsDisplayed()
                .assertTextEquals(note)
        }

    @Test
    fun aPineappleCardWithoutANoteShowsOnlyTheBadge() =
        runComposeUiTest {
            setDeck(SwipeUiState(cards = listOf(card("a", pineappleLike = true))))

            onNodeWithTag(SwipeTestTags.PINEAPPLE_BADGE).assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.PINEAPPLE_NOTE).assertDoesNotExist()
        }

    @Test
    fun anOrdinaryCardShowsNoBadgeAndNoNote() =
        runComposeUiTest {
            // A stray note without the flag is never shown either.
            setDeck(SwipeUiState(cards = listOf(card("a", pineappleLike = false, pineappleNote = "hidden"))))

            onNodeWithTag(SwipeTestTags.PINEAPPLE_BADGE).assertDoesNotExist()
            onNodeWithTag(SwipeTestTags.PINEAPPLE_NOTE).assertDoesNotExist()
        }

    @Test
    fun theBadgeSitsWithTheOtherCardTags() =
        runComposeUiTest {
            // A real pairing: a far Pineapple liker the viewer may need Select to like back. (Never with
            // outsideYourFilters: a relaxed card is never a Pineapple card.)
            setDeck(SwipeUiState(cards = listOf(card("a", pineappleLike = true, beyondReach = true))))

            onNodeWithTag(SwipeTestTags.PINEAPPLE_BADGE).assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.NEEDS_SELECT_PILL).assertIsDisplayed()
        }
}
