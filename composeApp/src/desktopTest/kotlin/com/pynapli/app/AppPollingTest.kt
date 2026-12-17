package com.pynapli.app

import com.pynapli.app.activity.ActivityFeedRepository
import com.pynapli.app.activity.ActivityFeedUi
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.activity.ActivitySummaryUi
import com.pynapli.app.activity.ActivityTabUi
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * AC-2 badges (A10): every in-app poll stops while the app is hidden; Activity's summary poll also while the socket is up.
 * MC-5 (P6): the inbox and open-chat polls slow to a safety net while the message socket is up, and never stop for it.
 */
class AppPollingTest {
    @Test
    fun pollersStopWhenTheAppIsHidden() =
        runTest {
            val visible = MutableStateFlow(true)
            var polls = 0
            val job = launch { pollWhile(listOf(visible), intervalMillis = 1_000) { polls += 1 } }

            advanceTimeBy(3_500)
            runCurrent()
            assertEquals(3, polls)

            visible.value = false
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(3, polls, "a hidden app never polls")

            visible.value = true
            runCurrent()
            advanceTimeBy(1_500)
            runCurrent()
            assertEquals(4, polls)
            job.cancel()
        }

    @Test
    fun theActivitySummaryPollRunsOnlyWhileVisibleAndTheSocketIsDown() =
        runTest {
            val repository = CountingSummaryRepository()
            val holder = ActivityStateHolder(repository)
            val visible = MutableStateFlow(true)
            holder.setRealtimeConnected(true)
            val job = launch { runActivitySummaryFallbackPoll(holder, visible) }

            advanceTimeBy(ACTIVITY_SUMMARY_FALLBACK_INTERVAL_MS * 3)
            runCurrent()
            assertEquals(0, repository.summaryCalls, "the socket brings every change")

            holder.setRealtimeConnected(false)
            runCurrent()
            advanceTimeBy(ACTIVITY_SUMMARY_FALLBACK_INTERVAL_MS * 2 + 1)
            runCurrent()
            assertEquals(2, repository.summaryCalls, "socket down: the slow summary poll keeps the badge honest")

            visible.value = false
            runCurrent()
            advanceTimeBy(ACTIVITY_SUMMARY_FALLBACK_INTERVAL_MS * 5)
            runCurrent()
            assertEquals(2, repository.summaryCalls, "hidden: no poll, socket or not")
            job.cancel()
        }

    @Test
    fun theMessagesPollsRunFastWhileTheSocketIsDownAndNeverWhileHidden() =
        runTest {
            val connected = MutableStateFlow(false)
            val visible = MutableStateFlow(true)
            var polls = 0
            val job =
                launch {
                    runMessagesPoll(connected, visible, socketUpIntervalMillis = 10_000, socketDownIntervalMillis = 1_000) {
                        polls += 1
                    }
                }

            advanceTimeBy(2_001)
            runCurrent()
            assertEquals(2, polls, "socket down: the inbox and open chat poll at the fast cadence")

            visible.value = false
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, polls, "hidden: no poll, socket or not")

            connected.value = true
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, polls, "hidden with the socket up: still no poll")
            job.cancel()
        }

    @Test
    fun aConnectedSocketStillPollsSlowly() =
        runTest {
            val connected = MutableStateFlow(true)
            val visible = MutableStateFlow(true)
            var polls = 0
            val job =
                launch {
                    runMessagesPoll(connected, visible, socketUpIntervalMillis = 10_000, socketDownIntervalMillis = 1_000) {
                        polls += 1
                    }
                }

            advanceTimeBy(9_999)
            runCurrent()
            assertEquals(0, polls, "socket up: no fast poll")
            advanceTimeBy(20_002)
            runCurrent()
            assertEquals(3, polls, "socket up: a slow safety-net poll repairs dropped deltas and changes with no delta")

            // The socket drops: the fast cadence starts at once (the wait restarts).
            connected.value = false
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(4, polls)
            job.cancel()
        }

    @Test
    fun theSafetyNetCadenceIsSlowerThanTheSocketDownCadence() {
        assertEquals(60_000L, INBOX_SAFETY_NET_INTERVAL_MS)
        assertEquals(30_000L, OPEN_CONVERSATION_SAFETY_NET_INTERVAL_MS)
        assertEquals(15_000L, INBOX_REFRESH_INTERVAL_MS)
        assertEquals(7_500L, OPEN_CONVERSATION_REFRESH_INTERVAL_MS)
    }
}

private class CountingSummaryRepository : ActivityFeedRepository {
    var summaryCalls = 0

    override suspend fun loadActivity(
        tab: ActivityTabUi,
        cursor: String?,
        limit: Int,
    ): AppResult<ActivityFeedUi> = AppResult.Success(ActivityFeedUi(items = emptyList()))

    override suspend fun loadSummary(): AppResult<ActivitySummaryUi> {
        summaryCalls += 1
        return AppResult.Success(ActivitySummaryUi.Empty)
    }

    override suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto> = AppResult.Success(MarkActivitySeenResponseDto(markedCount = 0))

    override suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto> = AppResult.Success(DismissActivityEventResponseDto(eventId = eventId, dismissed = true))

    override suspend fun likeBack(userId: String): AppResult<SwipeActionResponseDto> = AppResult.Success(SwipeActionResponseDto(recorded = true))

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> = AppResult.Success(RespondAlbumAccessResponseDto(eventId = eventId, status = "denied"))
}
