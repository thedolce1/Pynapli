package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlin.test.Test

/** S2-2: the Swipe deck says up front that some people here need Select to like, as the Grid does. */
@OptIn(ExperimentalTestApi::class)
class SwipeReachNoteTest {
    private fun card(
        id: String,
        beyondReach: Boolean,
    ) = SwipeCardDto(userId = id, displayName = "Sam $id", displayAge = 31, rankToken = "swipe:v1:$id", beyondReach = beyondReach)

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
    fun aDeckWithBeyondReachCardsShowsTheReachLine() =
        runComposeUiTest {
            setDeck(SwipeUiState(cards = listOf(card("a", beyondReach = false), card("b", beyondReach = true)), contactReachMeters = 100_000))

            onNodeWithTag(SwipeTestTags.CONTACT_REACH_NOTE)
                .assertIsDisplayed()
                .assertTextEquals("Liking people farther than 100 km away needs Select")
        }

    @Test
    fun theReachUpsellRowSellsSelect() =
        runComposeUiTest {
            setDeck(
                SwipeUiState(
                    cards = listOf(card("b", beyondReach = true)),
                    contactReachMeters = 100_000,
                    paywallMessage = "Liking people this far away needs Select",
                    errorCode = DESTINATION_SELECT_REQUIRED,
                ),
            )

            onNodeWithText("Liking people this far away needs Select").assertIsDisplayed()
            onNodeWithText("Get Select").assertIsDisplayed()
        }

    @Test
    fun noLineWhenEveryoneIsWithinReach() =
        runComposeUiTest {
            setDeck(SwipeUiState(cards = listOf(card("a", beyondReach = false)), contactReachMeters = 100_000))

            onNodeWithTag(SwipeTestTags.CONTACT_REACH_NOTE).assertDoesNotExist()
        }
}
