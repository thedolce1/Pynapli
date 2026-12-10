package com.pynapli.server.presence

import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSession
import com.pynapli.server.grid.setUserCreatedDaysAgo
import com.pynapli.server.grid.setVisibleWhileTraveling
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profile.ProfileService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.PynapliJson
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.presence.LastActiveBucket
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Last seen: coarse server-computed buckets only, never a timestamp, nothing for incognito. */
class LastActiveIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    // An old account, so account creation (which counts as activity, as on the Grid card) is not recent.
    private fun user(name: String): UUID =
        UUID.randomUUID().also {
            dataSource.insertDiscoverableUser(it, name, age = 30, longitude = -122.08, latitude = 37.42)
            dataSource.setUserCreatedDaysAgo(it, days = 60)
        }

    private fun service(online: Set<UUID> = emptySet()) =
        ProfileService(
            repository = JdbcProfileRepository(dataSource),
            clock = clock,
            presenceService = PresenceService(FixedPresence(online)),
            presenceVisibility = JdbcPresenceVisibility(dataSource),
            lastActiveRepository = JdbcLastActiveRepository(dataSource),
        )

    @Test
    fun bucketsFollowTheDurableLastActiveRowLikeTheGridCard() =
        runBlocking {
            val viewer = user("Viewer")
            val target = user("Target")
            val repository = JdbcLastActiveRepository(dataSource)

            assertNull(service().getPublicProfile(viewer, target).lastActive, "Never seen: no label")

            // Privacy review F4: a session's last_seen_at alone no longer moves the profile; the card
            // never read it, so the two would disagree.
            dataSource.insertSession(target, lastSeenAt = now.minus(Duration.ofMinutes(5)))
            assertNull(service().getPublicProfile(viewer, target).lastActive, "a session alone is not a source")

            repository.record(target, now.minus(Duration.ofDays(3)))
            assertEquals(LastActiveBucket.ThisWeek.key, service().getPublicProfile(viewer, target).lastActive)

            repository.record(target, now.minus(Duration.ofHours(5)))
            assertEquals(LastActiveBucket.Today.key, service().getPublicProfile(viewer, target).lastActive)

            repository.record(target, now.minus(Duration.ofMinutes(10)))
            assertEquals(LastActiveBucket.Recent.key, service().getPublicProfile(viewer, target).lastActive)
            // An older heartbeat never moves the stored value backwards.
            repository.record(target, now.minus(Duration.ofDays(2)))
            assertEquals(LastActiveBucket.Recent.key, service().getPublicProfile(viewer, target).lastActive)

            assertEquals(LastActiveBucket.OnlineNow.key, service(online = setOf(target)).getPublicProfile(viewer, target).lastActive)
        }

    @Test
    fun aMemberHiddenWhileTravellingReadsOfflineOnTheirProfile() =
        runBlocking {
            // AC-8 review: the profile's dot goes through the Grid's presence gate, as the Activity row that opened it
            // did. Online in Redis, travelling with "hide me while travelling" on: the fetch succeeds and reads offline.
            val viewer = user("Viewer")
            val target = user("Target")
            dataSource.insertActiveTravelLocation(target, "Elsewhere", latitude = 40.71, longitude = -74.0)

            // Control: visible while travelling, the same member reads online.
            assertEquals(true, service(online = setOf(target)).getPublicProfile(viewer, target).online)

            dataSource.setVisibleWhileTraveling(target, false)
            val hidden = service(online = setOf(target)).getPublicProfile(viewer, target)
            assertEquals(false, hidden.online)
            assertFalse(hidden.lastActive == LastActiveBucket.OnlineNow.key, "no 'Online now' label past the gate")
        }

    @Test
    fun olderThanAWeekShowsNothing() =
        runBlocking {
            val viewer = user("Viewer")
            val target = user("Target")
            JdbcLastActiveRepository(dataSource).record(target, now.minus(Duration.ofDays(9)))

            assertNull(service().getPublicProfile(viewer, target).lastActive)
        }

    @Test
    fun incognitoShowsNoLastSeen() =
        runBlocking {
            val viewer = user("Viewer")
            val target = user("Target")
            JdbcLastActiveRepository(dataSource).record(target, now.minus(Duration.ofMinutes(5)))
            dataSource.connection.use { connection ->
                connection.prepareStatement("UPDATE discovery_settings SET incognito = true WHERE user_id = ?").use { statement ->
                    statement.setObject(1, target)
                    statement.executeUpdate()
                }
            }

            val lookup = JdbcLastActiveRepository(dataSource).lookup(target)
            assertEquals(true, lookup.hidden)
            assertNull(lookup.lastActiveAt)
            // Incognito profiles don't open for others at all today; if one ever does, it carries no label.
            val profile = runCatching { service(online = setOf(target)).getPublicProfile(viewer, target) }.getOrNull()
            assertNull(profile?.lastActive)
        }

    @Test
    fun theWireCarriesABucketKeyNeverATimestamp() =
        runBlocking {
            val viewer = user("Viewer")
            val target = user("Target")
            JdbcLastActiveRepository(dataSource).record(target, now.minus(Duration.ofMinutes(42)))

            val json = PynapliJson.encodeToString(PublicProfileDto.serializer(), service().getPublicProfile(viewer, target))
            assertFalse(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}""").containsMatchIn(json), json)
            assertEquals(true, json.contains("\"lastActive\":\"${LastActiveBucket.Today.key}\""), json)
        }

    @Test
    fun theRecorderWritesAtMostOncePerInterval() =
        runBlocking {
            val writes = mutableListOf<Instant>()
            val counting =
                object : LastActiveRepository {
                    override suspend fun record(
                        userId: UUID,
                        at: Instant,
                    ) {
                        writes += at
                    }

                    override suspend fun lookup(userId: UUID) = LastActiveLookup(hidden = false, lastActiveAt = null)
                }
            val recorder = LastActiveRecorder(counting, clock)
            val userId = UUID.randomUUID()
            repeat(5) { recorder.record(userId) }

            assertEquals(1, writes.size)
        }
}

private class FixedPresence(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 300)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
