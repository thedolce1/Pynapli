package com.pynapli.server.presence

import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertSession
import com.pynapli.server.grid.setLastActive
import com.pynapli.server.grid.setUserCreatedDaysAgo
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profile.ProfileService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.presence.LastActiveBucket
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Privacy review F4 closed: the Grid card's `activeAgo` and the profile's `lastActive` read one
 * definition of last activity (`GridActivitySql.lastActiveAt`), so for any member the two never
 * disagree. The key sets differ on purpose (the card is finer: 1h and 3h); each card key maps to the
 * one profile bucket covering its window.
 */
class LastActiveCardProfileAgreementIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun member(name: String): UUID = UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, name, age = 30, longitude = -122.081, latitude = 37.421) }

    @Test
    fun theCardAndTheProfileShowTheSameLastActivityForEveryone() =
        runBlocking {
            val viewer = member("Viewer")
            val online = member("Online")
            val brandNew = member("BrandNew") // created now, never active: both count creation
            val sessionOnly = member("Session") // a live session but no durable row: neither counts it
            val byAge =
                listOf(
                    Duration.ofMinutes(10),
                    Duration.ofMinutes(40),
                    Duration.ofHours(2),
                    Duration.ofHours(5),
                    Duration.ofDays(3),
                    Duration.ofDays(9),
                ).associateBy { member("Ago${it.toMinutes()}") }
            (listOf(online, sessionOnly) + byAge.keys).forEach { dataSource.setUserCreatedDaysAgo(it, days = 60) }
            byAge.forEach { (userId, age) -> dataSource.setLastActive(userId, now.minus(age)) }
            dataSource.setLastActive(online, now.minus(Duration.ofDays(2)))
            dataSource.insertSession(sessionOnly, lastSeenAt = now.minus(Duration.ofMinutes(5)))

            val presence = PresenceService(OnlineOnly(setOf(online)))
            val grid =
                GridService(
                    repository = JdbcGridRepository(dataSource),
                    presenceService = presence,
                    clock = clock,
                )
            val profiles =
                ProfileService(
                    repository = JdbcProfileRepository(dataSource),
                    clock = clock,
                    presenceService = presence,
                    presenceVisibility = JdbcPresenceVisibility(dataSource),
                    lastActiveRepository = JdbcLastActiveRepository(dataSource),
                )

            val cards = grid.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 100_000)).items.associate { it.userId to it.activeAgo }
            val members = listOf(online, brandNew, sessionOnly) + byAge.keys
            members.forEach { userId ->
                val cardKey = cards.getValue(userId.toString())
                val profileKey = profiles.getPublicProfile(viewer, userId).lastActive
                assertEquals(profileBucketFor(cardKey), profileKey, "member $userId: card '$cardKey', profile '$profileKey'")
            }
            // Spot checks that the shared definition is the intended one.
            assertEquals(LastActiveBucket.OnlineNow.key, profiles.getPublicProfile(viewer, online).lastActive)
            assertEquals(LastActiveBucket.Recent.key, profiles.getPublicProfile(viewer, brandNew).lastActive)
            assertEquals(null, profiles.getPublicProfile(viewer, sessionOnly).lastActive)
        }

    /** The profile bucket whose window holds the card key's window (GridActiveAgo vs LastActiveBucket). */
    private fun profileBucketFor(cardKey: String?): String? =
        when (cardKey) {
            GridActiveAgo.ONLINE -> LastActiveBucket.OnlineNow.key
            GridActiveAgo.WITHIN_15_MINUTES -> LastActiveBucket.Recent.key
            GridActiveAgo.WITHIN_1_HOUR, GridActiveAgo.WITHIN_3_HOURS, GridActiveAgo.TODAY -> LastActiveBucket.Today.key
            GridActiveAgo.THIS_WEEK -> LastActiveBucket.ThisWeek.key
            else -> null
        }
}

private class OnlineOnly(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
