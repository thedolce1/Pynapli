package com.pynapli.server.grid

import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.GridCardDto
import com.pynapli.shared.network.dto.GridQueryRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Adversarial location-privacy proofs for the Grid (L-08, L-09, L-10, L-14). The attacker is an
 * ordinary account that can report any location and read every response field. Coordinates are
 * around 37.42 N, where a 0.01-degree cell is ~1.1 km north-south and ~0.88 km east-west.
 */
class GridLocationPrivacyTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun service(cacheTtl: Duration = Duration.ZERO): GridService = GridService(JdbcGridRepository(dataSource, rankCacheTtl = cacheTtl))

        // Requests a radius and returns every card the service shows (unrestricted tier). Since plan G10
        // a first page of fewer than 12 people widens to the 100 km step, which these small fixtures
        // trigger: service answers are then the 100 km answer, so radius MEMBERSHIP is also checked
        // straight from the repository (`ranked`), which never widens.
        suspend fun GridService.all(
            viewer: UUID,
            radius: Int,
        ): List<GridCardDto> = queryGrid(viewer, GridQueryRequestDto(radiusMeters = radius, limit = 120)).items

        suspend fun ranked(
            viewer: UUID,
            radius: Int,
        ): List<UUID> =
            JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                .queryNearby(viewer, CoarseLocation.snapRadiusMeters(radius), 120)
                .cards
                .map { it.userId }

        // Twelve people in the attacker's own cell, so every radius step shows at least 12 and the
        // service never widens: its answers then differ by step, as the snapping test needs.
        fun seedFillersAt(
            longitude: Double,
            latitude: Double,
        ) {
            (0 until GridService.SPARSE_FIRST_PAGE).forEach { i ->
                dataSource.insertDiscoverableUser(
                    UUID.fromString("00000000-0000-0000-0000-00000000f%03d".format(i)),
                    "Filler $i",
                    age = 30,
                    longitude = longitude + i * 0.0002,
                    latitude = latitude,
                )
            }
        }

        val attacker = UUID.fromString("00000000-0000-0000-0000-00000000a001")
        val hiddenOne = UUID.fromString("00000000-0000-0000-0000-00000000a002")
        val hiddenTwo = UUID.fromString("00000000-0000-0000-0000-00000000a003")
        // Attacker positions: south, east and north-west of the hidden pair, each in a different cell.
        val attackerPositions = listOf(-122.08 to 37.40, -122.05 to 37.42, -122.12 to 37.45)

        fun seedNeighbourhood() {
            dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = attackerPositions[0].first, latitude = attackerPositions[0].second)
            // Two hidden-distance users 300 m apart, in the same cell.
            dataSource.insertDiscoverableUser(hiddenOne, "Hidden One", age = 30, longitude = -122.0800, latitude = 37.4190)
            dataSource.insertDiscoverableUser(hiddenTwo, "Hidden Two", age = 30, longitude = -122.0800, latitude = 37.4217)
            dataSource.setShowDistance(hiddenOne, false)
            dataSource.setShowDistance(hiddenTwo, false)
            // Distance-showing neighbours that could otherwise bracket the hidden pair.
            listOf(37.4150, 37.4185, 37.4200, 37.4222, 37.4260, 37.4400, 37.4700).forEachIndexed { i, lat ->
                dataSource.insertDiscoverableUser(
                    UUID.fromString("00000000-0000-0000-0000-00000000b%03d".format(i)),
                    "Shown $i",
                    age = 30,
                    longitude = -122.0805 + i * 0.0003,
                    latitude = lat,
                )
            }
        }

        "two hidden-distance users 300 m apart are indistinguishable from every attacker position and radius step" {
            runBlocking {
                seedNeighbourhood()
                val grid = service()
                attackerPositions.forEach { (lon, lat) ->
                    dataSource.moveUser(attacker, longitude = lon, latitude = lat)
                    listOf(1_000, 2_500, 4_000, 7_000, 20_000, 60_000).forEach { radius ->
                        val cards = grid.all(attacker, radius)
                        val one = cards.firstOrNull { it.userId == hiddenOne.toString() }
                        val two = cards.firstOrNull { it.userId == hiddenTwo.toString() }
                        assertEquals(one == null, two == null, "membership differs at $lon,$lat r=$radius")
                        // The same at the rank itself, which never widens (plan G10).
                        val rankedIds = ranked(attacker, radius)
                        assertEquals(hiddenOne in rankedIds, hiddenTwo in rankedIds, "ranked membership differs at $lon,$lat r=$radius")
                        if (one != null && two != null) {
                            fun GridCardDto.observable() = copy(userId = "", displayName = "", rankToken = "")
                            assertEquals(one.observable(), two.observable(), "fields differ at $lon,$lat r=$radius")
                            assertEquals(null, one.distanceMeters)
                            assertEquals(null, one.distanceLabel)
                        }
                    }
                }
            }
        }

        "SEC-5: radius stepping from many positions can't bracket a hidden-distance member finer than their 0.05-degree block" {
            runBlocking {
                // Two places ~3.2 km apart, in different 0.01-degree cells but the same 0.05-degree block
                // (centre -122.10, 37.45). With cell-based membership the 2 km step told them apart from
                // many attacker positions; with block-based membership no position and step can.
                val placeA = -122.087 to 37.441
                val placeB = -122.117 to 37.468
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.0, latitude = 37.40)
                dataSource.insertDiscoverableUser(hiddenOne, "Hidden One", age = 30, longitude = placeA.first, latitude = placeA.second)
                dataSource.setShowDistance(hiddenOne, false)
                val deck =
                    com.pynapli.server.swipe
                        .JdbcSwipeRepository(dataSource, rankCacheTtl = Duration.ZERO)
                val positions =
                    (0..6).flatMap { i -> (0..6).map { j -> (-122.16 + i * 0.02) to (37.40 + j * 0.016) } } +
                        // Within 2 km of the block centre but over 2 km + the old 1.6 km cell pad from placeB's
                        // cell: an exact block test behind a cell-padded pre-filter would still tell A from B here.
                        listOf(-122.086 to 37.437)
                val steps = listOf(2_000, 5_000, 10_000)
                var seenIn = 0
                positions.forEach { (lon, lat) ->
                    dataSource.moveUser(attacker, longitude = lon, latitude = lat)
                    steps.forEach { radius ->
                        dataSource.moveUser(hiddenOne, longitude = placeA.first, latitude = placeA.second)
                        val gridAtA = hiddenOne in ranked(attacker, radius)
                        val deckAtA = deck.queryDeck(attacker, radius, 60).cards.any { it.userId == hiddenOne }
                        dataSource.moveUser(hiddenOne, longitude = placeB.first, latitude = placeB.second)
                        val gridAtB = hiddenOne in ranked(attacker, radius)
                        val deckAtB = deck.queryDeck(attacker, radius, 60).cards.any { it.userId == hiddenOne }
                        assertEquals(gridAtA, gridAtB, "Grid membership told the cells apart at $lon,$lat r=$radius")
                        assertEquals(deckAtA, deckAtB, "Swipe membership told the cells apart at $lon,$lat r=$radius")
                        if (gridAtA) seenIn++
                    }
                }
                // Positive control: the member is still found, including at the trap position on the 2 km step.
                assertTrue(seenIn > 0)
                dataSource.moveUser(attacker, longitude = -122.086, latitude = 37.437)
                assertTrue(hiddenOne in ranked(attacker, 2_000), "a member whose block centre is within the step is shown")
            }
        }

        "SEC-5: a member who shows distance keeps cell-precise radius membership" {
            runBlocking {
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.10, latitude = 37.45)
                // ~3.3 km north of the attacker: outside the 2 km step, inside the 5 km step.
                dataSource.insertDiscoverableUser(hiddenOne, "Shown", age = 30, longitude = -122.10, latitude = 37.48)
                assertTrue(hiddenOne !in ranked(attacker, 2_000))
                assertTrue(hiddenOne in ranked(attacker, 5_000))
            }
        }

        "SEC-5: the order bucket of a member who shows distance is exactly their distance label's bucket" {
            runBlocking {
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.08, latitude = 37.42)
                // Same cell, the next cell, ~3 km, ~11 km and ~14 km (both "10 km"), ~40 km.
                listOf(37.4201, 37.4301, 37.4471, 37.5191, 37.5461, 37.7801).forEachIndexed { i, lat ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-00000000d%03d".format(i)),
                        "Shown $i",
                        age = 30,
                        longitude = -122.08,
                        latitude = lat,
                    )
                }
                val cards =
                    JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                        .queryNearby(attacker, 50_000, 120)
                        .cards
                assertEquals(6, cards.size)
                cards.forEach { card ->
                    assertEquals(
                        card.distanceMeters.toPublicDistanceMeters(),
                        card.orderBucket,
                        "order bucket finer than the label for ${card.displayName}",
                    )
                }
                // Same cell and next cell both read "1 km" and share one bucket; so do 11 km and 14 km.
                assertEquals(
                    1,
                    cards
                        .filter { it.distanceMeters < 2_000 }
                        .map { it.orderBucket }
                        .distinct()
                        .size,
                )
                assertEquals(
                    1,
                    cards
                        .filter { it.distanceMeters in 10_000.0..14_999.0 }
                        .map { it.orderBucket }
                        .distinct()
                        .size,
                )
            }
        }

        "SEC-5: a precut edge is always a label-bucket edge" {
            val edges = (1..120).map { CoarseLocation.orderBucketEdgeKmAtOrAbove(it) }
            edges.forEachIndexed { index, edge ->
                val km = index + 1
                assertTrue(edge >= km && edge >= 2, "edge $edge below $km")
                // At an edge E, every distance under E km has a bucket under E km and every distance at or
                // over it a bucket at or over it.
                val below = (edge * 1_000 - 1).toDouble()
                val at = (edge * 1_000).toDouble()
                assertTrue(below.toPublicDistanceMeters() < edge * 1_000, "edge $edge")
                assertTrue(at.toPublicDistanceMeters() >= edge * 1_000, "edge $edge")
            }
        }

        "a hidden-distance user's place in the list does not depend on where they are" {
            runBlocking {
                seedNeighbourhood()
                val grid = service()
                attackerPositions.forEach { (lon, lat) ->
                    dataSource.moveUser(attacker, longitude = lon, latitude = lat)
                    dataSource.moveUser(hiddenOne, longitude = -122.0800, latitude = 37.4190)
                    val before = grid.all(attacker, 25_000).map { it.userId }
                    // 300 m north into the next cell, then 4 km away: the order must not move.
                    dataSource.moveUser(hiddenOne, longitude = -122.0800, latitude = 37.4257)
                    val after300m = grid.all(attacker, 25_000).map { it.userId }
                    dataSource.moveUser(hiddenOne, longitude = -122.0400, latitude = 37.4400)
                    val after4km = grid.all(attacker, 25_000).map { it.userId }
                    assertTrue(hiddenOne.toString() in before)
                    assertEquals(before, after300m, "hidden user moved 300 m and the order changed (attacker at $lon,$lat)")
                    assertEquals(before, after4km, "hidden user moved 4 km and the order changed (attacker at $lon,$lat)")
                }
            }
        }

        "the attacker moving 30 m at a time inside a cell changes no field and no order" {
            runBlocking {
                seedNeighbourhood()
                val grid = service()
                val readings =
                    (0..4).map { step ->
                        dataSource.moveUser(attacker, longitude = -122.0800 + step * 0.00034, latitude = 37.4000 - step * 0.00027)
                        grid.all(attacker, 25_000)
                    }
                assertTrue(readings.first().isNotEmpty())
                readings.forEach { assertEquals(readings.first(), it, "a 30 m attacker step changed the Grid") }
            }
        }

        "radius is snapped to fixed steps, so radii between two steps return identical results" {
            runBlocking {
                seedNeighbourhood()
                dataSource.moveUser(attacker, longitude = -122.05, latitude = 37.42)
                seedFillersAt(longitude = -122.0502, latitude = 37.4201)
                val grid = service()
                val byStep = CoarseLocation.RADIUS_STEPS_METERS.associateWith { grid.all(attacker, it).map { c -> c.userId } }
                (1_000..100_000 step 1_700).forEach { requested ->
                    val expected = byStep.getValue(CoarseLocation.snapRadiusMeters(requested))
                    assertEquals(expected, grid.all(attacker, requested).map { it.userId }, "radius $requested leaked a non-step membership")
                }
                assertEquals(
                    listOf(2_000, 2_000, 5_000, 5_000, 10_000, 250_000, 250_000, 500_000, 500_000),
                    listOf(1_000, 2_000, 2_001, 5_000, 5_001, 100_001, 250_000, 250_001, 900_000).map(CoarseLocation::snapRadiusMeters),
                )
            }
        }

        "a traveller's home distance never appears and they are matched only where they travel" {
            runBlocking {
                val traveller = UUID.fromString("00000000-0000-0000-0000-00000000a0f1")
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.08, latitude = 37.42)
                // Home ~880 m from the attacker; travelling ~45 km away.
                dataSource.insertDiscoverableUser(traveller, "Traveller", age = 30, longitude = -122.07, latitude = 37.42)
                dataSource.insertActiveTravelLocation(traveller, "Elsewhere", latitude = 37.80, longitude = -122.27)
                val grid = service()
                val repository = JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                CoarseLocation.RADIUS_STEPS_METERS.forEach { radius ->
                    // Membership straight from the repository (the service would widen an empty page).
                    val matched = repository.queryNearby(attacker, radius, 120).cards.any { it.userId == traveller }
                    assertEquals(radius >= 50_000, matched, "traveller membership at r=$radius")
                    // Whatever the service shows (including a widened page), the distance is the travel point's.
                    grid.all(attacker, radius).firstOrNull { it.userId == traveller.toString() }?.let { shown ->
                        assertTrue(shown.visiting)
                        assertTrue(assertNotNull(shown.distanceMeters) >= 40_000, "home distance leaked: ${shown.distanceMeters}")
                    }
                }
            }
        }

        "the swipe deck order of a hidden-distance user does not depend on where they are" {
            runBlocking {
                seedNeighbourhood()
                val deck =
                    com.pynapli.server.swipe
                        .JdbcSwipeRepository(dataSource, rankCacheTtl = Duration.ZERO)
                attackerPositions.forEach { (lon, lat) ->
                    dataSource.moveUser(attacker, longitude = lon, latitude = lat)
                    dataSource.moveUser(hiddenOne, longitude = -122.0800, latitude = 37.4190)
                    val before = deck.queryDeck(attacker, 25_000, 50).cards.map { it.userId }
                    dataSource.moveUser(hiddenOne, longitude = -122.0400, latitude = 37.4400)
                    val after = deck.queryDeck(attacker, 25_000, 50).cards.map { it.userId }
                    assertTrue(hiddenOne in before)
                    assertEquals(before, after, "hidden user moved 4 km and the deck order changed (attacker at $lon,$lat)")
                }
            }
        }

        "a traveller's home distance never appears on a swipe card" {
            runBlocking {
                val traveller = UUID.fromString("00000000-0000-0000-0000-00000000a0f2")
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.08, latitude = 37.42)
                dataSource.insertDiscoverableUser(traveller, "Traveller", age = 30, longitude = -122.07, latitude = 37.42)
                dataSource.insertActiveTravelLocation(traveller, "Elsewhere", latitude = 37.80, longitude = -122.27)
                // Enough locals that the cached deck takes the nearest-candidate window.
                (0 until 12).forEach { i ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-00000000e%03d".format(i)),
                        "Local $i",
                        age = 30,
                        longitude = -122.081 + i * 0.001,
                        latitude = 37.421,
                    )
                }
                listOf(Duration.ZERO, Duration.ofMinutes(5)).forEach { ttl ->
                    val cards =
                        com.pynapli.server.swipe
                            .JdbcSwipeRepository(dataSource, rankCacheTtl = ttl)
                            .queryDeck(attacker, 25_000, 10)
                            .cards
                    cards.firstOrNull { it.userId == traveller }?.let { dealt ->
                        assertTrue(dealt.visiting, "traveller dealt as a local (ttl=$ttl)")
                        assertTrue(dealt.distanceMeters >= 40_000, "home distance leaked (ttl=$ttl): ${dealt.distanceMeters}")
                    }
                }
            }
        }

        "paging 12 at a time through mixed hidden, shown and boosted users never skips or duplicates, cached or not" {
            runBlocking {
                dataSource.insertDiscoverableUser(attacker, "Attacker", age = 30, longitude = -122.08, latitude = 37.42)
                val everyone =
                    (0 until 41).map { i ->
                        val id = UUID.fromString("00000000-0000-0000-0000-00000000c%03d".format(i))
                        dataSource.insertDiscoverableUser(id, "P$i", age = 30, longitude = -122.08 + (i % 7) * 0.004, latitude = 37.42 + (i / 7) * 0.003)
                        if (i % 3 == 0) dataSource.setShowDistance(id, false)
                        if (i % 11 == 0) dataSource.insertBoostActivation(id)
                        id.toString()
                    }

                suspend fun walk(grid: GridService): List<String> {
                    val seen = mutableListOf<String>()
                    var cursor: String? = null
                    var pages = 0
                    do {
                        val page = grid.queryGrid(attacker, GridQueryRequestDto(radiusMeters = 25_000, limit = 1, cursor = cursor))
                        assertTrue(page.items.size == 12 || page.nextCursor == null, "non-final page of ${page.items.size}")
                        seen += page.items.map { it.userId }
                        cursor = page.nextCursor
                        pages++
                    } while (cursor != null && pages < 20)
                    return seen
                }

                val uncached = walk(service())
                val cachedSmallWindow = walk(GridService(JdbcGridRepository(dataSource, rankCacheTtl = Duration.ofMinutes(5), rankCacheWindow = 16)))
                assertEquals(uncached.distinct(), uncached, "duplicate card while paging")
                assertEquals(everyone.toSet(), uncached.toSet(), "skipped card while paging")
                assertEquals(uncached, cachedSmallWindow, "cached paging must match uncached paging exactly")
            }
        }

        // SEC-5 review #7: the ranks build membership from the distance they already computed; the SQL must
        // equal pynapli_membership_distance_m (V187) for hidden, shown and settings-less members alike.
        "membership built from the computed distance equals the membership function" {
            val expression =
                CoarseLocation.membershipFromDistanceSql(
                    showDistance = "s.show",
                    viewer = "s.viewer",
                    target = "s.target",
                    distance = "pynapli_coarse_distance_m(s.viewer, s.target)",
                )
            val points = listOf(0.0 to 0.0, 37.4213 to -122.0841, -33.86 to 151.2, 37.44 to -122.03, 59.91 to 10.75)
            dataSource.connection.use { connection ->
                for ((viewerLat, viewerLon) in points) {
                    for ((targetLat, targetLon) in points) {
                        for (show in listOf("true", "false", "NULL")) {
                            connection
                                .prepareStatement(
                                    """
                                    SELECT $expression AS built,
                                           pynapli_membership_distance_m(s.show, s.viewer, s.target) AS reference
                                    FROM (
                                        SELECT $show::boolean AS show,
                                               ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography AS viewer,
                                               ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography AS target
                                    ) s
                                    """.trimIndent(),
                                ).use { statement ->
                                    statement.setDouble(1, viewerLon)
                                    statement.setDouble(2, viewerLat)
                                    statement.setDouble(3, targetLon + 0.0123)
                                    statement.setDouble(4, targetLat + 0.0077)
                                    statement.executeQuery().use { rs ->
                                        rs.next()
                                        assertEquals(rs.getDouble("reference"), rs.getDouble("built"), "show=$show")
                                    }
                                }
                        }
                    }
                }
            }
        }
    })

internal fun DataSource.setShowDistance(
    userId: UUID,
    showDistance: Boolean,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET show_distance = ? WHERE user_id = ?").use { statement ->
            statement.setBoolean(1, showDistance)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
    }
}
