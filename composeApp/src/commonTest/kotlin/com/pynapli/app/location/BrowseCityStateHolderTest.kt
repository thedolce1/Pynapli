package com.pynapli.app.location

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BrowseLocationDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import com.pynapli.shared.network.dto.TravelLocationDto
import com.pynapli.shared.network.dto.TravelPlaceDto
import com.pynapli.shared.network.dto.TravelPlaceSearchResponseDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G3-C "Browse a city" on the client: any plan can browse a picked place (a viewer-only token the
 * Grid and Swipe send), "Back to nearby" and an expired token end it, Travel mode replaces it, and
 * every change fans out so both surfaces reload.
 */
class BrowseCityStateHolderTest {
    private val vegas =
        TravelPlaceDto(
            displayName = "Las Vegas, Nevada, US",
            city = "Las Vegas",
            region = "Nevada",
            country = "US",
            latitude = 36.17497,
            longitude = -115.13722,
        )

    private val vegasBrowse =
        BrowseLocationDto(
            browseToken = "b1.sealed",
            city = "Las Vegas",
            region = "Nevada",
            country = "US",
            expiresAt = "2026-11-28T06:00:00Z",
        )

    @Test
    fun anyPlanBrowsesAPickedPlaceWithoutTurningOnTravelMode() =
        runTest {
            val repository = BrowseFakeTravelRepository(browseResult = AppResult.Success(vegasBrowse))
            var changes = 0
            val holder = TravelLocationStateHolder(repository, onTravelChanged = { changes += 1 })

            assertTrue(holder.startBrowse(vegas))

            assertEquals("b1.sealed", holder.browseToken)
            assertEquals("Las Vegas", holder.state.value.discoveryPlaceLabel)
            assertTrue(holder.state.value.isBrowsing)
            assertFalse(holder.state.value.isActive, "browsing is not Travel mode")
            assertEquals(listOf("Las Vegas"), repository.browseRequests.map { it.city })
            assertTrue(repository.travelRequests.isEmpty(), "browsing never sets Travel mode")
            assertEquals(1, changes)
        }

    @Test
    fun backToNearbyAndAnExpiredTokenBothEndTheBrowse() =
        runTest {
            val repository = BrowseFakeTravelRepository(browseResult = AppResult.Success(vegasBrowse))
            var changes = 0
            val holder = TravelLocationStateHolder(repository, onTravelChanged = { changes += 1 })

            holder.startBrowse(vegas)
            holder.stopBrowsing()
            assertNull(holder.browseToken)
            assertNull(holder.state.value.discoveryPlaceLabel)
            assertEquals(2, changes)

            holder.startBrowse(vegas)
            holder.onBrowseTokenRejected()
            assertNull(holder.browseToken)
            assertEquals(4, changes)

            // Nothing to end: no extra reload.
            holder.stopBrowsing()
            assertEquals(4, changes)
        }

    @Test
    fun travelModeReplacesABrowse() =
        runTest {
            val repository = BrowseFakeTravelRepository(browseResult = AppResult.Success(vegasBrowse))
            val holder = TravelLocationStateHolder(repository)

            holder.startBrowse(vegas)
            assertTrue(holder.setActive(vegas))

            assertNull(holder.browseToken)
            assertTrue(holder.state.value.isActive)
        }

    @Test
    fun aRefusedBrowseKeepsShowingNearbyAndSaysWhy() =
        runTest {
            val repository =
                BrowseFakeTravelRepository(
                    browseResult = AppResult.Failure(AppError("TRAVEL_BROWSE_LIMITED", "You've browsed a lot of places today.")),
                )
            var changes = 0
            val holder = TravelLocationStateHolder(repository, onTravelChanged = { changes += 1 })

            assertFalse(holder.startBrowse(vegas))

            assertNull(holder.browseToken)
            assertEquals("TRAVEL_BROWSE_LIMITED", holder.state.value.errorCode)
            assertEquals("You've browsed a lot of places today.", holder.state.value.errorMessage)
            assertEquals(0, changes)
        }

    @Test
    fun signOutForgetsTheBrowse() =
        runTest {
            val holder = TravelLocationStateHolder(BrowseFakeTravelRepository(browseResult = AppResult.Success(vegasBrowse)))
            holder.startBrowse(vegas)

            holder.reset()

            assertNull(holder.browseToken)
        }
}

private class BrowseFakeTravelRepository(
    private val browseResult: AppResult<BrowseLocationDto>,
) : TravelLocationRepository {
    val browseRequests = mutableListOf<SetTravelLocationRequestDto>()
    val travelRequests = mutableListOf<SetTravelLocationRequestDto>()

    override suspend fun getCurrent(): AppResult<TravelLocationDto?> = AppResult.Success(null)

    override suspend fun setActive(request: SetTravelLocationRequestDto): AppResult<TravelLocationDto> {
        travelRequests += request
        return AppResult.Success(
            TravelLocationDto(
                city = request.city,
                latitude = request.latitude,
                longitude = request.longitude,
                activeFrom = "2026-11-27T18:00:00Z",
                status = "active",
            ),
        )
    }

    override suspend fun clear(): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun searchPlaces(query: String): AppResult<TravelPlaceSearchResponseDto> = AppResult.Success(TravelPlaceSearchResponseDto(items = emptyList()))

    override suspend fun startBrowse(request: SetTravelLocationRequestDto): AppResult<BrowseLocationDto> {
        browseRequests += request
        return browseResult
    }
}
