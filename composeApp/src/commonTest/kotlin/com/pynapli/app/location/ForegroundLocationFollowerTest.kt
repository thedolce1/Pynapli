package com.pynapli.app.location

import com.pynapli.app.grid.GridFeedRepository
import com.pynapli.app.grid.GridFeedUi
import com.pynapli.app.grid.GridFilters
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.grid.GridStateHolder
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentLocationDto
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** G3-E: the common half of the foreground location watch, on the test scheduler's virtual clock. */
class ForegroundLocationFollowerTest {
    // St Clair Avenue, Toronto, heading east: each stop is in a new 0.01-degree cell, over 1 km on.
    private val stClair = DeviceLocation(latitude = 43.6860, longitude = -79.4000, accuracyMeters = 30)
    private val nextStop = DeviceLocation(latitude = 43.7000, longitude = -79.4000, accuracyMeters = 30)
    private val stopAfter = DeviceLocation(latitude = 43.7200, longitude = -79.4000, accuracyMeters = 30)

    // About 300 m from stClair (past the 250 m floor) but still in its cell.
    private val sameCell = DeviceLocation(latitude = 43.6887, longitude = -79.4000, accuracyMeters = 30)

    private class Rig(
        val locations: FollowerLocationRepository,
        val grid: FollowerGridRepository,
        val follower: ForegroundLocationFollower,
    )

    private fun TestScope.rig(
        allowed: () -> Boolean = { true },
        movesGrid: () -> Boolean = { true },
    ): Rig {
        val locations = FollowerLocationRepository()
        val grid = FollowerGridRepository()
        val follower =
            ForegroundLocationFollower(
                locationStateHolder = LocationStateHolder(locations),
                grid = GridStateHolder(grid),
                scope = backgroundScope,
                allowed = allowed,
                movementMovesGrid = movesGrid,
            )
        return Rig(locations, grid, follower)
    }

    @Test
    fun aWatchedFixSendsOnlyTheCellAndTheGridFollows() =
        runTest {
            val rig = rig()

            rig.follower.onFix(stClair)
            runCurrent()

            assertEquals(1, rig.locations.sent.size)
            val sent = rig.locations.sent.single()
            assertEquals(stClair.toCell(), sent, "only the snapped cell leaves the device")
            assertEquals(null, sent.accuracyMeters, "and no accuracy")
            assertEquals(1, rig.grid.loads, "the Grid follows the new cell")
        }

    @Test
    fun aSecondCellWithinFortyFiveSecondsWaitsAndOnlyTheNewestIsSent() =
        runTest {
            val rig = rig()
            rig.follower.onFix(stClair)
            runCurrent()

            rig.follower.onFix(nextStop)
            advanceTimeBy(20.seconds)
            rig.follower.onFix(stopAfter)
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(1, rig.locations.sent.size, "still inside the 45 s window")

            advanceTimeBy(6.seconds)
            runCurrent()
            assertEquals(listOf(stClair.toCell(), stopAfter.toCell()), rig.locations.sent, "the newest fix, once the window ends")
        }

    @Test
    fun aFixInTheSameCellIsNotSentAndCostsNoThrottleWindow() =
        runTest {
            val rig = rig()
            rig.follower.onFix(stClair)
            runCurrent()
            advanceTimeBy(46.seconds)
            runCurrent()

            rig.follower.onFix(sameCell)
            runCurrent()
            assertEquals(1, rig.locations.sent.size, "the server would see the same cell")
            assertEquals(1, rig.grid.loads, "and the Grid does not move")

            rig.follower.onFix(nextStop)
            runCurrent()
            assertEquals(2, rig.locations.sent.size, "a real move right after is sent at once")
        }

    @Test
    fun aFailedSendStillWaitsOutTheWindow() =
        runTest {
            val rig = rig()
            rig.locations.nextResult = AppResult.Failure(AppError(code = "RATE_LIMITED", message = "Slow down"))
            rig.follower.onFix(stClair)
            runCurrent()

            rig.follower.onFix(nextStop)
            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(1, rig.locations.sent.size, "a failing server is not asked again on every fix")

            advanceTimeBy(16.seconds)
            runCurrent()
            assertEquals(2, rig.locations.sent.size)
        }

    @Test
    fun anIneligibleAccountIsNeverSent() =
        runTest {
            var eligible = false
            val rig = rig(allowed = { eligible })

            rig.follower.onFix(stClair)
            runCurrent()
            assertTrue(rig.locations.sent.isEmpty(), "signed out, in sign-up, or never shared: nothing leaves")

            eligible = true
            rig.follower.onFix(stClair)
            runCurrent()
            assertEquals(1, rig.locations.sent.size)
        }

    @Test
    fun travelModeSendsTheHomeCellButNeverMovesTheGrid() =
        runTest {
            val rig = rig(movesGrid = { false })

            rig.follower.onFix(stClair)
            runCurrent()
            advanceTimeBy(46.seconds)
            rig.follower.onFix(nextStop)
            runCurrent()

            assertEquals(2, rig.locations.sent.size, "the home cell stays current, silently")
            assertEquals(0, rig.grid.loads, "the Grid stays centred on the travel place")
        }

    @Test
    fun stopDropsAFixWaitingForTheWindow() =
        runTest {
            val rig = rig()
            rig.follower.onFix(stClair)
            runCurrent()
            rig.follower.onFix(nextStop)
            runCurrent()

            rig.follower.stop()
            advanceTimeBy(60.seconds)
            runCurrent()

            assertEquals(1, rig.locations.sent.size, "nothing is sent after the watch stopped")
        }
}

/** Counts first-page Grid loads; answers one card so a followed move has something to keep in place. */
private class FollowerGridRepository : GridFeedRepository {
    var loads = 0
        private set

    override suspend fun loadGrid(
        filters: GridFilters,
        cursor: String?,
    ): GridFeedUi {
        loads += 1
        return GridFeedUi(cards = listOf(GridProfileCardUi(id = "a", displayName = "a", online = false, distanceLabel = "1 km")))
    }
}

private class FollowerLocationRepository : LocationUpdateRepository {
    val sent = mutableListOf<DeviceLocation>()
    var nextResult: AppResult<CurrentLocationDto> =
        AppResult.Success(
            CurrentLocationDto(
                updatedAt = "2026-11-29T00:00:00Z",
                accuracyMeters = null,
                source = "gps",
                city = null,
                region = null,
                country = null,
            ),
        )

    override suspend fun updateCurrentLocation(location: DeviceLocation): AppResult<CurrentLocationDto> {
        sent += location
        return nextResult
    }
}
