package com.pynapli.server.location

import com.pynapli.server.activity.ActivityException
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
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
            // Only accounts older than 7 days count toward a step.
            dataSource.sparseReachAgeEveryone()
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
                dataSource.sparseReachAgeEveryone()
                // A fresh resolver: the first answer is cached per (actor, cell) for a few minutes.
                assertEquals(250_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                assertEquals(500_000, radius.reachMetersFor(rural), "cached per (actor, cell)")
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
                dataSource.sparseReachAgeEveryone()
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                assertTrue(sparseReachActivity().sendFlirt(rural, rural180).sent)
            }
        }

        // Privacy review 2026-11-30: the step counts exactly the actor's own Grid. Eleven visible
        // neighbours leave a lone member sparse (500 km); a twelfth flips it to 100 km only when the
        // actor's Grid would show them.
        val lone = UUID.fromString("00000000-0000-0000-0000-0000000f5000")
        val twelfth = UUID.fromString("00000000-0000-0000-0000-0000000f5999")
        val loneLongitude = -105.0
        val loneLatitude = 50.0

        fun seedLoneWithEleven() {
            dataSource.insertDiscoverableUser(lone, "Lone", age = 40, longitude = loneLongitude, latitude = loneLatitude)
            (0 until 11).forEach { i ->
                dataSource.insertDiscoverableUser(
                    UUID.fromString("00000000-0000-0000-0000-0000000f5%03d".format(i + 1)),
                    "Visible $i",
                    age = 40,
                    longitude = loneLongitude + i * 0.01,
                    latitude = loneLatitude + 0.1,
                )
            }
            dataSource.insertDiscoverableUser(twelfth, "Twelfth", age = 40, longitude = loneLongitude, latitude = loneLatitude + 0.2)
            dataSource.sparseReachAgeEveryone()
        }

        "a twelfth visible neighbour makes 100 km (the control)" {
            runBlocking {
                seedLoneWithEleven()
                assertEquals(100_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(lone))
            }
        }

        "someone who blocked the actor never changes the actor's radius" {
            runBlocking {
                seedLoneWithEleven()
                dataSource.sparseReachBlock(blocker = twelfth, blocked = lone)
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource, blockRepository = JdbcBlockRepository(dataSource)).reachMetersFor(lone))
            }
        }

        "someone the actor blocked never changes the actor's radius" {
            runBlocking {
                seedLoneWithEleven()
                dataSource.sparseReachBlock(blocker = lone, blocked = twelfth)
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource, blockRepository = JdbcBlockRepository(dataSource)).reachMetersFor(lone))
            }
        }

        "someone the actor hid never changes the actor's radius" {
            runBlocking {
                seedLoneWithEleven()
                dataSource.sparseReachHide(hider = lone, hidden = twelfth)
                assertEquals(
                    500_000,
                    JdbcHomeSparseRadius(dataSource, hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource)).reachMetersFor(lone),
                )
            }
        }

        "someone hiding from the actor (a contact block) never changes the actor's radius" {
            runBlocking {
                seedLoneWithEleven()
                val hidingFromLone =
                    object : ContactBlockVisibility {
                        override suspend fun hiddenFrom(viewerUserId: UUID): Set<UUID> = if (viewerUserId == lone) setOf(twelfth) else emptySet()

                        override suspend fun isHiddenFrom(
                            viewerUserId: UUID,
                            otherUserId: UUID,
                        ): Boolean = viewerUserId == lone && otherUserId == twelfth

                        override fun viewerToken(viewerUserId: UUID): String = "sparse-reach-test"
                    }
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource, contactBlockVisibility = hidingFromLone).reachMetersFor(lone))
            }
        }

        "an account younger than 7 days never counts" {
            runBlocking {
                seedLoneWithEleven()
                dataSource.sparseReachMakeNew(twelfth)
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(lone))
            }
        }

        "a member in Travel mode reaches 100 km, wherever home is" {
            runBlocking {
                seedSparseReach()
                assertEquals(500_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                dataSource.insertActiveTravelLocation(userId = rural, city = "Somewhere", latitude = ruralLatitude + 1.62, longitude = ruralLongitude)
                assertEquals(100_000, JdbcHomeSparseRadius(dataSource).reachMetersFor(rural))
                // So the member ~240 km from the Travel pin now needs Select.
                val refused = assertFailsWith<ActivityException> { sparseReachActivity().sendFlirt(rural, rural420) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
            }
        }
    })

private fun DataSource.sparseReachAgeEveryone() {
    connection.use { connection ->
        connection.prepareStatement("UPDATE users SET created_at = now() - interval '30 days'").use { it.executeUpdate() }
    }
}

private fun DataSource.sparseReachMakeNew(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE users SET created_at = now() - interval '1 day' WHERE id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.sparseReachBlock(
    blocker: UUID,
    blocked: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason) VALUES (?, ?, ?, 'qa')")
            .use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, blocker)
                statement.setObject(3, blocked)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.sparseReachHide(
    hider: UUID,
    hidden: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)")
            .use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, hider)
                statement.setObject(3, hidden)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.sparseReachSetIncognito(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET incognito = true WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}
