package com.pynapli.server.location

import com.pynapli.server.activity.ActivityException
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.GridQueryRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * G3-G: a Free or Social member's reach is max(100 km, their HOME sparse radius), the step the Grid's
 * sparse ladder reaches from their effective cell. A rural member may contact anyone their own widened
 * Grid shows them; a city member still needs Select (or a tie) beyond 100 km; nobody reaches past
 * 500 km without Select. Hidden members never move anyone's radius.
 */
class DestinationReachSparseIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // The plains: 1 degree of latitude is ~111 km.
        val rural = UUID.fromString("00000000-0000-0000-0000-0000000f0001")
        val rural80 = UUID.fromString("00000000-0000-0000-0000-0000000f0080")
        val rural180 = UUID.fromString("00000000-0000-0000-0000-0000000f0180")
        val rural420 = UUID.fromString("00000000-0000-0000-0000-0000000f0420")
        val rural700 = UUID.fromString("00000000-0000-0000-0000-0000000f0700")
        val ruralLongitude = -100.0
        val ruralLatitude = 45.0

        // A city two thousand km away, with plenty of neighbours.
        val city = UUID.fromString("00000000-0000-0000-0000-0000000f1000")
        val city180 = UUID.fromString("00000000-0000-0000-0000-0000000f1180")
        val cityLongitude = -74.0
        val cityLatitude = 40.7

        fun seedSparseReach() {
            dataSource.insertDiscoverableUser(rural, "Rural", age = 40, longitude = ruralLongitude, latitude = ruralLatitude)
            dataSource.insertDiscoverableUser(rural80, "Eighty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 0.72)
            dataSource.insertDiscoverableUser(rural180, "OneEighty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 1.62)
            dataSource.insertDiscoverableUser(rural420, "FourTwenty", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 3.78)
            dataSource.insertDiscoverableUser(rural700, "SevenHundred", age = 40, longitude = ruralLongitude, latitude = ruralLatitude + 6.3)

            dataSource.insertDiscoverableUser(city, "City", age = 40, longitude = cityLongitude, latitude = cityLatitude)
            (0 until 15).forEach { i ->
                dataSource.insertDiscoverableUser(
                    UUID.fromString("00000000-0000-0000-0000-0000000f2%03d".format(i)),
                    "Neighbour $i",
                    age = 40,
                    longitude = cityLongitude + i * 0.002,
                    latitude = cityLatitude + 0.001,
                )
            }
            dataSource.insertDiscoverableUser(city180, "CityFar", age = 40, longitude = cityLongitude, latitude = cityLatitude + 1.62)
        }

        fun sparseReachActivity(): ActivityService =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                destinationReachPolicy =
                    DestinationReachPolicy(
                        repository = JdbcDestinationReachRepository(dataSource),
                        // Everyone here is on Free.
                        subscriptionService = SubscriptionService(StaticSubscriptionRepository(), entitlementCacheTtl = Duration.ZERO),
                        homeSparseRadius = JdbcHomeSparseRadius(dataSource),
                    ),
            )

        "a rural Free member can Spark someone 180 km away who is in their widened Grid" {
            runBlocking {
                seedSparseReach()
                val grid = GridService(JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO))
                val page = grid.queryGrid(rural, GridQueryRequestDto(radiusMeters = 50_000, limit = 60))
                assertTrue(page.items.any { it.userId == rural180.toString() }, "the 180 km member is in the widened home Grid")

                assertTrue(sparseReachActivity().sendFlirt(rural, rural180).sent)
                assertTrue(sparseReachActivity().sendFlirt(rural, rural420).sent)
            }
        }

        "nobody reaches past 500 km without Select, rural or not" {
            runBlocking {
                seedSparseReach()
                val refused = assertFailsWith<ActivityException> { sparseReachActivity().sendFlirt(rural, rural700) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
            }
        }

        "a city Free member still can't Spark someone 180 km away" {
            runBlocking {
                seedSparseReach()
                assertEquals(100_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(city))
                val refused = assertFailsWith<ActivityException> { sparseReachActivity().sendFlirt(city, city180) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
            }
        }

        "the home sparse radius is the ladder's step for the cell" {
            runBlocking {
                seedSparseReach()
                val radius = JdbcHomeSparseRadius(dataSource)
                assertEquals(500_000, radius.reachMetersFor(rural))
                // Eleven more ~150 km out: twelve others within 250 km, so 250 km.
                (0 until 11).forEach { i ->
                    dataSource.insertDiscoverableUser(
                        UUID.fromString("00000000-0000-0000-0000-0000000f3%03d".format(i)),
                        "Town $i",
                        age = 40,
                        longitude = ruralLongitude + i * 0.02,
                        latitude = ruralLatitude + 1.35,
                    )
                }
                // A fresh resolver: the first answer is cached per cell for a few minutes.
                assertEquals(250_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                assertEquals(500_000, radius.reachMetersFor(rural), "cached per cell")
                // An actor with no location keeps 100 km (and needs a tie beyond it, as before).
                assertEquals(100_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(UUID.randomUUID()))
            }
        }

        "hidden members never move anyone's radius" {
            runBlocking {
                seedSparseReach()
                // Twelve incognito people right beside the rural member: still a 500 km radius.
                (0 until 12).forEach { i ->
                    val id = UUID.fromString("00000000-0000-0000-0000-0000000f4%03d".format(i))
                    dataSource.insertDiscoverableUser(id, "Hidden $i", age = 40, longitude = ruralLongitude + i * 0.001, latitude = ruralLatitude)
                    dataSource.sparseReachSetIncognito(id)
                }
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                assertTrue(sparseReachActivity().sendFlirt(rural, rural180).sent)
            }
        }
    })

private fun DataSource.sparseReachSetIncognito(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET incognito = true WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}
