package com.pynapli.server.location

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.safety.AccountRiskStateRecord
import com.pynapli.server.safety.RateLimitCounter
import com.pynapli.server.safety.RateLimitRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.network.dto.BrowseLocationDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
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
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G3-C browse endpoint (G3-F: a pin may go anywhere): the point is snapped to its cell, labelled from
 * the nearest directory place (or "Near <place>"), checked there, every plan gets 12 a day, accounts
 * restricted from Travel mode can't browse, and the route answers over HTTP.
 */
class DestinationBrowseServiceTest {
    private val viewer = UUID.fromString("00000000-0000-0000-0000-00000000c601")
    private val clock = Clock.fixed(Instant.parse("2026-11-27T18:00:00Z"), ZoneOffset.UTC)
    private val codec = BrowseTokenCodec("browse-service-test-secret")

    // The Strip, as the travel directory has it; the picked point is about 2 km away.
    private val strip =
        TravelPlaceRecord(
            kind = "city",
            countryCode = "US",
            postalCode = null,
            name = "Las Vegas",
            region = "Nevada",
            latitude = 36.17497,
            longitude = -115.13722,
        )
    private val picked = SetTravelLocationRequestDto(latitude = 36.19, longitude = -115.13, city = "Vegas!!", region = "NV", country = "US")

    private fun service(
        places: TravelPlaceRepository? = BrowseTestPlaces(strip),
        rateLimitService: RateLimitService? = null,
        riskPolicyService: RiskPolicyService? = null,
        regionPolicy: TravelRegionPolicy = EmptyTravelRegionPolicy,
    ): DestinationBrowseService =
        DestinationBrowseService(
            travelLocationService = TravelLocationService(BrowseTestTravelRepository(), regionPolicy = regionPolicy, placeRepository = places),
            tokenCodec = codec,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            clock = clock,
        )

    @Test
    fun aDroppedPinIsBrowsedAtItsOwnCellAndLabelledFromTheNearbyPlace() =
        runBlocking {
            val browse = service().start(viewer, picked)

            assertEquals("Las Vegas", browse.city, "labels come from the directory, not the client")
            assertEquals("Nevada", browse.region)
            val center = assertNotNull(codec.decode(browse.browseToken, viewer, clock.instant()))
            assertEquals(BrowseCenter.cellOf(picked.latitude, picked.longitude), center, "the centre is the pin's cell, not the city's")
        }

    @Test
    fun aPinFarFromANamedPlaceIsLabelledNearTheClosestOne() =
        runBlocking {
            // About 20 km out in the desert: no place within ~5 km, Las Vegas within ~50 km.
            val desert = picked.copy(latitude = 36.35, longitude = -115.30, city = "Xclub")
            val browse = service().start(viewer, desert)

            assertEquals("Near Las Vegas", browse.city, "a venue name the client sent never becomes the label")
            val center = assertNotNull(codec.decode(browse.browseToken, viewer, clock.instant()))
            assertEquals(BrowseCenter.cellOf(36.35, -115.30), center)
        }

    @Test
    fun aPinIsLabelledByTheNearestCityNeverAPostalPlaceName() =
        runBlocking {
            // A postal centroid nearer the pin than the city's own row: its postal place name must not
            // become the label.
            val postal = strip.copy(kind = "postal", postalCode = "89109", name = "Las Vegas (Paradise / Strip)", latitude = 36.19, longitude = -115.13)
            val places = BrowseTestCityAndPostal(city = strip, postal = postal)
            val browse = service(places = places).start(viewer, picked)
            assertEquals("Las Vegas", browse.city)
        }

    @Test
    fun aPinNowhereNearTheDirectoryIsStillBrowsableWhenNoRegionRuleIsSet() =
        runBlocking {
            val browse = service(places = BrowseTestPlaces(null)).start(viewer, picked)

            assertEquals("Vegas!!", browse.city, "without a directory place the client's own label stands")
            val center = assertNotNull(codec.decode(browse.browseToken, viewer, clock.instant()))
            assertEquals(BrowseCenter.cellOf(picked.latitude, picked.longitude), center)
        }

    @Test
    fun aPinWhoseCountryIsUnknownIsRefusedWhileARegionRuleIsSet() =
        runBlocking {
            val error =
                assertFailsWith<TravelLocationException> {
                    service(places = BrowseTestPlaces(null), regionPolicy = ConfiguredTravelRegionPolicy.parse("AE=blocked")).start(viewer, picked)
                }
            assertEquals("TRAVEL_REGION_UNAVAILABLE", error.code, "fails closed: the unknown place could be a restricted one")
        }

    @Test
    fun theRegionPolicyIsAppliedToThePinnedPlace() =
        runBlocking {
            // Blocks only the directory's name for the place: the client's label alone would pass.
            val policy =
                TravelRegionPolicy { ref ->
                    if (ref.city == "Las Vegas") TravelRegionRequirement.Blocked else TravelRegionRequirement.None
                }
            val error = assertFailsWith<TravelLocationException> { service(regionPolicy = policy).start(viewer, picked) }
            assertEquals("TRAVEL_REGION_UNAVAILABLE", error.code)
        }

    @Test
    fun everyPlanGetsTwelveDestinationsADay() =
        runBlocking {
            val browse = service(rateLimitService = RateLimitService(BrowseTestCountingRateLimits()))
            repeat(12) { browse.start(viewer, picked) }
            val error = assertFailsWith<TravelLocationException> { browse.start(viewer, picked) }
            assertEquals("TRAVEL_BROWSE_LIMITED", error.code)
        }

    @Test
    fun anAccountRestrictedFromTravelModeCantBrowse() =
        runBlocking {
            val friction =
                RiskPolicyService(loadRiskState = { userId ->
                    AccountRiskStateRecord(
                        userId = userId,
                        score = 60,
                        tier = "friction",
                        lastEventAt = null,
                        lastReviewedAt = null,
                        updatedAt = Instant.parse("2026-11-27T00:00:00Z"),
                    )
                })
            val error = assertFailsWith<TravelLocationException> { service(riskPolicyService = friction).start(viewer, picked) }
            assertEquals("RISK_RESTRICTED", error.code)
        }

    @Test
    fun theBrowseRouteAnswersASealedTokenOverHttp() =
        testApplication {
            val token = "browse-route-token"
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
            val places = BrowseTestPlaces(strip)
            application {
                configureSerialization()
                configureStatusPages()
                configureTravelLocationRoutes(
                    authService = auth,
                    travelLocationService = TravelLocationService(BrowseTestTravelRepository(), placeRepository = places),
                    travelPlaceSearchService = TravelPlaceSearchService(places),
                    destinationBrowseService = service(places = places),
                )
            }
            val json = Json { ignoreUnknownKeys = true }
            val body = json.encodeToString(SetTravelLocationRequestDto.serializer(), picked)

            val ok =
                client.post("/v1/location/browse") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            assertEquals(HttpStatusCode.OK, ok.status)
            val browse = json.decodeFromString(BrowseLocationDto.serializer(), ok.bodyAsText())
            assertEquals("Las Vegas", browse.city)
            assertTrue(browse.browseToken.startsWith("b1."))

            val anonymous =
                client.post("/v1/location/browse") {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        }
}

/** A one-place travel directory ([place] null: nothing near anywhere). */
private class BrowseTestPlaces(
    private val place: TravelPlaceRecord?,
) : TravelPlaceRepository {
    override suspend fun searchCities(
        namePrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = listOfNotNull(place)

    override suspend fun searchPostal(
        postalPrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = emptyList()

    override suspend fun nearestCountryCode(
        latitude: Double,
        longitude: Double,
    ): String? = place?.countryCode

    override suspend fun nearestPlace(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord? = place?.takeIf { kotlin.math.abs(it.latitude - latitude) <= maxDegrees && kotlin.math.abs(it.longitude - longitude) <= maxDegrees }

    override suspend fun loadedDatasetVersion(): String? = "test"

    override suspend fun replaceDataset(
        version: String,
        rows: Sequence<TravelPlaceRow>,
    ): Int = 0
}

/** A city and a postal centroid; the centroid is always the nearest place of any kind. */
private class BrowseTestCityAndPostal(
    private val city: TravelPlaceRecord,
    private val postal: TravelPlaceRecord,
) : TravelPlaceRepository {
    override suspend fun searchCities(
        namePrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = listOf(city)

    override suspend fun searchPostal(
        postalPrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> = listOf(postal)

    override suspend fun nearestCountryCode(
        latitude: Double,
        longitude: Double,
    ): String = city.countryCode

    override suspend fun nearestPlace(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord = postal

    override suspend fun nearestCity(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord = city

    override suspend fun loadedDatasetVersion(): String? = "test"

    override suspend fun replaceDataset(
        version: String,
        rows: Sequence<TravelPlaceRow>,
    ): Int = 0
}

/** Browsing never touches Travel mode storage: every write here fails the test. */
private class BrowseTestTravelRepository : TravelLocationRepository {
    override suspend fun findActive(userId: UUID): TravelLocationRecord? = null

    override suspend fun setActive(
        userId: UUID,
        request: TravelLocationUpsert,
        now: Instant,
    ): TravelLocationRecord = error("browsing must not write Travel mode")

    override suspend fun clearActive(
        userId: UUID,
        now: Instant,
    ): Boolean = error("browsing must not write Travel mode")

    override suspend fun countActivationsSince(
        userId: UUID,
        since: Instant,
    ): Int = 0
}

private class BrowseTestCountingRateLimits : RateLimitRepository {
    private val counts = mutableMapOf<String, Long>()

    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter {
        val next = (counts[key] ?: 0L) + 1
        counts[key] = next
        return RateLimitCounter(count = next, ttlSeconds = windowSeconds)
    }

    override suspend fun current(key: String): RateLimitCounter? = counts[key]?.let { RateLimitCounter(count = it, ttlSeconds = 86_400) }
}
