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
 * S2-2 Swipe reach honesty: a card the server marked `beyondReach` never sends a Like or Pineapple
 * Like; the Select upsell says why (home vs a city browse), Pass stays free, and the deck line says it
 * before any swipe.
 */
class SwipeReachHonestyTest {
    private val far = SwipeCardDto(userId = "far", displayName = "Far", rankToken = "rank-far", beyondReach = true)
    private val near = SwipeCardDto(userId = "near", displayName = "Near", rankToken = "rank-near")

    private fun deck(vararg cards: SwipeCardDto) = AppResult.Success(SwipeDeckUi(deckSessionId = "s1", cards = cards.toList(), contactReachMeters = 100_000))

    @Test
    fun aLikeOnABeyondReachCardUpsellsWithoutARequest() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            assertTrue(repository.submitted.isEmpty(), "no request for a like the server would refuse")
            assertEquals(
                "far",
                holder.state.value.topCard
                    ?.userId,
                "the card stays on top",
            )
            assertEquals("Liking people this far away needs Select", holder.state.value.paywallMessage)
            assertEquals(DESTINATION_SELECT_REQUIRED, holder.state.value.errorCode)
            assertNull(holder.state.value.errorMessage)
        }

    @Test
    fun aPineappleLikeOnABeyondReachCardUpsellsWithoutSpending() =
        runTest {
            val repository = ReachFakeRepository(deck(far))
            val holder = SwipeStateHolder(repository)
            holder.load()

            assertTrue(holder.stopLikeBeyondReach(far, SwipeAction.PINEAPPLE_LIKE))
            holder.submitPineappleLike(far, noteText = "hi")

            assertTrue(repository.submitted.isEmpty())
            assertEquals(
                "far",
                holder.state.value.topCard
                    ?.userId,
            )
        }

    @Test
    fun passStaysFreeOnABeyondReachCard() =
        runTest {
            val repository = ReachFakeRepository(deck(far, near))
            val holder = SwipeStateHolder(repository)
            holder.load()

            assertFalse(holder.stopLikeBeyondReach(far, SwipeAction.PASS))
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
    fun theUpsellNamesTheBrowsedCity() =
        runTest {
            val repository = ReachFakeRepository(deck(far))
            val holder = SwipeStateHolder(repository, browseToken = { "b1.sealed" }, browsePlaceLabel = { "Lisbon" })
            holder.load()

            holder.like()

            assertTrue(repository.submitted.isEmpty())
            assertEquals("Liking people in Lisbon needs Select", holder.state.value.paywallMessage)
            assertTrue(holder.state.value.browsing)
        }

    @Test
    fun aReachRefusalFromTheServerMarksTheCardSoTheNextLikeIsNotSent() =
        runTest {
            // A card dealt without the flag (an older deck): the server refuses, the card comes back marked.
            val repository =
                ReachFakeRepository(
                    deck(near),
                    submitResult = AppResult.Failure(AppError(DESTINATION_SELECT_REQUIRED, "Messaging, Sparks and likes for people this far away are part of Pynapli Select.", recoverable = false)),
                )
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            assertEquals(1, repository.submitted.size)
            assertEquals("Liking people this far away needs Select", holder.state.value.paywallMessage)
            assertNull(holder.state.value.errorMessage, "the upsell explains itself")
            assertTrue(
                holder.state.value.topCard
                    ?.beyondReach == true,
            )

            holder.like()
            assertEquals(1, repository.submitted.size, "the marked card upsells instead of asking again")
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

private class ReachFakeRepository(
    private val deckResult: AppResult<SwipeDeckUi>,
    private val submitResult: AppResult<MatchDto?> = AppResult.Success(null),
) : SwipeRepository {
    val submitted = mutableListOf<QueuedSwipeAction>()

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> = deckResult

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> {
        submitted += action
        return submitResult
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
