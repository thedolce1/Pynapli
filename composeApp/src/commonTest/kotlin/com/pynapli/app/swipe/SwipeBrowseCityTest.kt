package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G3-C "Browse a city" on Swipe: the browse token rides on every deck request and on each queued
 * action (so a replay is checked against the destination), an expired token falls back to nearby,
 * and a like refused for another city routes to the Select paywall copy.
 */
class SwipeBrowseCityTest {
    private val card = SwipeCardDto(userId = "maya", displayName = "Maya", rankToken = "rank-1")

    @Test
    fun deckRequestsAndQueuedActionsCarryTheBrowseToken() =
        runTest {
            val repository = BrowseSwipeFakeRepository(deckResult = AppResult.Success(SwipeDeckUi(deckSessionId = "s1", cards = listOf(card))))
            val holder = SwipeStateHolder(repository, browseToken = { "b1.sealed" })

            holder.load()
            holder.pass()

            assertEquals(listOf<String?>("b1.sealed"), repository.deckRequests.map { it.browseToken })
            assertEquals(listOf<String?>("b1.sealed"), repository.submitted.map { it.browseToken })
        }

    @Test
    fun anExpiredBrowseTokenFallsBackToNearby() =
        runTest {
            val repository =
                BrowseSwipeFakeRepository(
                    deckResult = AppResult.Failure(AppError("INVALID_BROWSE_TOKEN", "Browsing that place ended.")),
                )
            var rejected = 0
            val holder = SwipeStateHolder(repository, browseToken = { "b1.old" }, onBrowseTokenRejected = { rejected += 1 })

            holder.load()

            assertEquals(1, rejected)
            assertEquals(null, holder.state.value.errorCode, "the fallback reload replaces this answer quietly")
        }

    @Test
    fun aLikeRefusedForAnotherCitySellsSelect() =
        runTest {
            val repository =
                BrowseSwipeFakeRepository(
                    deckResult = AppResult.Success(SwipeDeckUi(deckSessionId = "s1", cards = listOf(card))),
                    submitResult =
                        AppResult.Failure(
                            AppError(
                                code = "DESTINATION_SELECT_REQUIRED",
                                message = "Messaging, Sparks and likes for people this far away are part of Pynapli Select.",
                                recoverable = false,
                            ),
                        ),
                )
            val holder = SwipeStateHolder(repository, browseToken = { "b1.sealed" })

            holder.load()
            holder.like()

            assertEquals("DESTINATION_SELECT_REQUIRED", holder.state.value.errorCode)
            // S2-2: the browse copy (no place name wired in this test).
            assertEquals("Liking people in another city needs Select", holder.state.value.paywallMessage)
            assertTrue(
                holder.state.value.cards
                    .any { it.userId == "maya" },
                "the refused card comes back",
            )
        }
}

private class BrowseSwipeFakeRepository(
    private val deckResult: AppResult<SwipeDeckUi>,
    private val submitResult: AppResult<MatchDto?> = AppResult.Success(null),
) : SwipeRepository {
    val deckRequests = mutableListOf<SwipeDeckRequestDto>()
    val submitted = mutableListOf<QueuedSwipeAction>()

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> {
        deckRequests += request
        return deckResult
    }

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> {
        submitted += action
        return submitResult
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
