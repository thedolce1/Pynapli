package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.setVisibleWhileTraveling
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * S2-7: live presence on Swipe cards. A Swipe-only member (grid_visible = false) is live on the Swipe
 * surface and never through the Grid surface; an incognito member always reads "offline"; a block
 * either way is filtered; the emission gate admits anyone some surface could show, and each socket
 * keeps only what its own surface could show. Real eligibility queries against the test database.
 */
class PresenceSwipeSurfaceIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val gridGate = JdbcPresenceVisibility(dataSource)
    private val swipeGate = JdbcPresenceVisibility(dataSource, setOf(PresenceSurface.SWIPE))
    private val anySurfaceGate = JdbcPresenceVisibility(dataSource, setOf(PresenceSurface.GRID, PresenceSurface.SWIPE))
    private val emissionGate = JdbcPresenceSurfaceEligibility(dataSource)
    private val streamJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun member(): UUID = UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, "Member", age = 30, longitude = -122.08, latitude = 37.42) }

    private fun DataSource.exec(
        sql: String,
        userId: UUID,
    ) {
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
        }
    }

    private fun swipeOnlyMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET grid_visible = false WHERE user_id = ?", it) }

    private fun gridOnlyMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET swipe_visible = false WHERE user_id = ?", it) }

    private fun incognitoMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", it) }

    private fun travellingHiddenMember(): UUID =
        member().also {
            dataSource.insertActiveTravelLocation(it, "Elsewhere", latitude = 40.71, longitude = -74.0)
            dataSource.setVisibleWhileTraveling(it, false)
        }

    @Test
    fun eachSurfaceGateReadsItsOwnFlagAndSharesEveryOtherRule() =
        runBlocking {
            val both = member()
            val swipeOnly = swipeOnlyMember()
            val gridOnly = gridOnlyMember()
            val incognito = incognitoMember()
            val travelHidden = travellingHiddenMember()
            val asked = listOf(both, swipeOnly, gridOnly, incognito, travelHidden, UUID.randomUUID())

            assertEquals(setOf(both, gridOnly), gridGate.broadcastableAmong(asked))
            assertEquals(setOf(both, swipeOnly), swipeGate.broadcastableAmong(asked))
            assertEquals(setOf(both, swipeOnly, gridOnly), anySurfaceGate.broadcastableAmong(asked))
            for (gate in listOf(gridGate, swipeGate, anySurfaceGate)) {
                assertEquals(asked.filter { gate.broadcastable(it) }.toSet(), gate.broadcastableAmong(asked))
                assertFalse(gate.broadcastable(incognito), "incognito is never broadcastable")
                assertFalse(gate.broadcastable(travelHidden), "hidden while travelling is never broadcastable")
            }
        }

    @Test
    fun theSwipeSnapshotAnswersSwipeOnlyMembersAndTheGridSnapshotNeverDoes() =
        runBlocking {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val gridOnly = gridOnlyMember()
            val incognito = incognitoMember()
            val blocked = member().also { dataSource.insertBlock(blockerUserId = it, blockedUserId = viewer) }
            val everyone = listOf(swipeOnly, gridOnly, incognito, blocked)
            val snapshots = snapshotService(online = everyone.toSet())

            val onSwipe = snapshots.snapshot(viewer, everyone, PresenceSurface.SWIPE).associate { it.userId to it.online }
            assertEquals(
                mapOf(
                    swipeOnly.toString() to true,
                    gridOnly.toString() to false,
                    incognito.toString() to false,
                    blocked.toString() to false,
                ),
                onSwipe,
            )
            val onGrid = snapshots.snapshot(viewer, everyone, PresenceSurface.GRID).associate { it.userId to it.online }
            assertEquals(
                mapOf(
                    swipeOnly.toString() to false,
                    gridOnly.toString() to true,
                    incognito.toString() to false,
                    blocked.toString() to false,
                ),
                onGrid,
            )
        }

    @Test
    fun theEmissionGateEmitsForSwipeOnlyMembersButNeverForIncognitoOnes() =
        runBlocking {
            val swipeOnly = swipeOnlyMember()
            val incognito = incognitoMember()
            val broadcaster = PresenceBroadcaster()
            val service =
                PresenceService(
                    repository = SurfaceEmitPresence(),
                    broadcaster = broadcaster,
                    broadcastSurfaces = emissionGate::surfacesOf,
                )
            coroutineScope {
                val received = mutableListOf<PresenceDeltaDto>()
                val job = broadcaster.deltas.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                service.refreshOnline(incognito)
                service.refreshOnline(swipeOnly)
                withTimeoutOrNull(2_000) { while (received.isEmpty()) delay(5) }
                delay(100)
                job.cancel()
                assertEquals(listOf(swipeOnly.toString()), received.map { it.userId })
            }
        }

    @Test
    fun aGridSocketNeverCarriesASwipeOnlyMembersTransitions() =
        testApplication {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val both = member()
            val broadcaster = PresenceBroadcaster()
            val token = "grid-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(swipeOnly, both)),
                    snapshotMinIntervalMillis = 0,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    // A frame without a surface is the Grid, as every client before S2-7 sent it.
                    send(Frame.Text(subscribeJson(listOf(swipeOnly, both), surface = null)))
                    // `map` is inline, so the suspending read is allowed in it (List(n) { } is not).
                    val snapshot = (1..2).map { next() }.associate { it.userId to it.online }
                    assertEquals(mapOf(swipeOnly.toString() to false, both.toString() to true), snapshot)

                    // The swipe-only member's transition is emitted (the Swipe surface may show them) but
                    // this Grid socket drops it: the next frame is the control member's.
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    broadcaster.emitGated(swipeOnly, online = false)
                    broadcaster.emitGated(both, online = false)
                    val delta = next()
                    assertEquals(both.toString(), delta.userId)
                    assertEquals(false, delta.online)
                }
            }
        }

    @Test
    fun aSwipeSocketCarriesSwipeOnlyMembersAndFiltersIncognitoAndBlocked() =
        testApplication {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val incognito = incognitoMember()
            val blocked = member().also { dataSource.insertBlock(blockerUserId = viewer, blockedUserId = it) }
            val gridOnly = gridOnlyMember()
            val broadcaster = PresenceBroadcaster()
            val token = "swipe-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(swipeOnly, incognito, blocked, gridOnly)),
                    snapshotMinIntervalMillis = 0,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    val watched = listOf(swipeOnly, incognito, blocked, gridOnly)
                    send(Frame.Text(subscribeJson(watched, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    val snapshot = watched.map { next() }.associate { it.userId to it.online }
                    assertEquals(
                        mapOf(
                            swipeOnly.toString() to true,
                            incognito.toString() to false,
                            blocked.toString() to false,
                            gridOnly.toString() to false,
                        ),
                        snapshot,
                    )
                    // Transitions for the gated members are dropped; the swipe-only member's arrives.
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    broadcaster.emitGated(incognito, online = false)
                    broadcaster.emitGated(blocked, online = false)
                    broadcaster.emitGated(gridOnly, online = false)
                    broadcaster.emitGated(swipeOnly, online = false)
                    val delta = next()
                    assertEquals(swipeOnly.toString(), delta.userId)
                    assertEquals(false, delta.online)
                }
            }
        }

    @Test
    fun anUnknownSurfaceIsIgnoredAndASwipeWatchIsCappedTightly() {
        val ids = List(MAX_SWIPE_PRESENCE_SUBSCRIPTION + 10) { UUID.randomUUID().toString() }
        val swipe = presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE))
        assertEquals(PresenceSurface.SWIPE, swipe?.surface)
        assertEquals(ids.take(MAX_SWIPE_PRESENCE_SUBSCRIPTION).map(UUID::fromString).toSet(), swipe?.userIds)

        val grid = presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids))
        assertEquals(PresenceSurface.GRID, grid?.surface)
        assertEquals(ids.size, grid?.userIds?.size)
        assertEquals(PresenceSurface.GRID, presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = "grid"))?.surface)

        assertEquals(null, presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = "tonight")))
        assertTrue(PresenceSurface.entries.all { PresenceSurface.fromWire(it.wire) == it })
    }

    private fun snapshotService(online: Set<UUID>) =
        PresenceSnapshotService(
            presenceService = PresenceService(SurfaceTestPresence(online)),
            visibility = gridGate,
            blockRepository = JdbcBlockRepository(dataSource),
            swipeVisibility = swipeGate,
        )

    /** Emits [userId]'s transition as production does: flagged with the surfaces the emission gate reads. */
    private suspend fun PresenceBroadcaster.emitGated(
        userId: UUID,
        online: Boolean,
    ) {
        emit(
            PresenceTransition.of(
                PresenceDeltaDto(userId.toString(), online = online, lastActiveAt = MINUTE),
                emissionGate.surfacesOf(userId),
            ),
        )
    }

    private fun subscribeJson(
        ids: List<UUID>,
        surface: String?,
    ): String =
        streamJson.encodeToString(
            PresenceStreamSubscribeDto.serializer(),
            PresenceStreamSubscribeDto(userIds = ids.map { it.toString() }, surface = surface),
        )

    private suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.next(): PresenceDeltaDto {
        val frame = withTimeout(10_000) { incoming.receive() }
        val text = (frame as? Frame.Text)?.readText() ?: fail("Expected text frame")
        return streamJson.decodeFromString(PresenceDeltaDto.serializer(), text)
    }

    private fun singleSessionAuthService(
        token: String,
        userId: UUID,
    ): AuthService {
        val issued = Instant.now()
        val session =
            SessionRecord(
                id = UUID.randomUUID(),
                userId = userId,
                accessTokenHash = Sha256.hash(token),
                refreshTokenHash = Sha256.hash("refresh-$token"),
                accessExpiresAt = issued.plus(1, ChronoUnit.HOURS),
                refreshExpiresAt = issued.plus(30, ChronoUnit.DAYS),
                revokedAt = null,
                userStatus = "active",
            )
        return AuthService(SingleSessionAuthRepository(session))
    }

    private companion object {
        const val MINUTE = "2026-12-05T10:00:00Z"
    }
}

private class SurfaceTestPresence(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}

private class SurfaceEmitPresence : PresenceRepository {
    private val online = mutableSetOf<UUID>()

    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900, cameOnline = online.add(userId))

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
