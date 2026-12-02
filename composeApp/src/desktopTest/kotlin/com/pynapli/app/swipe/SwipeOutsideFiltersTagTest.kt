package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlin.test.Test

/** S2-3: a card the server dealt by relaxing a soft filter says so, quietly; other cards don't. */
@OptIn(ExperimentalTestApi::class)
class SwipeOutsideFiltersTagTest {
    private fun card(
        id: String,
        outsideYourFilters: Boolean,
        beyondReach: Boolean = false,
    ) = SwipeCardDto(
        userId = id,
        displayName = "Sam $id",
        displayAge = 31,
        rankToken = "swipe:v1:$id",
        beyondReach = beyondReach,
        outsideYourFilters = outsideYourFilters,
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
    fun aRelaxedCardShowsTheOutsideYourFiltersTag() =
        runComposeUiTest {
            setDeck(SwipeUiState(cards = listOf(card("a", outsideYourFilters = true))))

            onNodeWithTag(SwipeTestTags.OUTSIDE_FILTERS_TAG)
                .assertIsDisplayed()
                .assertTextEquals("Outside your filters")
        }

    @Test
    fun aCardInsideTheFiltersShowsNoTag() =
        runComposeUiTest {
            setDeck(SwipeUiState(cards = listOf(card("a", outsideYourFilters = false))))

            onNodeWithTag(SwipeTestTags.OUTSIDE_FILTERS_TAG).assertDoesNotExist()
        }

    @Test
    fun theTagSitsWithTheNeedsSelectHint() =
        runComposeUiTest {
            setDeck(
                SwipeUiState(
                    cards = listOf(card("a", outsideYourFilters = true, beyondReach = true)),
                    contactReachMeters = 100_000,
                ),
            )

            onNodeWithTag(SwipeTestTags.OUTSIDE_FILTERS_TAG).assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.NEEDS_SELECT_PILL).assertIsDisplayed()
        }
}
