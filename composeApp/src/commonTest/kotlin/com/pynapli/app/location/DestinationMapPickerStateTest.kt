package com.pynapli.app.location

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BrowseLocationDto
import com.pynapli.shared.network.dto.PlaceSuggestionDto
import com.pynapli.shared.network.dto.PlaceSuggestionsDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import com.pynapli.shared.network.dto.TravelLocationDto
import com.pynapli.shared.network.dto.TravelPlaceDto
import com.pynapli.shared.network.dto.TravelPlaceSearchResponseDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G3-F on the client: the place search answers first and falls back to the directory search for good
 * once it fails; a pick that carries its point is selected at once, one that doesn't is resolved; the
 * session token is random and ends with a pick; a moved pin settles on its cell and is what browsing
 * sends; the map access needs a fully specified pmtiles URL.
 */
class DestinationMapPickerStateTest {
    private val etobicoke =
        TravelPlaceDto(
            displayName = "Etobicoke, Ontario, CA",
            city = "Etobicoke",
            region = "Ontario",
            country = "CA",
            latitude = 43.65,
            longitude = -79.57,
        )
    private val listed = PlaceSuggestionDto(placeId = "dir:43.65421,-79.56711", primaryText = "Etobicoke", secondaryText = "Ontario, CA", place = etobicoke)

    @Test
    fun thePlaceSearchAnswersWithItsOwnAttribution() =
        runTest {
            val repository = MapPickerFakeRepository(mapSearch = AppResult.Success(PlaceSuggestionsDto(listOf(listed), attribution = "Place data from GeoNames")))
            val holder = TravelLocationStateHolder(repository, sessionTokenFactory = { "session-1" })

            holder.updateSearchQuery("Xclub Etobicoke")
            holder.runSearch()

            assertEquals(listOf(listed), holder.state.value.suggestions)
            assertEquals("Place data from GeoNames", holder.state.value.suggestionAttribution)
            assertTrue(
                holder.state.value.searchResults
                    .isEmpty(),
            )
            assertEquals(listOf("Xclub Etobicoke" to "session-1"), repository.mapSearches)
            assertEquals(0, repository.directorySearches)
        }

    @Test
    fun aFailedPlaceSearchFallsBackToTheDirectoryForTheRestOfTheSignIn() =
        runTest {
            val repository = MapPickerFakeRepository(mapSearch = AppResult.Failure(AppError("NOT_FOUND", "Not found")))
            val holder = TravelLocationStateHolder(repository)

            holder.updateSearchQuery("Toronto")
            holder.runSearch()
            holder.updateSearchQuery("Toronto O")
            holder.runSearch()

            assertEquals(1, repository.mapSearches.size, "a failure stops asking")
            assertEquals(2, repository.directorySearches)
            assertEquals(listOf(etobicoke), holder.state.value.searchResults)
        }

    @Test
    fun aPickEndsTheSessionAndTheNextSearchStartsANewOne() =
        runTest {
            val repository = MapPickerFakeRepository(mapSearch = AppResult.Success(PlaceSuggestionsDto(listOf(listed))))
            var issued = 0
            val holder = TravelLocationStateHolder(repository, sessionTokenFactory = { "session-${++issued}" })

            holder.updateSearchQuery("Etob")
            holder.runSearch()
            holder.updateSearchQuery("Etobicoke")
            holder.runSearch()
            holder.selectSuggestion(listed)
            holder.updateSearchQuery("Sudbury")
            holder.runSearch()

            assertEquals(listOf("session-1", "session-1", "session-2"), repository.mapSearches.map { it.second })
            assertEquals(etobicoke, holder.state.value.selectedPlace)
            assertTrue(repository.resolves.isEmpty(), "a suggestion with its point needs no resolve")
        }

    @Test
    fun aSuggestionWithoutAPointIsResolvedFirst() =
        runTest {
            val idOnly = PlaceSuggestionDto(placeId = "ext:xclub", primaryText = "Xclub")
            val repository = MapPickerFakeRepository(resolve = AppResult.Success(etobicoke))
            val holder = TravelLocationStateHolder(repository, sessionTokenFactory = { "session-1" })

            holder.selectSuggestion(idOnly)

            assertEquals(listOf("ext:xclub" to "session-1"), repository.resolves)
            assertEquals(etobicoke, holder.state.value.selectedPlace)
            assertFalse(holder.state.value.pinMoved)
        }

    @Test
    fun aMovedPinSettlesOnItsCellAndIsWhatBrowsingSends() =
        runTest {
            val repository =
                MapPickerFakeRepository(
                    browse = AppResult.Success(BrowseLocationDto(browseToken = "b1.x", city = "Etobicoke", expiresAt = "2026-11-30T00:00:00Z")),
                )
            val holder = TravelLocationStateHolder(repository)
            holder.selectPlace(etobicoke)

            holder.movePin(43.63876, -79.53700)

            val moved = assertNotNull(holder.state.value.selectedPlace)
            assertTrue(holder.state.value.pinMoved)
            assertEquals(MapPoint(43.63876, -79.53700).snapped(), MapPoint(moved.latitude, moved.longitude))
            assertEquals("Etobicoke", moved.city, "labels wait for the server to name the place")

            assertTrue(holder.startBrowse(moved))
            val sent = repository.browseRequests.single()
            assertEquals(moved.latitude, sent.latitude)
            assertEquals(moved.longitude, sent.longitude)
        }

    @Test
    fun movingThePinWithNothingSelectedDoesNothing() {
        val holder = TravelLocationStateHolder(MapPickerFakeRepository())
        holder.movePin(43.6, -79.5)
        assertNull(holder.state.value.selectedPlace)
        assertFalse(holder.state.value.pinMoved)
    }

    @Test
    fun theMapNeedsAFullySpecifiedPmtilesUrl() {
        val renderer = MapPickerNoopRenderer()
        assertNull(DestinationMapAccess.fromTilesUrl(renderer, null))
        assertNull(DestinationMapAccess.fromTilesUrl(renderer, "  "))
        assertNull(DestinationMapAccess.fromTilesUrl(renderer, "https://tiles.example.com/basemap.pmtiles"), "the pmtiles:// prefix is required")
        assertNull(DestinationMapAccess.fromTilesUrl(null, "pmtiles://https://tiles.example.com/basemap.pmtiles"))
        val access = assertNotNull(DestinationMapAccess.fromTilesUrl(renderer, " pmtiles://https://tiles.example.com/v4/basemap.pmtiles "))
        assertEquals("https://tiles.example.com/v4/fonts/{fontstack}/{range}.pbf", access.glyphsUrl)
        val style = access.resolveStyle("""{"glyphs":"{{PYNAPLI_MAP_GLYPHS_URL}}","url":"{{PYNAPLI_MAP_TILES_URL}}"}""")
        assertEquals(
            """{"glyphs":"https://tiles.example.com/v4/fonts/{fontstack}/{range}.pbf","url":"pmtiles://https://tiles.example.com/v4/basemap.pmtiles"}""",
            style,
        )
    }

    @Test
    fun aCameraReportsMetresPerPixel() {
        // Zoom 0 at the equator: one 512-unit tile spans the Earth.
        val perPixel = MapCamera(MapPoint(0.0, 0.0), zoom = 0.0).metersPerPixel()
        assertTrue(perPixel in 78_000.0..78_400.0)
        // Each zoom level halves it.
        assertTrue(MapCamera(MapPoint(0.0, 0.0), zoom = 1.0).metersPerPixel() in 39_000.0..39_200.0)
    }
}

private class MapPickerNoopRenderer : DestinationMapRenderer {
    @androidx.compose.runtime.Composable
    override fun Map(
        styleJson: String,
        center: MapPoint,
        onCameraIdle: (MapCamera) -> Unit,
        modifier: androidx.compose.ui.Modifier,
    ) = Unit
}

private class MapPickerFakeRepository(
    private val mapSearch: AppResult<PlaceSuggestionsDto> = AppResult.Failure(AppError("NOT_SUPPORTED", "Not available.")),
    private val resolve: AppResult<TravelPlaceDto> = AppResult.Failure(AppError("NOT_SUPPORTED", "Not available.")),
    private val browse: AppResult<BrowseLocationDto> = AppResult.Failure(AppError("NOT_SUPPORTED", "Not available.")),
) : TravelLocationRepository {
    val mapSearches = mutableListOf<Pair<String, String>>()
    val resolves = mutableListOf<Pair<String, String>>()
    val browseRequests = mutableListOf<SetTravelLocationRequestDto>()
    var directorySearches = 0

    override suspend fun getCurrent(): AppResult<TravelLocationDto?> = AppResult.Success(null)

    override suspend fun setActive(request: SetTravelLocationRequestDto): AppResult<TravelLocationDto> = AppResult.Failure(AppError("NOT_SUPPORTED", "Not available."))

    override suspend fun clear(): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun searchPlaces(query: String): AppResult<TravelPlaceSearchResponseDto> {
        directorySearches += 1
        return AppResult.Success(
            TravelPlaceSearchResponseDto(
                listOf(
                    TravelPlaceDto(
                        displayName = "Etobicoke, Ontario, CA",
                        city = "Etobicoke",
                        region = "Ontario",
                        country = "CA",
                        latitude = 43.65,
                        longitude = -79.57,
                    ),
                ),
            ),
        )
    }

    override suspend fun searchMapPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<PlaceSuggestionsDto> {
        mapSearches += query to sessionToken
        return mapSearch
    }

    override suspend fun resolveMapPlace(
        placeId: String,
        sessionToken: String,
    ): AppResult<TravelPlaceDto> {
        resolves += placeId to sessionToken
        return resolve
    }

    override suspend fun startBrowse(request: SetTravelLocationRequestDto): AppResult<BrowseLocationDto> {
        browseRequests += request
        return browse
    }
}
