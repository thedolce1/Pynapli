package com.pynapli.server.grid

import com.pynapli.server.location.BrowseTokenCodec
import com.pynapli.server.location.DestinationBrowseService
import com.pynapli.server.location.JdbcTravelLocationRepository
import com.pynapli.server.location.TravelLocationService
import com.pynapli.server.location.asResolver
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G3-C "Browse a city": any plan ranks a destination's Grid from a sealed browse token. Browsing is
 * viewer-only: it writes no Travel mode row, the browser never appears in the destination's Grid, its
 * cursors never continue nearby (or the reverse), and a token is bound to the viewer who started it.
 * The browse endpoint has no plan gate at all (DestinationBrowseService); every viewer here is on
 * Free, and the Select-only part (reaching people there) is pinned in DestinationReachIntegrationTest.
 */
class GridBrowseDestinationIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val viewer = UUID.fromString("00000000-0000-0000-0000-00000000c301")
        val sfLocal = UUID.fromString("00000000-0000-0000-0000-00000000c302")
        val nycLocal = UUID.fromString("00000000-0000-0000-0000-00000000c303")
        val otherViewer = UUID.fromString("00000000-0000-0000-0000-00000000c304")
        val nyc = SetTravelLocationRequestDto(latitude = 40.7128, longitude = -74.0060, city = "New York", region = "NY", country = "US")
        val clock = Clock.fixed(Instant.parse("2026-11-27T18:00:00Z"), ZoneOffset.UTC)
        val codec = BrowseTokenCodec("grid-browse-test-secret")

        fun browseService(at: Clock = clock): DestinationBrowseService =
            DestinationBrowseService(
                travelLocationService = TravelLocationService(JdbcTravelLocationRepository(dataSource)),
                tokenCodec = codec,
                clock = at,
            )

        fun gridService(
            cacheTtl: Duration,
            at: Clock = clock,
        ): GridService =
            GridService(
                repository = JdbcGridRepository(dataSource, rankCacheTtl = cacheTtl),
                // Every viewer here is on Free (no subscription row): browsing needs no plan.
                subscriptionService = SubscriptionService(StaticSubscriptionRepository(), entitlementCacheTtl = Duration.ZERO),
                browseCenters = browseService(at).asResolver(),
                clock = at,
            )

        fun seedTwoCities() {
            dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.4194, latitude = 37.7749)
            dataSource.insertDiscoverableUser(sfLocal, "Sam", age = 33, longitude = -122.4195, latitude = 37.7750)
            dataSource.insertDiscoverableUser(nycLocal, "Maya", age = 34, longitude = -74.0060, latitude = 40.7128)
        }

        "a browse token ranks the destination's Grid, with distances from the destination, cached or not" {
            runBlocking {
                seedTwoCities()
                val token = browseService().start(viewer, nyc).browseToken

                for (ttl in listOf(Duration.ZERO, Duration.ofMinutes(5))) {
                    val answer = gridService(ttl).queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                    assertEquals(listOf(nycLocal.toString()), answer.items.map { it.userId }, "cacheTtl=$ttl")
                    val distance = assertNotNull(answer.items.single().distanceMeters, "cacheTtl=$ttl")
                    assertTrue(distance < 5_000, "distance is from the browse centre, not the viewer's home (cacheTtl=$ttl)")
                }
                // Without the token the same viewer is back to nearby.
                val nearby = gridService(Duration.ZERO).queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30))
                assertEquals(listOf(sfLocal.toString()), nearby.items.map { it.userId })
            }
        }

        // G3-G: the 250 and 500 km steps are for a member's own home area. A browse asking for 500 km
        // searches 100 km from the destination (Grid and count alike), and its sparse ladder stops there.
        "a browsed city is searched at most 100 km out, whatever radius is asked" {
            runBlocking {
                seedTwoCities()
                // Philadelphia, ~130 km from New York: inside 250 km, outside 100 km.
                val philly = UUID.fromString("00000000-0000-0000-0000-00000000c3a1")
                dataSource.insertDiscoverableUser(philly, "Pat", age = 35, longitude = -75.1652, latitude = 39.9526)
                val token = browseService().start(viewer, nyc).browseToken
                val grid = gridService(Duration.ZERO)

                val wide = grid.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 500_000, limit = 30, browseToken = token))
                assertEquals(listOf(nycLocal.toString()), wide.items.map { it.userId })
                val sparse = grid.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                assertFalse(sparse.items.any { it.userId == philly.toString() }, "a browse widens no farther than 100 km")
                assertEquals(1, grid.countGrid(viewer, GridQueryRequestDto(radiusMeters = 500_000, browseToken = token)).count)
                // At home the same 500 km request reaches Philadelphia's distance class freely (no browse).
                val home = grid.queryGrid(nycLocal, GridQueryRequestDto(radiusMeters = 500_000, limit = 30))
                assertTrue(home.items.any { it.userId == philly.toString() })
            }
        }

        "browsing writes no Travel mode and the browser never appears at the destination" {
            runBlocking {
                seedTwoCities()
                val token = browseService().start(viewer, nyc).browseToken
                gridService(Duration.ZERO).queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))

                assertFalse(dataSource.browseTestHasTravelRow(viewer), "browsing must not write travel_locations")
                // The New York local's own Grid, at every radius step up to 100 km: no browser there.
                val local = gridService(Duration.ZERO).queryGrid(nycLocal, GridQueryRequestDto(radiusMeters = 100_000, limit = 60))
                assertFalse(local.items.any { it.userId == viewer.toString() })
                // And the browser is still found at home by an SF local.
                val home = gridService(Duration.ZERO).queryGrid(sfLocal, GridQueryRequestDto(radiusMeters = 5_000, limit = 30))
                assertTrue(home.items.any { it.userId == viewer.toString() })
            }
        }

        "a browse cursor never continues nearby, and a nearby cursor never continues a browse" {
            runBlocking {
                seedTwoCities()
                // Enough people in New York that a 30-card page has a next cursor.
                repeat(40) { index ->
                    val id = UUID.fromString("00000000-0000-0000-0000-0000000d%04d".format(index))
                    dataSource.insertDiscoverableUser(id, "NY $index", age = 30, longitude = -74.0060 + index * 0.0001, latitude = 40.7128)
                }
                repeat(40) { index ->
                    val id = UUID.fromString("00000000-0000-0000-0000-0000000e%04d".format(index))
                    dataSource.insertDiscoverableUser(id, "SF $index", age = 30, longitude = -122.4194 + index * 0.0001, latitude = 37.7749)
                }
                val service = gridService(Duration.ZERO)
                val token = browseService().start(viewer, nyc).browseToken
                val browsing = service.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                val browseCursor = assertNotNull(browsing.nextCursor)
                val nearby = service.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30))
                val nearbyCursor = assertNotNull(nearby.nextCursor)

                val crossed =
                    assertFailsWith<GridException> {
                        service.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, cursor = browseCursor))
                    }
                assertEquals("INVALID_GRID_CURSOR", crossed.code)
                val reversed =
                    assertFailsWith<GridException> {
                        service.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, cursor = nearbyCursor, browseToken = token))
                    }
                assertEquals("INVALID_GRID_CURSOR", reversed.code)
                // The browse cursor does continue its own destination.
                val next = service.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, cursor = browseCursor, browseToken = token))
                assertTrue(next.items.isNotEmpty())
                assertTrue(next.items.none { card -> card.userId in browsing.items.map { it.userId } })
            }
        }

        "a token is bound to its viewer and expires" {
            runBlocking {
                seedTwoCities()
                dataSource.insertDiscoverableUser(otherViewer, "Other", age = 40, longitude = -122.4196, latitude = 37.7751)
                val token = browseService().start(viewer, nyc).browseToken

                val foreign =
                    assertFailsWith<GridException> {
                        gridService(Duration.ZERO).queryGrid(otherViewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                    }
                assertEquals("INVALID_BROWSE_TOKEN", foreign.code)

                val later = Clock.offset(clock, DestinationBrowseService.TOKEN_TTL.plusMinutes(1))
                val expired =
                    assertFailsWith<GridException> {
                        gridService(Duration.ZERO, at = later).queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                    }
                assertEquals("INVALID_BROWSE_TOKEN", expired.code)
            }
        }

        "Visiting soon is never browsed: it lists trips into the viewer's own area" {
            runBlocking {
                seedTwoCities()
                val comingHome = UUID.fromString("00000000-0000-0000-0000-00000000c306")
                val comingToBrowsed = UUID.fromString("00000000-0000-0000-0000-00000000c307")
                dataSource.insertDiscoverableUser(comingHome, "Ana", age = 32, longitude = 2.3522, latitude = 48.8566)
                dataSource.insertDiscoverableUser(comingToBrowsed, "Lea", age = 33, longitude = 2.3523, latitude = 48.8567)
                val start =
                    java.time.LocalDate
                        .now(ZoneOffset.UTC)
                        .plusDays(2)
                dataSource.browseTestInsertTrip(comingHome, start, latitude = 37.7749, longitude = -122.4194)
                dataSource.browseTestInsertTrip(comingToBrowsed, start, latitude = 40.7128, longitude = -74.0060)
                val token = browseService().start(viewer, nyc).browseToken

                val soon =
                    gridService(Duration.ZERO).queryGrid(
                        viewer,
                        GridQueryRequestDto(radiusMeters = 5_000, limit = 30, visitingSoonOnly = true, browseToken = token),
                    )

                assertEquals(listOf(comingHome.toString()), soon.items.map { it.userId })
            }
        }

        "a browsing viewer with no location of their own is still answered LOCATION_REQUIRED" {
            runBlocking {
                seedTwoCities()
                val token = browseService().start(viewer, nyc).browseToken
                dataSource.browseTestDeleteLocation(viewer)

                val error =
                    assertFailsWith<GridException> {
                        gridService(Duration.ZERO).queryGrid(viewer, GridQueryRequestDto(radiusMeters = 5_000, limit = 30, browseToken = token))
                    }
                assertEquals("LOCATION_REQUIRED", error.code)
            }
        }
    })

private fun DataSource.browseTestHasTravelRow(userId: UUID): Boolean =
    connection.use { connection ->
        connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM travel_locations WHERE user_id = ?)").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
    }

private fun DataSource.browseTestDeleteLocation(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("DELETE FROM user_locations WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.browseTestInsertTrip(
    userId: UUID,
    startsOn: java.time.LocalDate,
    latitude: Double,
    longitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO travel_trips (id, user_id, city, latitude, longitude, starts_on, ends_on, timezone, announce_to_locals)
                VALUES (?, ?, 'Trip', ?, ?, ?, ?, 'UTC', true)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setDouble(3, latitude)
                statement.setDouble(4, longitude)
                statement.setDate(5, java.sql.Date.valueOf(startsOn))
                statement.setDate(6, java.sql.Date.valueOf(startsOn.plusDays(3)))
                statement.executeUpdate()
            }
    }
}
