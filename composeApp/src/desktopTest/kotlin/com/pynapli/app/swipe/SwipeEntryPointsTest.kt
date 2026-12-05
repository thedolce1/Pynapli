package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.boost.BoostRepository
import com.pynapli.app.boost.BoostStateHolder
import com.pynapli.app.boost.BoostStatus
import com.pynapli.app.boost.GridBoostControl
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** S2-6b: Swipe's Likes You and Boost entries (phone width) and the empty deck's "Browse the Grid". */
@OptIn(ExperimentalTestApi::class)
class SwipeEntryPointsTest {
    private fun ComposeUiTest.setSwipe(
        state: SwipeUiState,
        likesYouCount: Int = 0,
        onOpenLikesYou: (() -> Unit)? = null,
        boostControl: (@Composable () -> Unit)? = null,
        onBrowseGrid: (() -> Unit)? = null,
        onUseBoost: (() -> Unit)? = null,
    ) {
        setContent {
            PynapliTheme(themeMode = "dark") {
                // A 360 dp phone: the entries must fit beside the chips.
                Box(modifier = Modifier.size(width = 360.dp, height = 800.dp)) {
                    SwipeScreenContent(
                        state = state,
                        travelCityName = null,
                        requestedAction = null,
                        distanceUnit = "metric",
                        onOpenFilters = {},
                        onOpenTravel = {},
                        onOpenStore = {},
                        onOpenPsync = {},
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
                        likesYouCount = likesYouCount,
                        onOpenLikesYou = onOpenLikesYou,
                        boostControl = boostControl,
                        onBrowseGrid = onBrowseGrid,
                        onUseBoost = onUseBoost,
                    )
                }
            }
        }
    }

    private val deck = SwipeUiState(cards = listOf(SwipeCardDto(userId = "t-1", displayName = "Maya", rankToken = "swipe:test:t-1")))

    @Test
    fun likesYouShowsTheUnseenCountAndOpensLikesYou() =
        runComposeUiTest {
            var opened = 0
            setSwipe(deck, likesYouCount = 3, onOpenLikesYou = { opened += 1 })

            onNodeWithContentDescription("Likes You, 3 new likes").assertIsDisplayed().performClick()
            assertEquals(1, opened)
            // The header's text actions are still there beside it.
            onNodeWithText("Travel").assertIsDisplayed()
            onNodeWithText("Filters").assertIsDisplayed()
            onNodeWithText("For You").assertIsDisplayed()
        }

    @Test
    fun likesYouWithNothingNewStillOpens() =
        runComposeUiTest {
            var opened = 0
            setSwipe(deck, onOpenLikesYou = { opened += 1 })

            onNodeWithContentDescription("Likes You").assertIsDisplayed().performClick()
            assertEquals(1, opened)
        }

    @Test
    fun theSharedBoostControlShowsOnSwipeAndOpensTheBoostSheet() =
        runComposeUiTest {
            val boost = BoostStateHolder(FixedBoostRepository(available = 2))
            setSwipe(
                deck,
                onOpenLikesYou = {},
                boostControl = { GridBoostControl(stateHolder = boost, onGetBoost = {}) },
            )

            waitUntil(timeoutMillis = 5_000) { boost.state.value.loaded }
            onNodeWithContentDescription("Boost: 2 available").assertIsDisplayed().performClick()
            assertTrue(boost.state.value.sheetVisible)
        }

    @Test
    fun anEmptyDeckOffersTheGridAndABoostWhenOneIsReady() =
        runComposeUiTest {
            var grid = 0
            var boost = 0
            setSwipe(SwipeUiState(), onBrowseGrid = { grid += 1 }, onUseBoost = { boost += 1 })

            onNodeWithTag(SwipeTestTags.EMPTY_BROWSE_GRID).assertIsDisplayed()
            onNodeWithText(BROWSE_GRID_LABEL).performClick()
            assertEquals(1, grid)
            onNodeWithTag(SwipeTestTags.EMPTY_USE_BOOST).assertIsDisplayed().performClick()
            assertEquals(1, boost)
            onNodeWithTag(SwipeTestTags.EMPTY_CHECK_AGAIN).assertIsDisplayed()
        }

    @Test
    fun anEmptyDeckWithNoBoostReadyOffersNone() =
        runComposeUiTest {
            setSwipe(SwipeUiState(), onBrowseGrid = {})

            onNodeWithTag(SwipeTestTags.EMPTY_USE_BOOST).assertDoesNotExist()
            onNodeWithTag(SwipeTestTags.EMPTY_WIDEN_FILTERS).assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.EMPTY_TRAVEL).assertIsDisplayed()
        }
}

private class FixedBoostRepository(
    private val available: Int,
) : BoostRepository {
    override suspend fun loadStatus(): AppResult<BoostStatus> = AppResult.Success(BoostStatus(available = available, activeEndsAt = null))

    override suspend fun activate(): AppResult<BoostActivationDto> = AppResult.Failure(AppError("NOT_IN_TEST", "Not used in this test."))
}
