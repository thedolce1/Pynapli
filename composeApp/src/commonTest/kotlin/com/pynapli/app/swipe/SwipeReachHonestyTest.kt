package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-2 Swipe reach honesty, founder decision 2026-12-02 ("try it, match if mutual"): a card the server
 * marked `beyondReach` only says "needs Select"; its Like and Pineapple Like ARE sent (the server
 * records them when there is a tie). A refusal (DESTINATION_SELECT_REQUIRED, or the far-attempt cap's
 * RATE_LIMITED on such a card) re-stacks the card and opens the Select upsell with the home or browse
 * copy, and the next like on that card in this deck upsells without a request. Pass stays free, and the
 * deck line says the reach before any swipe.
 */
class SwipeReachHonestyTest {
    private val far = SwipeCardDto(userId = "far", displayName = "Far", rankToken = "rank-far", beyondReach = true)
    private val near = SwipeCardDto(userId = "near", displayName = "Near", rankToken = "rank-near")

    private val selectRequired: AppResult<MatchDto?> =
        AppResult.Failure(AppError(DESTINATION_SELECT_REQUIRED, "Messaging, Sparks and likes for people this far away are part of Pynapli Select.", recoverable = false))

    // The client maps HTTP 429 to a recoverable error.
    private val rateLimited: AppResult<MatchDto?> = AppResult.Failure(AppError(RATE_LIMITED, "Too many requests.", recoverable = true))

    private fun deck(vararg cards: SwipeCardDto) = AppResult.Success(SwipeDeckUi(deckSessionId = "s1", cards = cards.toList(), contactReachMeters = 100_000))

    @Test
    fun aLikeOnABeyondReachCardIsSent() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            assertEquals(listOf("far" to SwipeAction.LIKE), repository.submitted.map { it.card.userId to it.action })
            assertEquals(
                "near",
                holder.state.value.topCard
                    ?.userId,
            )
            assertNull(holder.state.value.paywallMessage)
            assertTrue(
                holder.state.value.reachRefusedUserIds
                    .isEmpty(),
            )
        }

    @Test
    fun aPineappleLikeOnABeyondReachCardIsSent() =
        runTest {
            val repository = ReachFakeRepository(deck(far))
            val holder = SwipeStateHolder(repository)
            holder.load()

            assertFalse(holder.stopLikeAfterReachRefusal(far, SwipeAction.PINEAPPLE_LIKE))
            holder.submitPineappleLike(far, noteText = "hi")

            assertEquals(listOf("far" to SwipeAction.PINEAPPLE_LIKE), repository.submitted.map { it.card.userId to it.action })
        }

    @Test
    fun passStaysFreeOnABeyondReachCard() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near))
            val holder = SwipeStateHolder(repository)
            holder.load()

            assertFalse(holder.stopLikeAfterReachRefusal(far, SwipeAction.PASS))
            holder.pass()

            assertEquals(listOf("far" to SwipeAction.PASS), repository.submitted.map { it.card.userId to it.action })
            assertEquals(
                "near",
                holder.state.value.topCard
                    ?.userId,
            )
        }

    @Test
    fun aCardWithinReachLikesAsBefore() =
        runTest {
            val repository = ReachFakeRepository(deck(near, far))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            assertEquals(listOf("near" to SwipeAction.LIKE), repository.submitted.map { it.card.userId to it.action })
            assertNull(holder.state.value.paywallMessage)
        }

    @Test
    fun aReachRefusalRestacksTheCardUpsellsAndTheNextLikeOnItIsNotSent() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near), submitResults = listOf(selectRequired))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            assertEquals(1, repository.submitted.size)
            assertEquals(
                "far",
                holder.state.value.topCard
                    ?.userId,
                "the refused card comes back on top",
            )
            assertEquals("Liking people this far away needs Select", holder.state.value.paywallMessage)
            assertEquals(DESTINATION_SELECT_REQUIRED, holder.state.value.errorCode)
            assertNull(holder.state.value.errorMessage, "the upsell explains itself")
            assertEquals(setOf("far"), holder.state.value.reachRefusedUserIds)

            // The same card in this deck: no second request, for a Like or a Pineapple Like.
            holder.like()
            assertTrue(holder.stopLikeAfterReachRefusal(far, SwipeAction.PINEAPPLE_LIKE))
            holder.submitPineappleLike(far, noteText = null)
            assertEquals(1, repository.submitted.size, "the refused card upsells instead of asking again")
            assertEquals(
                "far",
                holder.state.value.topCard
                    ?.userId,
            )

            // Pass stays free on it.
            holder.pass()
            assertEquals(listOf(SwipeAction.LIKE, SwipeAction.PASS), repository.submitted.map { it.action })
        }

    @Test
    fun aRefusalOnACardDealtWithoutTheFlagMarksIt() =
        runTest {
            // An older deck without `beyondReach`: the server refuses, the card comes back marked.
            val repository = ReachFakeRepository(deck(near), submitResults = listOf(selectRequired))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            assertTrue(
                holder.state.value.topCard
                    ?.beyondReach == true,
            )
            holder.like()
            assertEquals(1, repository.submitted.size)
        }

    @Test
    fun aRefusalInABrowseNamesTheBrowsedCity() =
        runTest {
            val repository = ReachFakeRepository(deck(far), submitResults = listOf(selectRequired))
            val holder = SwipeStateHolder(repository, browseToken = { "b1.sealed" }, browsePlaceLabel = { "Lisbon" })
            holder.load()

            holder.like()

            assertEquals(1, repository.submitted.size, "the like is sent")
            assertEquals("Liking people in Lisbon needs Select", holder.state.value.paywallMessage)
            assertTrue(holder.state.value.browsing)
        }

    @Test
    fun theFarCapOnABeyondReachCardUpsellsInsteadOfRetrying() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near), submitResults = listOf(rateLimited))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            assertEquals(0, holder.state.value.pendingActionCount, "not left queued for a retry")
            assertEquals(
                "far",
                holder.state.value.topCard
                    ?.userId,
            )
            assertEquals(DESTINATION_SELECT_REQUIRED, holder.state.value.errorCode)
            assertEquals("Liking people this far away needs Select", holder.state.value.paywallMessage)
            assertEquals(setOf("far"), holder.state.value.reachRefusedUserIds)
            holder.like()
            assertEquals(1, repository.submitted.size)
        }

    @Test
    fun aRateLimitOnACardWithinReachStaysQueuedForRetry() =
        runTest {
            val repository = ReachFakeRepository(deck(near, far), submitResults = listOf(rateLimited))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            assertEquals(1, holder.state.value.pendingActionCount)
            assertEquals(SWIPE_RETRY_NOTICE, holder.state.value.errorMessage)
            assertTrue(
                holder.state.value.reachRefusedUserIds
                    .isEmpty(),
            )
            assertNull(holder.state.value.paywallMessage)
        }

    @Test
    fun aFreshDeckForgetsEarlierRefusals() =
        runTest {
            val repository = ReachFakeRepository(deck(far), submitResults = listOf(selectRequired))
            val holder = SwipeStateHolder(repository)
            holder.load()
            holder.like()
            assertEquals(setOf("far"), holder.state.value.reachRefusedUserIds)

            holder.load()
            assertTrue(
                holder.state.value.reachRefusedUserIds
                    .isEmpty(),
            )
            holder.like()
            assertEquals(2, repository.submitted.size, "a new deck tries again (a tie may exist now)")
        }

    @Test
    fun theDeckStoresTheReachAndKnowsItHoldsLockedCards() =
        runTest {
            val holder = SwipeStateHolder(ReachFakeRepository(deck(near, far)))
            holder.load()

            assertEquals(100_000, holder.state.value.contactReachMeters)
            assertTrue(holder.state.value.hasBeyondReachCards)
            assertFalse(holder.state.value.browsing)
        }

    @Test
    fun aPlanChangeMarksTheDeckStaleSoItsLocksAreDealtAgain() {
        val holder = SwipeStateHolder(ReachFakeRepository(deck(far)))
        holder.onPlanTierObserved("free")
        assertFalse(holder.deckStale.value, "the first plan seen only records it")
        holder.onPlanTierObserved("free")
        assertFalse(holder.deckStale.value)
        holder.onPlanTierObserved("select")
        assertTrue(holder.deckStale.value, "bought Select from the upsell: re-deal without the locks")
    }

    @Test
    fun theDeckLineFollowsTheGridPatternAndDiffersAtHomeAndInABrowse() {
        assertEquals(
            "Liking people farther than 100 km away needs Select",
            swipeContactReachNote(true, 100_000, browsing = false, browsePlaceLabel = null, distanceUnit = AppSettings.UNIT_METRIC),
        )
        assertEquals(
            "Liking people farther than 62 mi away needs Select",
            swipeContactReachNote(true, 100_000, browsing = false, browsePlaceLabel = null, distanceUnit = AppSettings.UNIT_IMPERIAL),
        )
        assertEquals(
            "Liking people in Lisbon needs Select",
            swipeContactReachNote(true, 100_000, browsing = true, browsePlaceLabel = "Lisbon", distanceUnit = AppSettings.UNIT_METRIC),
        )
        assertEquals(
            "Liking people in another city needs Select",
            swipeContactReachNote(true, 100_000, browsing = true, browsePlaceLabel = null, distanceUnit = AppSettings.UNIT_METRIC),
        )
        // Nothing locked in the deck (Select, or everyone within reach): no line.
        assertNull(swipeContactReachNote(false, 100_000, browsing = false, browsePlaceLabel = null, distanceUnit = AppSettings.UNIT_METRIC))
        assertNull(swipeContactReachNote(false, null, browsing = true, browsePlaceLabel = "Lisbon", distanceUnit = AppSettings.UNIT_METRIC))
    }
}

/** Answers each submit with the next of [submitResults], then with success. */
private class ReachFakeRepository(
    private val deckResult: AppResult<SwipeDeckUi>,
    submitResults: List<AppResult<MatchDto?>> = emptyList(),
) : SwipeRepository {
    private val queuedResults = ArrayDeque(submitResults)
    val submitted = mutableListOf<QueuedSwipeAction>()

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> = deckResult

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> {
        submitted += action
        return queuedResults.removeFirstOrNull() ?: AppResult.Success(null)
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
