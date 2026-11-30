package com.pynapli.server.location

import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.network.dto.UpdateCurrentLocationRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V134 (founder decision 2026-11-29): others see a member's new cell only after about 5 minutes in
 * it, while the member's own discovery centre follows their latest cell at once, and a first-ever
 * location is public immediately. Time is moved by writing `public_pending_since` directly.
 */
class PublicLocationCellDelayIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        // St Clair Avenue, Toronto. The watcher stays put; the mover rides east-north to Eglinton.
        val watcher = UUID.fromString("00000000-0000-0000-0000-00000000e301")
        val mover = UUID.fromString("00000000-0000-0000-0000-00000000e302")
        val local = UUID.fromString("00000000-0000-0000-0000-00000000e303")

        beforeTest {
            PynapliTestDatabase.reset()
            dataSource.insertDiscoverableUser(watcher, "Watcher", age = 35, longitude = -79.40, latitude = 43.68)
            dataSource.insertDiscoverableUser(mover, "Mover", age = 36, longitude = -79.40, latitude = 43.69)
            // About 1.1 km from where the mover is going, about 8.9 km from the watcher.
            dataSource.insertDiscoverableUser(local, "Local", age = 37, longitude = -79.40, latitude = 43.76)
        }

        fun locations() = LocationService(JdbcLocationRepository(dataSource))

        fun grid() = GridService(JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO))

        suspend fun distanceSeenBy(
            viewer: UUID,
            target: UUID,
        ): Int? =
            grid()
                .queryGrid(viewer, GridQueryRequestDto(radiusMeters = 25_000, limit = 60))
                .items
                .firstOrNull { it.userId == target.toString() }
                ?.distanceMeters

        suspend fun moveMoverToEglinton() {
            locations().updateCurrentLocation(mover, UpdateCurrentLocationRequestDto(latitude = 43.7501, longitude = -79.4001, source = "gps"))
        }

        "a member who moves is seen at the old cell until 5 minutes pass, then at the new one" {
            runBlocking {
                val before = assertNotNull(distanceSeenBy(watcher, mover))

                moveMoverToEglinton()
                assertEquals(before, distanceSeenBy(watcher, mover), "others still see the old cell")
                val row = assertNotNull(dataSource.cellRow(mover))
                assertFalse(row.publicEqualsOwn)
                assertNotNull(row.pendingSince)

                // Four minutes in: still not public.
                dataSource.setPendingAgo(mover, minutes = 4)
                assertEquals(0, PublicLocationPromotionWorker(dataSource).promoteDue())
                assertEquals(before, distanceSeenBy(watcher, mover))

                // Six minutes in, and the member stopped sending: the sweep makes it public.
                dataSource.setPendingAgo(mover, minutes = 6)
                assertEquals(1, PublicLocationPromotionWorker(dataSource).promoteDue())
                val after = assertNotNull(distanceSeenBy(watcher, mover))
                assertTrue(after > before, "now seen from the new cell: $before -> $after")
                val promoted = assertNotNull(dataSource.cellRow(mover))
                assertTrue(promoted.publicEqualsOwn)
                assertNull(promoted.pendingSince)
                assertNull(promoted.accuracyMeters, "cells only, as ever")
            }
        }

        "the member's own Grid is centred on the new cell at once" {
            runBlocking {
                val fromStClair = assertNotNull(distanceSeenBy(mover, local))

                moveMoverToEglinton()

                val fromEglinton = assertNotNull(distanceSeenBy(mover, local))
                assertTrue(fromEglinton < fromStClair, "the mover's own centre moved with them: $fromStClair -> $fromEglinton")
            }
        }

        "the same cell reported again 5 minutes on is promoted without the sweep" {
            runBlocking {
                moveMoverToEglinton()
                dataSource.setPendingAgo(mover, minutes = 6)

                moveMoverToEglinton()

                val row = assertNotNull(dataSource.cellRow(mover))
                assertTrue(row.publicEqualsOwn, "two reports 5+ minutes apart in the cell")
                assertNull(row.pendingSince)
            }
        }

        "moving back to the public cell clears the pending cell" {
            runBlocking {
                moveMoverToEglinton()
                locations().updateCurrentLocation(mover, UpdateCurrentLocationRequestDto(latitude = 43.6901, longitude = -79.4001, source = "gps"))

                val row = assertNotNull(dataSource.cellRow(mover))
                assertTrue(row.publicEqualsOwn)
                assertNull(row.pendingSince)
            }
        }

        "a first-ever location is public at once, so a new member appears immediately" {
            runBlocking {
                dataSource.deleteLocation(mover)
                assertNull(distanceSeenBy(watcher, mover))

                moveMoverToEglinton()

                assertNotNull(distanceSeenBy(watcher, mover), "a new member is seen at once")
                val row = assertNotNull(dataSource.cellRow(mover))
                assertTrue(row.publicEqualsOwn)
                assertNull(row.pendingSince)
            }
        }

        "the reach rule judges the target at the public cell and the actor at their own" {
            runBlocking {
                // A Free actor and a target, both in San Francisco; reach is 100 km on Free.
                val actor = UUID.fromString("00000000-0000-0000-0000-00000000e304")
                val target = UUID.fromString("00000000-0000-0000-0000-00000000e305")
                dataSource.insertDiscoverableUser(actor, "Actor", age = 38, longitude = -122.4194, latitude = 37.7749)
                dataSource.insertDiscoverableUser(target, "Target", age = 39, longitude = -122.4195, latitude = 37.7750)
                val policy =
                    DestinationReachPolicy(
                        repository = JdbcDestinationReachRepository(dataSource),
                        subscriptionService =
                            SubscriptionService(
                                StaticSubscriptionRepository(),
                                entitlementCacheTtl = Duration.ZERO,
                            ),
                    )
                assertFalse(policy.requiresSelect(actor, target))

                // The target flies to New York: for the next 5 minutes they are still judged in San Francisco.
                locations().updateCurrentLocation(target, UpdateCurrentLocationRequestDto(latitude = 40.7128, longitude = -74.0060, source = "gps"))
                assertFalse(policy.requiresSelect(actor, target), "the target side reads the public cell")

                // The actor follows: their own side moves at once, and the target is still public in SF.
                locations().updateCurrentLocation(actor, UpdateCurrentLocationRequestDto(latitude = 40.7129, longitude = -74.0061, source = "gps"))
                assertTrue(policy.requiresSelect(actor, target), "the actor is judged from New York now")

                dataSource.setPendingAgo(target, minutes = 6)
                PublicLocationPromotionWorker(dataSource).promoteDue()
                assertFalse(policy.requiresSelect(actor, target), "both in New York once the target's cell is public")
            }
        }
    })

private data class PublicCellRow(
    val publicEqualsOwn: Boolean,
    val pendingSince: java.sql.Timestamp?,
    val accuracyMeters: Int?,
)

private fun DataSource.cellRow(userId: UUID): PublicCellRow? =
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                SELECT pynapli_same_cell(geom, own_geom) AS same, public_pending_since, accuracy_meters
                FROM user_locations
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        PublicCellRow(
                            publicEqualsOwn = rs.getBoolean("same"),
                            pendingSince = rs.getTimestamp("public_pending_since"),
                            accuracyMeters = rs.getInt("accuracy_meters").takeUnless { rs.wasNull() },
                        )
                    }
                }
            }
    }

/** Moves the clock for one member: their pending cell was first reported [minutes] ago. */
private fun DataSource.setPendingAgo(
    userId: UUID,
    minutes: Int,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "UPDATE user_locations SET public_pending_since = now() - make_interval(mins => ?) WHERE user_id = ?",
            ).use { statement ->
                statement.setInt(1, minutes)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.deleteLocation(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("DELETE FROM user_locations WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}
