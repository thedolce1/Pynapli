package com.pynapli.server.grid

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.GridQueryRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G3-G "rural and sparse areas, Grindr-style": a first page that would show fewer than 12 people
 * climbs the sparse ladder (100, 250, 500 km) and stops at the first step that fills or at 500 km; a
 * city viewer's first page fills at the radius asked and never widens. The 250 and 500 km steps run
 * the bounded nearest-first candidate pool (CoarseLocation.nearbyIdsSql), so this also runs that SQL.
 */
class GridSparseLadderIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // A rural viewer in the plains; at this latitude 1 degree of latitude is ~111 km.
        val ruralViewer = UUID.fromString("00000000-0000-0000-0000-0000000e0001")
        val at80Km = UUID.fromString("00000000-0000-0000-0000-0000000e0080")
        val at180Km = UUID.fromString("00000000-0000-0000-0000-0000000e0180")
        val at420Km = UUID.fromString("00000000-0000-0000-0000-0000000e0420")
        val at700Km = UUID.fromString("00000000-0000-0000-0000-0000000e0700")
        val ruralLongitude = -100.0
        val ruralLatitude = 45.0

        fun seedRural() {
            dataSource.insertDiscoverableUser(ruralViewer, "Rural", age = 40, longitude = ruralLongitude, latitude = ruralLatitude)
            dataSource.insertDiscoverableUser(at80Km, "Eighty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 0.72)
            dataSource.insertDiscoverableUser(at180Km, "OneEighty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 1.62)
            dataSource.insertDiscoverableUser(at420Km, "FourTwenty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 3.78)
            // Past the 500 km cap: never on the home Grid (Explore is for farther).
            dataSource.insertDiscoverableUser(at700Km, "SevenHundred", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 6.3)
        }

        fun sparseLadderService(cacheTtl: Duration = Duration.ZERO): GridService = GridService(JdbcGridRepository(dataSource, rankCacheTtl = cacheTtl))

        "a sparse rural first page climbs to 500 km, nearest first, and stops there" {
            runBlocking {
                seedRural()
                listOf(Duration.ZERO, Duration.ofMinutes(5)).forEach { ttl ->
                    val page = sparseLadderService(ttl).queryGrid(ruralViewer, GridQueryRequestDto(radiusMeters = 50_000, limit = 60))

                    assertTrue(page.widened, "ttl $ttl")
                    assertEquals(500_000, page.widenedRadiusMeters, "ttl $ttl")
                    assertEquals(listOf(at80Km, at180Km, at420Km).map { it.toString() }, page.items.map { it.userId }, "ttl $ttl")
                    // Beyond 100 km a distance reads in coarse buckets (25 km, then 50 km steps).
                    val far = assertNotNull(page.items.last().distanceMeters)
                    assertEquals(0, far % 50_000, "the 420 km card reads a 50 km bucket, got $far")
                }
            }
        }

        "a radius picked at 500 km never widens and never reaches past it" {
            runBlocking {
                seedRural()
                val page = sparseLadderService().queryGrid(ruralViewer, GridQueryRequestDto(radiusMeters = 500_000, limit = 60))

                assertFalse(page.widened)
                assertNull(page.widenedRadiusMeters)
                assertEquals(listOf(at80Km, at180Km, at420Km).map { it.toString() }, page.items.map { it.userId })
            }
        }

        "the ladder stops at the first step that holds twelve people" {
            runBlocking {
                seedRural()
                // Eleven more about 150 km out: 13 people within 250 km, so 250 km fills the page.
                (0 until 11).forEach { i ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-0000000e1%03d".format(i)),
                        "Town $i",
                        age = 40,
                        longitude = ruralLongitude + i * 0.02,
                        latitude = ruralLatitude + 1.35,
                    )
                }
                val page = sparseLadderService().queryGrid(ruralViewer, GridQueryRequestDto(radiusMeters = 50_000, limit = 60))

                assertEquals(250_000, page.widenedRadiusMeters)
                assertEquals(13, page.items.size)
                assertFalse(page.items.any { it.userId == at420Km.toString() })
            }
        }

        "a city viewer whose first page fills never widens" {
            runBlocking {
                val cityViewer = UUID.fromString("00000000-0000-0000-0000-0000000e2000")
                dataSource.insertDiscoverableUser(cityViewer, "City", age = 40, longitude = -73.99, latitude = 40.73)
                (0 until 14).forEach { i ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-0000000e2%03d".format(i + 1)),
                        "Neighbour $i",
                        age = 40,
                        longitude = -73.99 + i * 0.002,
                        latitude = 40.731,
                    )
                }
                // ~180 km away: inside 250 km, but the city Grid never reaches for it.
                val farAway = UUID.fromString("00000000-0000-0000-0000-0000000e2999")
                dataSource.insertDiscoverableUser(farAway, "Far", age = 40, longitude = -73.99, latitude = 40.73 + 1.62)

                val page = sparseLadderService().queryGrid(cityViewer, GridQueryRequestDto(radiusMeters = 25_000, limit = 60))

                assertFalse(page.widened)
                assertNull(page.widenedRadiusMeters)
                assertEquals(14, page.items.size)
                assertFalse(page.items.any { it.userId == farAway.toString() })
            }
        }

        "a widened page pages on at the step it was searched at" {
            runBlocking {
                seedRural()
                // Eleven at ~150 km plus the three rural people: 14 within 500 km, 13 within 250 km.
                (0 until 11).forEach { i ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-0000000e3%03d".format(i)),
                        "Town $i",
                        age = 40,
                        longitude = ruralLongitude + i * 0.02,
                        latitude = ruralLatitude + 1.35,
                    )
                }
                val service = sparseLadderService()
                val first = service.queryGrid(ruralViewer, GridQueryRequestDto(radiusMeters = 50_000, limit = 12))
                assertEquals(250_000, first.widenedRadiusMeters)
                assertEquals(12, first.items.size)

                val second = service.queryGrid(ruralViewer, GridQueryRequestDto(radiusMeters = 50_000, limit = 12, cursor = assertNotNull(first.nextCursor)))
                assertEquals(250_000, second.widenedRadiusMeters)
                assertEquals(1, second.items.size, "the 13th person within 250 km, never the 420 km one")
                assertNull(second.nextCursor)
            }
        }
    })
