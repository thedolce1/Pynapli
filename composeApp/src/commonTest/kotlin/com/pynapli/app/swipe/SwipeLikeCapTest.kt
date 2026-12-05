package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-6a, the Free like cap on the device: an OUT_OF_LIKES refusal puts the card back on top, opens the
 * "out of likes" sheet and is never retried; a known allowance of 0 stops the like before any request;
 * Pass and the Pineapple Like stay free; the sheet says when the likes refill.
 */
class SwipeLikeCapTest {
    private val now = 1_764_870_000_000L // 2025-12-04T17:40:00Z
    private val resetAt = now + 4 * 60 * 60 * 1000L
    private val resetIso = "2025-12-04T21:40:00Z"

    private val first = SwipeCardDto(userId = "first", displayName = "First", rankToken = "rank-first")
    private val second = SwipeCardDto(userId = "second", displayName = "Second", rankToken = "rank-second")
    private val third = SwipeCardDto(userId = "third", displayName = "Third", rankToken = "rank-third")

    private val outOfLikes: AppResult<SwipeActionOutcome> =
        AppResult.Failure(
            AppError(OUT_OF_LIKES, "You're out of likes for now.", recoverable = false, details = mapOf(LIKES_RESET_AT_DETAIL to resetIso)),
        )

    private fun deck(
        vararg cards: SwipeCardDto,
        likesRemaining: Int? = null,
        likesResetAt: String? = null,
    ) = AppResult.Success(
        SwipeDeckUi(deckSessionId = "s1", cards = cards.toList(), likesRemaining = likesRemaining, likesResetAt = likesResetAt),
    )

    @Test
    fun anOutOfLikesRefusalRestoresTheCardAndOpensTheSheet() =
        runTest {
            val repository = CapFakeRepository(deck(first, second, likesRemaining = 3), listOf(outOfLikes))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
            holder.load()

            holder.like()

            val state = holder.state.value
            assertEquals("first", state.topCard?.userId, "the refused card is back on top")
            assertEquals(OutOfLikesUi(resetAtMillis = resetAt), state.outOfLikes)
            assertEquals(0, state.likesRemaining)
            assertEquals(resetAt, state.likesResetAtMillis)
            assertEquals(0, state.pendingActionCount, "never kept for a retry")
            assertNull(state.errorMessage, "the sheet explains itself")

            // Not retried: a later flush sends nothing more.
            holder.retryPendingActions()
            assertEquals(1, repository.submitted.size)
        }

    @Test
    fun anOutOfLikesRefusalReturnsEveryQueuedLikeButQueuedPassesStillGo() =
        runTest {
            val repository = CapFakeRepository(deck(first, second, third), listOf(outOfLikes))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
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
            assertNotNull(state.outOfLikes)
        }

    @Test
    fun aKnownZeroStopsTheLikeWithoutARequestAndOpensTheSheet() =
        runTest {
            val repository = CapFakeRepository(deck(first, second, likesRemaining = 0, likesResetAt = resetIso))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
            holder.load()
            assertTrue(holder.state.value.plainLikeLockedAt(now))

            holder.like()

            assertTrue(repository.submitted.isEmpty(), "no request")
            assertEquals(
                "first",
                holder.state.value.topCard
                    ?.userId,
                "the card stays",
            )
            assertEquals(OutOfLikesUi(resetAtMillis = resetAt), holder.state.value.outOfLikes)

            holder.dismissOutOfLikes()
            assertNull(holder.state.value.outOfLikes)
        }

    @Test
    fun passAndPineappleLikeStayFreeAtZero() =
        runTest {
            val repository = CapFakeRepository(deck(first, second, likesRemaining = 0, likesResetAt = resetIso))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
            holder.load()

            assertFalse(holder.stopLikeWhenOutOfLikes(SwipeAction.PINEAPPLE_LIKE))
            holder.submitPineappleLike(first, noteText = null)
            holder.pass()

            assertEquals(listOf(SwipeAction.PINEAPPLE_LIKE, SwipeAction.PASS), repository.submitted.map { it.action })
            assertNull(holder.state.value.outOfLikes)
        }

    @Test
    fun aWindowThatHasResetLetsTheLikeGo() =
        runTest {
            val repository = CapFakeRepository(deck(first, likesRemaining = 0, likesResetAt = resetIso))
            val holder = SwipeStateHolder(repository, nowMillis = { resetAt + 1 })
            holder.load()

            holder.like()

            assertEquals(listOf(SwipeAction.LIKE), repository.submitted.map { it.action })
            assertNull(holder.state.value.outOfLikes)
        }

    @Test
    fun eachAnswerUpdatesTheAllowanceAndZeroLocksTheNextLike() =
        runTest {
            val answered =
                AppResult.Success(SwipeActionOutcome(match = null, likesRemaining = 0, likesResetAt = resetIso, allowanceReported = true))
            val repository = CapFakeRepository(deck(first, second, likesRemaining = 1, likesResetAt = resetIso), listOf(answered))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
            holder.load()

            holder.like()
            assertEquals(0, holder.state.value.likesRemaining)

            holder.like()
            assertEquals(1, repository.submitted.size, "the second like is stopped on the device")
            assertNotNull(holder.state.value.outOfLikes)
        }

    @Test
    fun paidPlansAreNeverStopped() =
        runTest {
            val repository = CapFakeRepository(deck(first, second))
            val holder = SwipeStateHolder(repository, nowMillis = { now })
            holder.load()

            holder.like()
            holder.like()

            assertEquals(2, repository.submitted.size)
            assertFalse(holder.state.value.plainLikeLockedAt(now))
        }

    @Test
    fun theSheetSaysWhenTheLikesRefill() {
        val utc = TimeZone.UTC
        assertEquals("Your likes refill at 9:40 pm.", outOfLikesRefillText(resetAt, now, utc))
        // 22:00 now, reset 08:30 the next morning.
        val evening = 1_764_885_600_000L // 2025-12-04T22:00:00Z
        val morning = evening + (10 * 60 + 30) * 60 * 1000L
        assertEquals("Your likes refill tomorrow at 8:30 am.", outOfLikesRefillText(morning, evening, utc))
        assertEquals("Your likes refill soon.", outOfLikesRefillText(null, now, utc))
        assertEquals("12:05 am", twelveHourClock(0, 5))
        assertEquals("12:00 pm", twelveHourClock(12, 0))
        assertEquals(resetAt, parseInstantMillis(resetIso))
        assertNull(parseInstantMillis("not a time"))
    }
}

private class CapFakeRepository(
    private val deckResult: AppResult<SwipeDeckUi>,
    outcomes: List<AppResult<SwipeActionOutcome>> = emptyList(),
) : SwipeRepository {
    private val queued = ArrayDeque(outcomes)
    val submitted = mutableListOf<QueuedSwipeAction>()

    // While true, every swipe answers "offline" (kept in the queue), so several can be queued.
    var holdFirst = false

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> = deckResult

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> = error("the state holder submits through submitActionOutcome")

    override suspend fun submitActionOutcome(action: QueuedSwipeAction): AppResult<SwipeActionOutcome> {
        if (holdFirst) return AppResult.Failure(AppError("NETWORK_ERROR", "Offline.", recoverable = true))
        submitted += action
        return queued.removeFirstOrNull() ?: AppResult.Success(SwipeActionOutcome(match = null))
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
