package com.pynapli.app.location

import com.pynapli.app.grid.GridFeedRepository
import com.pynapli.app.grid.GridFeedUi
import com.pynapli.app.grid.GridFilters
import com.pynapli.app.grid.GridStateHolder
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentLocationDto
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Tonight T4c: the location heartbeat while a venue check-in is held. */
class LocationHeartbeatTest {
    private val club = DeviceLocation(latitude = 45.7640, longitude = 4.8357, accuracyMeters = 20)

    // About 30 m away: under the 250 m floor and in the same cell.
    private val sameSpot = DeviceLocation(latitude = 45.7642, longitude = 4.8358, accuracyMeters = 20)

    @Test
    fun withoutTheHeartbeatAStationaryFixIsNeverSentAgain() =
        runTest {
            var now = 0L
            val repository = HeartbeatLocationRepository()
            val holder = LocationStateHolder(repository, nowMillis = { now })
            holder.submitLocation(club, silent = true)
            now += 10.minutes.inWholeMilliseconds

            val result = holder.submitLocation(sameSpot, silent = true)

            assertFalse(result.submitted)
            assertEquals(1, repository.sent.size)
        }

    @Test
    fun whileCheckedInAStationaryFixIsSentOnceFiveMinutesHavePassed() =
        runTest {
            var now = 0L
            val repository = HeartbeatLocationRepository()
            val holder = LocationStateHolder(repository, nowMillis = { now })
            holder.submitLocation(club, silent = true)
            holder.setCheckInHeartbeat(true)

            now += 4.minutes.inWholeMilliseconds
            assertFalse(holder.submitLocation(sameSpot, silent = true).submitted, "never more often than every 5 minutes")

            now += 1.minutes.inWholeMilliseconds
            val result = holder.submitLocation(sameSpot, silent = true)
            assertTrue(result.submitted, "the movement floor and same-cell skip don't apply")
            assertEquals(GridLocationRefresh.None, result.gridRefresh, "a heartbeat never refreshes the Grid")
            assertEquals(listOf(club.toCell(), sameSpot.toCell()), repository.sent, "still only the cell leaves the device")

            now += 1.minutes.inWholeMilliseconds
            assertFalse(holder.submitLocation(sameSpot, silent = true).submitted, "the floor counts from that send")
        }

    @Test
    fun theHeartbeatStopsWhenTurnedOffAndOnSignOut() =
        runTest {
            var now = 0L
            val repository = HeartbeatLocationRepository()
            val holder = LocationStateHolder(repository, nowMillis = { now })
            holder.submitLocation(club, silent = true)
            holder.setCheckInHeartbeat(true)
            holder.setCheckInHeartbeat(false)
            now += 6.minutes.inWholeMilliseconds
            assertFalse(holder.submitLocation(sameSpot, silent = true).submitted)

            holder.setCheckInHeartbeat(true)
            holder.reset()
            assertFalse(holder.checkInHeartbeat.value)
            assertFalse(holder.heartbeatDue())
        }

    @Test
    fun aFailedHeartbeatStaysDue() =
        runTest {
            var now = 0L
            val repository = HeartbeatLocationRepository()
            val holder = LocationStateHolder(repository, nowMillis = { now })
            holder.submitLocation(club, silent = true)
            holder.setCheckInHeartbeat(true)
            now += 5.minutes.inWholeMilliseconds
            repository.fail = true
            assertFalse(holder.submitLocation(sameSpot, silent = true).submitted)
            assertTrue(holder.heartbeatDue(), "tried again on the next tick, not 5 minutes later")
        }

    @Test
    fun theFollowerResendsTheWatchedFixWhileCheckedInAndStopsWithTheWatch() =
        runTest {
            val repository = HeartbeatLocationRepository()
            val holder = LocationStateHolder(repository, nowMillis = { testScheduler.currentTime })
            val follower =
                ForegroundLocationFollower(
                    locationStateHolder = holder,
                    grid = GridStateHolder(HeartbeatGridRepository()),
                    scope = backgroundScope,
                    allowed = { true },
                    movementMovesGrid = { true },
                )
            follower.onFix(club)
            runCurrent()
            assertEquals(1, repository.sent.size)

            // Not checked in: a stationary member sends nothing more.
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(1, repository.sent.size)

            // Switching it on sends at once (the last send was over 5 minutes ago): the member who
            // opens the venue picker while sitting still gets a fresh location to the server.
            holder.setCheckInHeartbeat(true)
            runCurrent()
            assertEquals(2, repository.sent.size, "sent as soon as the heartbeat is switched on")

            advanceTimeBy(4.minutes)
            runCurrent()
            assertEquals(2, repository.sent.size, "not again within 5 minutes")

            advanceTimeBy(61.seconds)
            runCurrent()
            assertEquals(3, repository.sent.size, "every 5 minutes while checked in")

            follower.stop()
            advanceTimeBy(20.minutes)
            runCurrent()
            assertEquals(3, repository.sent.size, "a stopped watch never re-asserts an old place")
        }
}

private class HeartbeatLocationRepository : LocationUpdateRepository {
    val sent = mutableListOf<DeviceLocation>()
    var fail = false

    override suspend fun updateCurrentLocation(location: DeviceLocation): AppResult<CurrentLocationDto> {
        sent += location
        if (fail) return AppResult.Failure(AppError(code = "NETWORK", message = "offline"))
        return AppResult.Success(
            CurrentLocationDto(
                updatedAt = "2026-12-01T22:00:00Z",
                accuracyMeters = null,
                source = "gps",
                city = null,
                region = null,
                country = null,
            ),
        )
    }
}

private class HeartbeatGridRepository : GridFeedRepository {
    override suspend fun loadGrid(
        filters: GridFilters,
        cursor: String?,
    ): GridFeedUi = GridFeedUi(cards = emptyList())
}
