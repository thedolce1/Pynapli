package com.pynapli.server.location

import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.grantTestPlan
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.network.dto.PlanTravelTripRequestDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G3-F privacy follow-up (V133): a Travel point or planned trip dropped on a hotel is stored twice.
 * Locals are matched and measured against the labelled directory city's point (here "Near Toronto",
 * ~12 km from the hotel), never the hotel's cell; the traveller's own Grid is centred on the pin.
 */
class TravelPublicPointIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val traveller = UUID.fromString("00000000-0000-0000-0000-00000000f701")
        val hotelLocal = UUID.fromString("00000000-0000-0000-0000-00000000f702")
        // A hotel beside a venue in Etobicoke. The directory knows only Toronto, ~12 km away.
        val hotel = SetTravelLocationRequestDto(latitude = 43.6387, longitude = -79.5370, city = "Xclub")

        fun seed(): Pair<TravelLocationService, GridService> {
            val places = JdbcTravelPlaceRepository(dataSource)
            runBlocking {
                places.replaceDataset(
                    "public-point-fixture",
                    sequenceOf(TravelPlaceRow("city", "CA", null, "Toronto", "Toronto", "Ontario", 43.70011, -79.4163, 2_600_000)),
                )
            }
            // The traveller lives in Sudbury; the local lives at the hotel.
            dataSource.insertDiscoverableUser(traveller, "Traveller", age = 40, longitude = -80.99001, latitude = 46.49)
            dataSource.insertDiscoverableUser(hotelLocal, "Local", age = 38, longitude = -79.5370, latitude = 43.6387)
            // RT-2 (R2): Travel and planned trips count only while the owner's plan holds them.
            dataSource.grantTestPlan(traveller, "select")
            val travel = TravelLocationService(JdbcTravelLocationRepository(dataSource), placeRepository = places)
            val grid =
                GridService(
                    repository = JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO),
                    subscriptionService = SubscriptionService(StaticSubscriptionRepository(), entitlementCacheTtl = Duration.ZERO),
                )
            return travel to grid
        }

        "an active Travel pin is seen by locals at the city's point; the traveller's own Grid uses the pin" {
            runBlocking {
                val (travel, grid) = seed()
                val current = travel.set(traveller, hotel)

                assertEquals("Near Toronto", current.city, "a venue name never labels the trip")
                assertEquals(BrowseCenter.cellOf(43.6387, -79.5370).latitude, current.latitude, "the owner sees their own pin")
                val stored = dataSource.publicPointTestTravelPoints(traveller)
                assertEquals(BrowseCenter.cellOf(43.70011, -79.4163), stored.first, "others: the city's cell")
                assertEquals(BrowseCenter.cellOf(43.6387, -79.5370), stored.second, "own: the pin's cell")

                // The local at the hotel: not within 5 km of the traveller (the city is ~12 km away)...
                val near = grid.queryGrid(hotelLocal, GridQueryRequestDto(radiusMeters = 5_000, limit = 30))
                // A two-person test area widens past 5 km (sparse-area rule); either way the traveller is
                // never placed at the hotel: absent, or only on a widened page and ~12 km away.
                near.items.singleOrNull { it.userId == traveller.toString() }?.let { card ->
                    assertTrue(near.widened, "inside 5 km only on a widened page")
                    assertTrue(assertNotNull(card.distanceMeters) >= 10_000, "the hotel's cell never reaches locals, got ${card.distanceMeters}")
                }
                // ...and further out, measured from the city, not the hotel.
                val wide = grid.queryGrid(hotelLocal, GridQueryRequestDto(radiusMeters = 25_000, limit = 30))
                val card = assertNotNull(wide.items.singleOrNull { it.userId == traveller.toString() })
                assertTrue(assertNotNull(card.distanceMeters) >= 10_000, "distance from the city point, got ${card.distanceMeters}")

                // The traveller's own Grid is centred on the pin: the hotel local is right there.
                val own = grid.queryGrid(traveller, GridQueryRequestDto(radiusMeters = 5_000, limit = 30))
                val local = assertNotNull(own.items.singleOrNull { it.userId == hotelLocal.toString() })
                assertTrue(assertNotNull(local.distanceMeters) < 2_000, "own centre is the pin, got ${local.distanceMeters}")
            }
        }

        "an announced trip to the hotel is Visiting soon for locals around the city, never at the hotel's cell" {
            runBlocking {
                val (travel, grid) = seed()
                val start = LocalDate.now(ZoneOffset.UTC).plusDays(3)
                TravelTripService(dataSource, travel).plan(
                    traveller,
                    PlanTravelTripRequestDto(
                        latitude = hotel.latitude,
                        longitude = hotel.longitude,
                        city = hotel.city,
                        startsOn = start.toString(),
                        endsOn = start.plusDays(2).toString(),
                        timezone = "UTC",
                        announce = true,
                    ),
                )
                val trip = dataSource.publicPointTestTripPoints(traveller)
                assertEquals(BrowseCenter.cellOf(43.70011, -79.4163), trip.first, "locals: the city's cell")
                assertEquals(BrowseCenter.cellOf(43.6387, -79.5370), trip.second, "the planner's pin, for when the trip starts")

                val near = grid.queryGrid(hotelLocal, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, visitingSoonOnly = true))
                assertFalse(near.items.any { it.userId == traveller.toString() })
                val wide = grid.queryGrid(hotelLocal, GridQueryRequestDto(radiusMeters = 25_000, limit = 30, visitingSoonOnly = true))
                assertTrue(wide.items.any { it.userId == traveller.toString() })
            }
        }
    })

/** (geom, own_geom) of the traveller's active row, as cells. */
private fun DataSource.publicPointTestTravelPoints(userId: UUID): Pair<BrowseCenter, BrowseCenter> =
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                SELECT ST_Y(geom::geometry), ST_X(geom::geometry), ST_Y(own_geom::geometry), ST_X(own_geom::geometry)
                FROM travel_locations WHERE user_id = ? AND status = 'active'
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    check(rs.next())
                    BrowseCenter.cellOf(rs.getDouble(1), rs.getDouble(2)) to BrowseCenter.cellOf(rs.getDouble(3), rs.getDouble(4))
                }
            }
    }

/** (latitude/longitude, own_latitude/own_longitude) of the traveller's planned trip, as cells. */
private fun DataSource.publicPointTestTripPoints(userId: UUID): Pair<BrowseCenter, BrowseCenter> =
    connection.use { connection ->
        connection
            .prepareStatement("SELECT latitude, longitude, own_latitude, own_longitude FROM travel_trips WHERE user_id = ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    check(rs.next())
                    BrowseCenter.cellOf(rs.getDouble(1), rs.getDouble(2)) to BrowseCenter.cellOf(rs.getDouble(3), rs.getDouble(4))
                }
            }
    }
