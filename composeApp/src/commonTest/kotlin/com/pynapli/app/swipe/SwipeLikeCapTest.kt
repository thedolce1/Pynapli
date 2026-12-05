package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-6a, the Free like cap on the device: an OUT_OF_LIKES refusal puts the card back on top, opens the
 * "out of likes" sheet and is never retried. At a known 0 a like is held (the card stays, the sheet opens)
 * but still sent once, unqueued, so the server decides; the lock lifts only when a response reports likes
 * left. No reset time exists anywhere (founder rule 2026-12-04). Pass and the Pineapple Like stay free.
 */
class SwipeLikeCapTest {
    private val first = SwipeCardDto(userId = "first", displayName = "First", rankToken = "rank-first")
    private val second = SwipeCardDto(userId = "second", displayName = "Second", rankToken = "rank-second")
    private val third = SwipeCardDto(userId = "third", displayName = "Third", rankToken = "rank-third")

    private val outOfLikes: AppResult<SwipeActionOutcome> =
        AppResult.Failure(AppError(OUT_OF_LIKES, "You're out of likes for now.", recoverable = false))

    private val offline: AppResult<SwipeActionOutcome> =
        AppResult.Failure(AppError("NETWORK_ERROR", "Offline.", recoverable = true))

    private fun accepted(likesRemaining: Int?): AppResult<SwipeActionOutcome> = AppResult.Success(SwipeActionOutcome(match = null, likesRemaining = likesRemaining, allowanceReported = true))

    private fun deck(
        vararg cards: SwipeCardDto,
        likesRemaining: Int? = null,
        nextCursor: String? = null,
    ) = AppResult.Success(
        SwipeDeckUi(deckSessionId = "s1", cards = cards.toList(), nextCursor = nextCursor, likesRemaining = likesRemaining),
    )

    @Test
    fun anOutOfLikesRefusalRestoresTheCardAndOpensTheSheet() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, likesRemaining = 3)), listOf(outOfLikes))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            val state = holder.state.value
            assertEquals("first", state.topCard?.userId, "the refused card is back on top")
            assertTrue(state.outOfLikesSheetVisible)
            assertEquals(0, state.likesRemaining)
            assertTrue(state.plainLikeLocked)
            assertEquals(0, state.pendingActionCount, "never kept for a retry")
            assertNull(state.errorMessage, "the sheet explains itself")

            // Not retried: a later flush sends nothing more.
            holder.retryPendingActions()
            assertEquals(1, repository.submitted.size)
        }

    @Test
    fun anOutOfLikesRefusalReturnsEveryQueuedLikeButQueuedPassesStillGo() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, third)), listOf(outOfLikes))
            val holder = SwipeStateHolder(repository)
            holder.load()
            // Queue three swipes while the first request has not been answered: simulate by refusing the
            // first like only after the others are queued (the fake answers in order).
            repository.holdFirst = true
            holder.like()
            holder.like()
            holder.pass()
            repository.holdFirst = false
            holder.retryPendingActions()

            val state = holder.state.value
            assertEquals(listOf("first", "second"), state.cards.map { it.userId }, "both liked cards are back, in order")
            assertTrue(repository.submitted.any { it.card.userId == "third" && it.action == SwipeAction.PASS }, "the pass still went")
            assertFalse(repository.submitted.any { it.card.userId == "second" }, "the queued like was never sent")
            assertEquals(0, state.pendingActionCount)
            assertTrue(state.outOfLikesSheetVisible)
        }

    @Test
    fun aLikeWhileLockedStillLetsTheServerDecideAndARefusalKeepsTheCard() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, likesRemaining = 0)), listOf(outOfLikes))
            val holder = SwipeStateHolder(repository)
            holder.load()
            assertTrue(holder.state.value.plainLikeLocked)

            holder.like()

            assertEquals(listOf("first" to SwipeAction.LIKE), repository.submitted.map { it.card.userId to it.action }, "one check")
            val state = holder.state.value
            assertEquals("first", state.topCard?.userId, "the card stays")
            assertTrue(state.outOfLikesSheetVisible)
            assertTrue(state.plainLikeLocked)
            assertEquals(0, state.pendingActionCount, "the check never enters the offline queue")

            holder.retryPendingActions()
            assertEquals(1, repository.submitted.size, "an OUT_OF_LIKES check is never retried")

            holder.dismissOutOfLikes()
            assertFalse(holder.state.value.outOfLikesSheetVisible)
        }

    @Test
    fun aLikeWhileLockedThatTheServerAcceptsLandsAndUnlocks() =
        runTest {
            // The server's window reset since the device last heard: the held like is accepted.
            val repository = CapFakeRepository(listOf(deck(first, second, third, likesRemaining = 0)), listOf(accepted(49)))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()

            val state = holder.state.value
            assertEquals(listOf("second", "third"), state.cards.map { it.userId }, "the liked card left the deck")
            assertFalse(state.outOfLikesSheetVisible)
            assertFalse(state.plainLikeLocked)
            assertEquals(49, state.likesRemaining)

            holder.like()
            assertEquals(listOf("first", "second"), repository.submitted.map { it.card.userId }, "the next like goes as usual")
            assertEquals(
                "third",
                holder.state.value.topCard
                    ?.userId,
            )
        }

    @Test
    fun aCheckThatCannotReachTheServerKeepsTheLockAndTheNextAttemptAsksAgain() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, likesRemaining = 0)), listOf(offline, accepted(49)))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            assertTrue(holder.state.value.plainLikeLocked)
            assertEquals(
                "first",
                holder.state.value.topCard
                    ?.userId,
            )
            assertEquals(0, holder.state.value.pendingActionCount, "not queued for a retry")

            holder.like()
            assertEquals(2, repository.submitted.size, "the next attempt asks the server again")
            assertFalse(holder.state.value.plainLikeLocked)
            assertNull(holder.state.value.topCard)
        }

    @Test
    fun lockedAtZeroUnlocksWhenTheNextDeckPageReportsLikesLeft() =
        runTest {
            val repository =
                CapFakeRepository(
                    listOf(deck(first, likesRemaining = 0, nextCursor = "c1"), deck(second, likesRemaining = 50)),
                )
            val holder = SwipeStateHolder(repository)
            holder.load()
            assertTrue(holder.state.value.plainLikeLocked)

            holder.loadMoreIfNeeded()

            assertFalse(holder.state.value.plainLikeLocked)
            assertEquals(50, holder.state.value.likesRemaining)
        }

    @Test
    fun lockedAtZeroUnlocksWhenAPassAnswerReportsLikesLeft() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, likesRemaining = 0)), listOf(accepted(50)))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.pass()

            assertFalse(holder.state.value.plainLikeLocked)
        }

    @Test
    fun passAndPineappleLikeStayFreeAtZero() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, likesRemaining = 0)))
            val holder = SwipeStateHolder(repository)
            holder.load()

            assertFalse(holder.holdLikeWhenOutOfLikes(first, SwipeAction.PINEAPPLE_LIKE))
            holder.submitPineappleLike(first, noteText = null)
            holder.pass()

            assertEquals(listOf(SwipeAction.PINEAPPLE_LIKE, SwipeAction.PASS), repository.submitted.map { it.action })
            assertFalse(holder.state.value.outOfLikesSheetVisible)
        }

    @Test
    fun eachAnswerUpdatesTheAllowanceAndZeroHoldsTheNextLike() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second, likesRemaining = 1)), listOf(accepted(0), outOfLikes))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            assertEquals(0, holder.state.value.likesRemaining)

            holder.like()
            assertEquals(2, repository.submitted.size, "the held like is checked with the server")
            assertEquals(
                "second",
                holder.state.value.topCard
                    ?.userId,
                "and the card stays",
            )
            assertTrue(holder.state.value.outOfLikesSheetVisible)
        }

    @Test
    fun paidPlansAreNeverHeld() =
        runTest {
            val repository = CapFakeRepository(listOf(deck(first, second)))
            val holder = SwipeStateHolder(repository)
            holder.load()

            holder.like()
            holder.like()

            assertEquals(2, repository.submitted.size)
            assertFalse(holder.state.value.plainLikeLocked)
        }

    @Test
    fun theSheetNeverSaysWhenOrHowLong() {
        assertFalse(OUT_OF_LIKES_BODY.any { it.isDigit() }, "no number, no clock time")
        val lower = OUT_OF_LIKES_BODY.lowercase()
        for (word in listOf("tomorrow", "tonight", "hour", "minute", " am", " pm", " at ")) {
            assertFalse(word in lower, "no \"$word\"")
        }
    }
}

private class CapFakeRepository(
    deckResults: List<AppResult<SwipeDeckUi>>,
    outcomes: List<AppResult<SwipeActionOutcome>> = emptyList(),
) : SwipeRepository {
    private val decks = ArrayDeque(deckResults)
    private val queued = ArrayDeque(outcomes)
    val submitted = mutableListOf<QueuedSwipeAction>()

    // While true, every swipe answers "offline" (kept in the queue), so several can be queued.
    var holdFirst = false

    // Each deck request gets the next result; the last one repeats.
    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> = if (decks.size > 1) decks.removeFirst() else decks.first()

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> = error("the state holder submits through submitActionOutcome")

    override suspend fun submitActionOutcome(action: QueuedSwipeAction): AppResult<SwipeActionOutcome> {
        if (holdFirst) return AppResult.Failure(AppError("NETWORK_ERROR", "Offline.", recoverable = true))
        submitted += action
        return queued.removeFirstOrNull() ?: AppResult.Success(SwipeActionOutcome(match = null))
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
