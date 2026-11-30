package com.pynapli.server.location

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.RateLimitCounter
import com.pynapli.server.safety.RateLimitRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.core.config.LegalLinks
import com.pynapli.shared.network.dto.PlaceResolveRequestDto
import com.pynapli.shared.network.dto.PlaceSearchRequestDto
import com.pynapli.shared.network.dto.PlaceSuggestionsDto
import com.pynapli.shared.network.dto.TravelPlaceDto
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G3-F map picker search: the default provider over the travel directory forgives venue words,
 * region/country words and a typo; suggestions carry snapped points with city-level labels; only a
 * random UUID session token is accepted; blocked countries are left out; both calls are rate-limited
 * and answer over HTTP. A provider that knows only ids is resolved through the same service.
 */
class DestinationPlaceSearchServiceTest {
    private val viewer = UUID.fromString("00000000-0000-0000-0000-00000000f601")
    private val session = "4f1c2a3b-5d6e-4f70-8a9b-0c1d2e3f4a5b"

    private fun city(
        name: String,
        region: String?,
        countryCode: String,
        latitude: Double,
        longitude: Double,
    ) = TravelPlaceRecord(kind = "city", countryCode = countryCode, postalCode = null, name = name, region = region, latitude = latitude, longitude = longitude)

    // Largest first, as the directory orders them.
    private val toronto = city("Toronto", "Ontario", "CA", 43.70011, -79.4163)
    private val etobicoke = city("Etobicoke", "Ontario", "CA", 43.65421, -79.56711)
    private val london = city("London", "England", "GB", 51.50853, -0.12574)
    private val londonOntario = city("London", "Ontario", "CA", 42.98339, -81.23304)
    private val sudbury = city("Sudbury", "Ontario", "CA", 46.49, -80.99001)
    private val dubai = city("Dubai", "Dubai", "AE", 25.07725, 55.30927)
    private val stLouis = city("St. Louis", "Missouri", "US", 38.62727, -90.19789)
    private val directory = PlaceSearchTestDirectory(listOf(toronto, london, londonOntario, etobicoke, sudbury, dubai, stLouis))

    private fun service(
        provider: PlaceSearchProvider = DirectoryPlaceSearchProvider(directory),
        rateLimitService: RateLimitService? = null,
        regionPolicy: TravelRegionPolicy = EmptyTravelRegionPolicy,
        places: TravelPlaceRepository? = directory,
    ) = DestinationPlaceSearchService(provider = provider, rateLimitService = rateLimitService, regionPolicy = regionPolicy, placeRepository = places)

    @Test
    fun aVenueAndCityQueryFindsTheCityWithASnappedPoint() =
        runBlocking {
            // The founder's scenario: a hotel beside Xclub in Etobicoke. The directory knows Etobicoke;
            // the pin is then nudged onto the venue on the map.
            val result = service().search(viewer, "Xclub Etobicoke", session)

            val suggestion = result.items.single()
            assertEquals("Etobicoke", suggestion.primaryText)
            assertEquals("Ontario, CA", suggestion.secondaryText)
            val place = assertNotNull(suggestion.place)
            val cell = BrowseCenter.cellOf(etobicoke.latitude, etobicoke.longitude)
            assertEquals(cell.latitude, place.latitude)
            assertEquals(cell.longitude, place.longitude)
            assertEquals("Etobicoke", place.city)
            assertEquals(LegalLinks.GEONAMES_ATTRIBUTION, result.attribution)
        }

    @Test
    fun trailingWordsNarrowByRegionOrCountry() =
        runBlocking {
            assertEquals(listOf("Ontario, CA"), service().search(viewer, "london on", session).items.map { it.secondaryText })
            assertEquals(listOf("England, GB"), service().search(viewer, "London, GB", session).items.map { it.secondaryText })
            assertEquals(2, service().search(viewer, "london", session).items.size)
        }

    @Test
    fun namesWithPunctuationStillMatchAsTyped() =
        runBlocking {
            assertEquals(listOf("St. Louis"), service().search(viewer, "St. Louis", session).items.map { it.primaryText })
            assertEquals(listOf("St. Louis"), service().search(viewer, "st. louis missouri", session).items.map { it.primaryText })
        }

    @Test
    fun oneTypoIsForgiven() =
        runBlocking {
            assertEquals(
                "Sudbury",
                service()
                    .search(viewer, "sudbry", session)
                    .items
                    .firstOrNull()
                    ?.primaryText,
            )
            assertEquals(
                "Toronto",
                service()
                    .search(viewer, "tornto", session)
                    .items
                    .firstOrNull()
                    ?.primaryText,
            )
        }

    @Test
    fun aShortQueryCostsNothing() =
        runBlocking {
            val result = service(rateLimitService = RateLimitService(PlaceSearchTestCountingRateLimits(limitHit = true))).search(viewer, "x", session)
            assertTrue(result.items.isEmpty())
        }

    @Test
    fun aSessionTokenIsOptionalButMustBeAUuidWhenSent() =
        runBlocking {
            assertEquals(1, service().search(viewer, "Etobicoke", null).items.size)
            for (bad in listOf(viewer.toString().take(20), "user-$viewer", "not a uuid at all, really not one")) {
                val error = assertFailsWith<TravelLocationException> { service().search(viewer, "Etobicoke", bad) }
                assertEquals("INVALID_PLACES_SESSION", error.code)
            }
        }

    @Test
    fun aBlockedCountryIsLeftOutOfSearchAndRefusedOnResolve() =
        runBlocking {
            val blocking = service(regionPolicy = ConfiguredTravelRegionPolicy.parse("AE=blocked"))
            assertTrue(blocking.search(viewer, "Dubai", session).items.isEmpty())
            val id = assertNotNull(service().search(viewer, "Dubai", session).items.singleOrNull()).placeId
            val error = assertFailsWith<TravelLocationException> { blocking.resolve(viewer, id, session) }
            assertEquals("TRAVEL_REGION_UNAVAILABLE", error.code)
        }

    @Test
    fun aDirectoryIdResolvesBackToItsPlace() =
        runBlocking {
            val id =
                service()
                    .search(viewer, "Sudbury", session)
                    .items
                    .single()
                    .placeId
            val place = service().resolve(viewer, id, session)
            assertEquals("Sudbury", place.city)
            assertEquals(BrowseCenter.cellOf(sudbury.latitude, sudbury.longitude).latitude, place.latitude)
        }

    @Test
    fun malformedOrUnknownIdsAreRefused() =
        runBlocking {
            assertEquals("INVALID_PLACE_ID", assertFailsWith<TravelLocationException> { service().resolve(viewer, "../x?y=1", session) }.code)
            assertEquals("INVALID_PLACE_ID", assertFailsWith<TravelLocationException> { service().resolve(viewer, null, session) }.code)
            assertEquals("PLACE_NOT_FOUND", assertFailsWith<TravelLocationException> { service().resolve(viewer, "dir:10.00000,10.00000", session) }.code)
        }

    @Test
    fun anIdOnlyProviderIsResolvedWithCityLevelLabelsNeverTheVenue() =
        runBlocking {
            // A future provider (Photon, a geocoder) may list venues; the label stays the locality.
            val venue =
                PlaceCandidate(
                    placeId = "ext:xclub",
                    name = "Xclub",
                    locality = "Toronto",
                    region = "Ontario",
                    countryCode = "CA",
                    latitude = 43.6387642,
                    longitude = -79.5370018,
                )
            val provider = PlaceSearchTestIdOnlyProvider(venue)
            val listed = service(provider = provider).search(viewer, "Xclub", session).items.single()
            assertNull(listed.place, "an id-only provider's suggestion is resolved separately")
            assertEquals<List<String?>>(listOf(session), provider.sessions, "only the client's random token is passed on")

            val place = service(provider = provider).resolve(viewer, "ext:xclub", session)
            assertEquals("Toronto", place.city)
            assertEquals<Double?>(BrowseCenter.cellOf(43.6387642, -79.5370018).longitude, place.longitude)
        }

    @Test
    fun searchAndResolveAreRateLimited() =
        runBlocking {
            val limited = service(rateLimitService = RateLimitService(PlaceSearchTestCountingRateLimits(limitHit = true)))
            assertEquals("RATE_LIMITED", assertFailsWith<TravelLocationException> { limited.search(viewer, "Toronto", session) }.code)
            assertEquals("RATE_LIMITED", assertFailsWith<TravelLocationException> { limited.resolve(viewer, "dir:43.70011,-79.41630", session) }.code)
        }

    @Test
    fun editDistanceCountsSingleEdits() {
        assertEquals(0, DirectoryPlaceSearchProvider.editDistance("toronto", "toronto"))
        assertEquals(1, DirectoryPlaceSearchProvider.editDistance("toronto", "tornto"))
        assertEquals(2, DirectoryPlaceSearchProvider.editDistance("sudbury", "sdbry"))
    }

    @Test
    fun theRoutesAnswerOverHttp() =
        testApplication {
            val token = "places-route-token"
            val now = Instant.now()
            val auth =
                AuthService(
                    SingleSessionAuthRepository(
                        SessionRecord(
                            id = UUID.randomUUID(),
                            userId = viewer,
                            accessTokenHash = Sha256.hash(token),
                            refreshTokenHash = Sha256.hash("refresh-$token"),
                            accessExpiresAt = now.plus(1, ChronoUnit.HOURS),
                            refreshExpiresAt = now.plus(30, ChronoUnit.DAYS),
                            revokedAt = null,
                            userStatus = "active",
                        ),
                    ),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureTravelLocationRoutes(
                    authService = auth,
                    travelLocationService = TravelLocationService(PlaceSearchTestTravelRepository()),
                    travelPlaceSearchService = TravelPlaceSearchService(directory),
                    destinationPlaceSearchService = service(),
                )
            }
            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

            val search =
                client.post("/v1/places/search") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PlaceSearchRequestDto.serializer(), PlaceSearchRequestDto("Etobicoke", session)))
                }
            assertEquals(HttpStatusCode.OK, search.status)
            val suggestion = json.decodeFromString(PlaceSuggestionsDto.serializer(), search.bodyAsText()).items.single()
            assertEquals("Etobicoke", suggestion.primaryText)

            val resolve =
                client.post("/v1/places/resolve") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PlaceResolveRequestDto.serializer(), PlaceResolveRequestDto(suggestion.placeId, session)))
                }
            assertEquals(HttpStatusCode.OK, resolve.status)
            assertEquals("Etobicoke", json.decodeFromString(TravelPlaceDto.serializer(), resolve.bodyAsText()).city)

            val anonymous =
                client.post("/v1/places/search") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PlaceSearchRequestDto.serializer(), PlaceSearchRequestDto("Etobicoke")))
                }
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
            // The query is never read from the URL: the GET form is gone.
            val asUrl =
                client.get("/v1/places/search?q=Etobicoke") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            assertTrue(asUrl.status != HttpStatusCode.OK, "GET with the query in the URL must not answer")
        }
}

/** An in-memory travel directory with the real repository's prefix and nearest-place behaviour. */
private class PlaceSearchTestDirectory(
    private val places: List<TravelPlaceRecord>,
) : TravelPlaceRepository {
    override suspend fun searchCities(
        namePrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = places.filter { it.name.lowercase().startsWith(namePrefix.lowercase()) }.take(limit)

    override suspend fun searchPostal(
        postalPrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = emptyList()

    override suspend fun nearestCountryCode(
        latitude: Double,
        longitude: Double,
    ): String? = nearestPlace(latitude, longitude, 1.8)?.countryCode

    override suspend fun nearestPlace(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord? =
        places
            .filter { kotlin.math.abs(it.latitude - latitude) <= maxDegrees && kotlin.math.abs(it.longitude - longitude) <= maxDegrees }
            .minByOrNull { (it.latitude - latitude) * (it.latitude - latitude) + (it.longitude - longitude) * (it.longitude - longitude) }

    override suspend fun loadedDatasetVersion(): String? = "test"

    override suspend fun replaceDataset(
        version: String,
        rows: Sequence<TravelPlaceRow>,
    ): Int = 0
}

/** A provider that, like a commercial geocoder, lists ids only and resolves them on request. */
private class PlaceSearchTestIdOnlyProvider(
    private val venue: PlaceCandidate,
) : PlaceSearchProvider {
    val sessions = mutableListOf<String?>()
    override val attribution: String? = null

    override suspend fun search(
        query: String,
        sessionToken: String?,
        limit: Int,
    ): List<PlaceCandidate> {
        sessions += sessionToken
        return listOf(venue.copy(latitude = null, longitude = null))
    }

    override suspend fun resolve(
        placeId: String,
        sessionToken: String?,
    ): PlaceCandidate? = venue.takeIf { it.placeId == placeId }
}

private class PlaceSearchTestTravelRepository : TravelLocationRepository {
    override suspend fun findActive(userId: UUID): TravelLocationRecord? = null

    override suspend fun setActive(
        userId: UUID,
        request: TravelLocationUpsert,
        now: Instant,
    ): TravelLocationRecord = error("search never writes Travel mode")

    override suspend fun clearActive(
        userId: UUID,
        now: Instant,
    ): Boolean = false

    override suspend fun countActivationsSince(
        userId: UUID,
        since: Instant,
    ): Int = 0
}

/** Every counter is already past its limit when [limitHit]. */
private class PlaceSearchTestCountingRateLimits(
    private val limitHit: Boolean,
) : RateLimitRepository {
    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter = RateLimitCounter(count = if (limitHit) 1_000_000 else 1, ttlSeconds = windowSeconds)

    override suspend fun current(key: String): RateLimitCounter? = null
}
