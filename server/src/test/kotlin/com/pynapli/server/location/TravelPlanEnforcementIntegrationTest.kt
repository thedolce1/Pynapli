package com.pynapli.server.location

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertActiveTravelLocationReturningId
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.profilelink.ProfileLinkService
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * RT-2 (red team R2): Travel never outlives the plan. A Travel row whose owner's plan can't hold Travel
 * (lapsed, refunded, or a partner's subscription they're no longer linked to) is ignored by discovery
 * from the moment the plan ends, and TravelPlanEnforcement then ends it.
 */
class TravelPlanEnforcementIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // A viewer in New York; travellers live in San Francisco and travel to New York.
        val viewer = UUID.fromString("00000000-0000-0000-0000-00000000e201")
        val held = UUID.fromString("00000000-0000-0000-0000-00000000e202")
        val lapsed = UUID.fromString("00000000-0000-0000-0000-00000000e203")

        fun gridIds(): List<UUID> =
            runBlocking {
                JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                    .queryNearby(viewer, 5_000, 20, DiscoveryFilters())
                    .cards
                    .map { it.userId }
            }

        "a lapsed plan's Travel is ignored in discovery, then ended; a held one stays" {
            runBlocking {
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -74.0060, latitude = 40.7128)
                dataSource.insertDiscoverableUser(held, "Held", age = 34, longitude = -122.4194, latitude = 37.7749)
                dataSource.insertDiscoverableUser(lapsed, "Lapsed", age = 33, longitude = -122.4180, latitude = 37.7740)
                dataSource.insertActiveTravelLocationReturningId(held, "New York", 40.7128, -74.0060)
                // Select that ran out four days ago: no event, only time, and past the sweep's buffer.
                dataSource.enforcementTestInsertSubscription(lapsed, "select", endsInMinutes = -4 * 24 * 60)
                dataSource.insertActiveTravelLocationReturningId(lapsed, "New York", 40.7128, -74.0060, withPlan = false)

                assertEquals(listOf(held), gridIds(), "the lapsed traveller reaches nobody, even before the row is ended")

                val ended = TravelPlanEnforcement(dataSource).endAllUnheld()

                assertEquals(1, ended)
                assertFalse(dataSource.enforcementTestHasActiveTravel(lapsed))
                assertTrue(dataSource.enforcementTestHasActiveTravel(held))
                assertEquals(0, TravelPlanEnforcement(dataSource).endAllUnheld(), "repeat-safe")
            }
        }

        "a renewal Play charged but we have not stored yet keeps Travel: readers show it, the sweep leaves it" {
            runBlocking {
                val renewing = UUID.fromString("00000000-0000-0000-0000-00000000e206")
                val renewingExpired = UUID.fromString("00000000-0000-0000-0000-00000000e207")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -74.0060, latitude = 40.7128)
                dataSource.insertDiscoverableUser(renewing, "Renewing", age = 36, longitude = -122.4194, latitude = 37.7749)
                dataSource.insertDiscoverableUser(renewingExpired, "RenewingSynced", age = 35, longitude = -122.4180, latitude = 37.7740)
                // Period ended ten minutes ago, still stored active (the RTDN/sync has not run yet).
                dataSource.enforcementTestInsertSubscription(renewing, "select", endsInMinutes = -10)
                // Same, but a sync landed in the gap and stored it 'expired' (the applier's mapping).
                dataSource.enforcementTestInsertSubscription(renewingExpired, "select", endsInMinutes = -10, status = "expired")
                val renewingRow = dataSource.insertActiveTravelLocationReturningId(renewing, "New York", 40.7128, -74.0060, withPlan = false)
                dataSource.insertActiveTravelLocationReturningId(renewingExpired, "New York", 40.7128, -74.0060, withPlan = false)

                assertEquals(setOf(renewing, renewingExpired), gridIds().toSet(), "readers keep a renewing traveller")
                assertEquals(0, TravelPlanEnforcement(dataSource).endAllUnheld(), "the sweep never ends Travel on time alone")
                assertTrue(dataSource.enforcementTestHasActiveTravel(renewing))
                assertTrue(dataSource.enforcementTestHasActiveTravel(renewingExpired))
                assertEquals(
                    renewingRow,
                    JdbcTravelLocationRepository(dataSource).findActiveHeld(renewing)?.id,
                    "the owner's own view still shows Travel",
                )
            }
        }

        "a lapsed plan inside the sweep buffer is hidden from readers but its row is kept" {
            runBlocking {
                val lapsedRecently = UUID.fromString("00000000-0000-0000-0000-00000000e208")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -74.0060, latitude = 40.7128)
                dataSource.insertDiscoverableUser(lapsedRecently, "LapsedRecently", age = 33, longitude = -122.4180, latitude = 37.7740)
                // Two hours past the period end: beyond the read gate's hour, inside the sweep's three days.
                dataSource.enforcementTestInsertSubscription(lapsedRecently, "select", endsInMinutes = -120)
                dataSource.insertActiveTravelLocationReturningId(lapsedRecently, "New York", 40.7128, -74.0060, withPlan = false)

                assertEquals(emptyList(), gridIds())
                assertEquals(null, JdbcTravelLocationRepository(dataSource).findActiveHeld(lapsedRecently))
                assertEquals(0, TravelPlanEnforcement(dataSource).endAllUnheld())
                assertTrue(dataSource.enforcementTestHasActiveTravel(lapsedRecently))
            }
        }

        "a refunded plan's Travel ends at the event, without waiting for the sweep buffer" {
            runBlocking {
                val refunded = UUID.fromString("00000000-0000-0000-0000-00000000e209")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -74.0060, latitude = 40.7128)
                dataSource.insertDiscoverableUser(refunded, "Refunded", age = 33, longitude = -122.4180, latitude = 37.7740)
                dataSource.enforcementTestInsertSubscription(refunded, "select", endsInMinutes = 24 * 60, status = "revoked")
                dataSource.insertActiveTravelLocationReturningId(refunded, "New York", 40.7128, -74.0060, withPlan = false)

                assertEquals(emptyList(), gridIds())
                assertEquals(1, TravelPlanEnforcement(dataSource).endUnheldFor(listOf(refunded)))
                assertFalse(dataSource.enforcementTestHasActiveTravel(refunded))
            }
        }

        "unlinking ends the Travel a partner's subscription was paying for" {
            runBlocking {
                val subscriber = UUID.fromString("00000000-0000-0000-0000-00000000e204")
                val beneficiary = UUID.fromString("00000000-0000-0000-0000-00000000e205")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -74.0060, latitude = 40.7128)
                dataSource.insertDiscoverableUser(subscriber, "Subscriber", age = 40, longitude = -122.4194, latitude = 37.7749)
                dataSource.insertDiscoverableUser(beneficiary, "Beneficiary", age = 39, longitude = -122.4180, latitude = 37.7740)
                dataSource.enforcementTestInsertSubscription(subscriber, "select", endsInMinutes = 24 * 60)
                dataSource.insertActiveProfileLink(beneficiary, subscriber)
                dataSource.insertActiveProfileLink(subscriber, beneficiary)
                // The beneficiary's plan is the partner's (2-for-1); nothing of their own.
                dataSource.insertActiveTravelLocationReturningId(beneficiary, "New York", 40.7128, -74.0060, withPlan = false)
                assertEquals(listOf(beneficiary), gridIds())

                val enforcement = TravelPlanEnforcement(dataSource)
                ProfileLinkService(
                    repository = JdbcProfileLinkRepository(dataSource),
                    onUnlinked = { userIds -> enforcement.endUnheldFor(userIds) },
                ).unlinkCurrent(beneficiary)

                assertFalse(dataSource.enforcementTestHasActiveTravel(beneficiary), "ended at the unlink")
                assertEquals(emptyList(), gridIds())
            }
        }
    })

private fun DataSource.enforcementTestInsertSubscription(
    userId: UUID,
    tier: String,
    endsInMinutes: Long,
    status: String = "active",
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO subscriptions (
                    id, user_id, platform, external_subscription_id, tier, status, current_period_start, current_period_end
                )
                VALUES (?, ?, 'dev', ?, ?, ?, now() - interval '30 days', now() + (? * interval '1 minute'))
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setString(3, "rt2-$userId")
                statement.setString(4, tier)
                statement.setString(5, status)
                statement.setLong(6, endsInMinutes)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.enforcementTestHasActiveTravel(userId: UUID): Boolean =
    connection.use { connection ->
        connection
            .prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM travel_locations WHERE user_id = ? AND status = 'active' AND active_until IS NULL)",
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
    }
