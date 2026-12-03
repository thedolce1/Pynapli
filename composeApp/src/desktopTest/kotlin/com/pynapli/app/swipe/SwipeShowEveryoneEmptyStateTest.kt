package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** S2-4a: an empty "Matches you" deck that "Everyone" would fill says so and offers "Show everyone". */
@OptIn(ExperimentalTestApi::class)
class SwipeShowEveryoneEmptyStateTest {
    private fun ComposeUiTest.setDeck(
        state: SwipeUiState,
        onShowEveryone: () -> Unit = {},
    ) {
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
                        onShowEveryone = onShowEveryone,
                    )
                }
            }
        }
    }

    @Test
    fun anEmptyMatchesYouDeckThatEveryoneWouldFillOffersShowEveryone() =
        runComposeUiTest {
            var tapped = 0
            setDeck(SwipeUiState(everyoneWouldShowMore = true), onShowEveryone = { tapped += 1 })

            onNodeWithText("Nobody nearby is looking for someone like you yet").assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.EMPTY_SHOW_EVERYONE).assertIsDisplayed().performClick()
            assertEquals(1, tapped)
        }

    @Test
    fun aPlainEmptyDeckKeepsItsWordsAndHasNoShowEveryone() =
        runComposeUiTest {
            setDeck(SwipeUiState())

            onNodeWithText("You've seen everyone nearby").assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.EMPTY_SHOW_EVERYONE).assertDoesNotExist()
        }

    @Test
    fun anEveryoneDeckNeverOffersShowEveryoneAgain() =
        runComposeUiTest {
            setDeck(SwipeUiState(everyoneWouldShowMore = true, swipeFilters = SwipeFilters(showEveryone = true)))

            onNodeWithTag(SwipeTestTags.EMPTY_SHOW_EVERYONE).assertDoesNotExist()
        }
}
