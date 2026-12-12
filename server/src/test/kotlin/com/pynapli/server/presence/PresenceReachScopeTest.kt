package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * SEC-5 (#35/#36/#39): a Grid presence watch follows only members the viewer's reach or a visible tie
 * admits; watch changes coalesce to one resolve per interval per socket and spend a cross-replica budget.
 */
class PresenceReachScopeTest {
    private val streamJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val viewer: UUID = UUID.randomUUID()
    private val token = "reach-viewer-token"

    @Test
    fun aGridWatchKeepsLiveOnlyTheIdsTheScopeAdmits() =
        runBlocking {
            val near = UUID.randomUUID()
            val far = UUID.randomUUID()
            val requested = presenceWatchFor(PresenceStreamSubscribeDto(listOf(near.toString(), far.toString())))!!
            val scope = GridPresenceWatchScope { _, _ -> setOf(near, UUID.randomUUID()) }
            assertEquals(setOf(near), resolvePresenceWatch(requested, viewer, null, scope).live)
            // A failed read follows nobody (fail closed).
            val failing = GridPresenceWatchScope { _, _ -> error("db down") }
            assertEquals(emptySet(), resolvePresenceWatch(requested, viewer, null, failing).live)
            // A Swipe watch still goes through its own dealt-cards scope only.
            val swipe = presenceWatchFor(PresenceStreamSubscribeDto(listOf(near.toString()), PresenceStreamSubscribeDto.SURFACE_SWIPE))!!
            assertEquals(emptySet(), resolvePresenceWatch(swipe, viewer, null, scope).live)
            // A Grid watch is re-read once stale, like a Swipe one.
            assertTrue(requested.copy(resolvedAtMillis = 0).isStaleAt(SWIPE_PRESENCE_WATCH_REFRESH_MILLIS, SWIPE_PRESENCE_WATCH_REFRESH_MILLIS, gridScoped = true))
        }

    /**
     * SEC-5 review (#1-#3, #8): a member out of reach reads "unknown" on the socket, never "offline", so a
     * Browse-a-city tile keeps its HTTP dot; and the frame is the same whether they are online or not.
     */
    @Test
    fun aMemberOutOfReachReadsUnknownOnTheSocketWhetherOnlineOrNot() {
        val near = UUID.randomUUID()
        val farOnline = UUID.randomUUID()
        val farOffline = UUID.randomUUID()
        val answers = mutableMapOf<String, PresenceDeltaDto>()
        testApplication {
            application {
                configurePresenceStreamRoutes(
                    authService = authService(),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots(online = setOf(near, farOnline)),
                    snapshotMinIntervalMillis = 0,
                    gridWatchScope = GridPresenceWatchScope { _, ids -> ids - farOnline - farOffline },
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(subscribeFrame(near, farOnline, farOffline))
                    repeat(3) { nextDelta().let { answers[it.userId] = it } }
                }
            }
        }
        assertEquals(true, answers.getValue(near.toString()).online)
        assertEquals(true, answers.getValue(near.toString()).known)
        val online = answers.getValue(farOnline.toString())
        val offline = answers.getValue(farOffline.toString())
        assertEquals(false, online.known)
        assertEquals(online.copy(userId = ""), offline.copy(userId = ""), "no oracle: identical frames")
    }

    /** SEC-5 review #12: a change refused for budget is applied once budget returns, with no new frame. */
    @Test
    fun aWatchChangeRefusedForBudgetIsAppliedWhenBudgetReturns() =
        testApplication {
            val online = UUID.randomUUID()
            val counters = CountingRateLimitRepository()
            val key = "pynapli:rate:${RateLimitedAction.PRESENCE_SUBSCRIBE}:$viewer"
            counters.counts[key] = 2_400
            application {
                configurePresenceStreamRoutes(
                    authService = authService(),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots(online = setOf(online)),
                    snapshotMinIntervalMillis = 0,
                    gridWatchScope = GridPresenceWatchScope { _, ids -> ids },
                    rateLimitService = RateLimitService(counters),
                    subscribeRetryMillis = 300,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(subscribeFrame(online))
                    assertNull(withTimeoutOrNull(200) { incoming.receive() }, "a refused watch change answered")
                    assertEquals(2_400L, counters.counts[key], "a refused change spends nothing")
                    counters.counts[key] = 0
                    assertEquals(true, nextDelta().online)
                }
            }
        }

    @Test
    fun framesFasterThanTheResolveIntervalCoalesceIntoOneRead() =
        testApplication {
            val reads = AtomicInteger(0)
            application {
                configurePresenceStreamRoutes(
                    authService = authService(),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots(online = emptySet()),
                    snapshotMinIntervalMillis = 0,
                    gridWatchScope =
                        GridPresenceWatchScope { _, ids ->
                            reads.incrementAndGet()
                            ids
                        },
                    watchResolveMinIntervalMillis = 60_000,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    // Two alternating id sets, flipped 40 times: the attack #35 described.
                    val a = UUID.randomUUID()
                    val b = UUID.randomUUID()
                    repeat(40) { i -> send(subscribeFrame(if (i % 2 == 0) a else b)) }
                    delay(500)
                    assertTrue(reads.get() <= 2, "resolved ${reads.get()} times for 40 frames")
                }
            }
        }

    @Test
    fun aWatchChangePastTheBudgetFollowsNobodyNew() =
        testApplication {
            val online = UUID.randomUUID()
            val counters = CountingRateLimitRepository()
            counters.counts["pynapli:rate:${RateLimitedAction.PRESENCE_SUBSCRIBE}:$viewer"] = 2_400
            application {
                configurePresenceStreamRoutes(
                    authService = authService(),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots(online = setOf(online)),
                    snapshotMinIntervalMillis = 0,
                    gridWatchScope = GridPresenceWatchScope { _, ids -> ids },
                    rateLimitService = RateLimitService(counters),
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(subscribeFrame(online))
                    assertNull(withTimeoutOrNull(500) { incoming.receive() }, "a refused watch change answered")
                }
            }
        }

    @Test
    fun aBudgetStoreOutageNeverClosesTheSocket() =
        testApplication {
            val online = UUID.randomUUID()
            val counters = CountingRateLimitRepository().apply { down = true }
            application {
                configurePresenceStreamRoutes(
                    authService = authService(),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots(online = setOf(online)),
                    snapshotMinIntervalMillis = 0,
                    gridWatchScope = GridPresenceWatchScope { _, ids -> ids },
                    rateLimitService = RateLimitService(counters),
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(subscribeFrame(online))
                    assertEquals(true, nextDelta().online)
                }
            }
        }

    private fun subscribeFrame(vararg ids: UUID): Frame.Text =
        Frame.Text(
            streamJson.encodeToString(
                PresenceStreamSubscribeDto.serializer(),
                PresenceStreamSubscribeDto(userIds = ids.map { it.toString() }),
            ),
        )

    private suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.nextDelta(): PresenceDeltaDto {
        val frame = withTimeout(10_000) { incoming.receive() }
        val text = (frame as? Frame.Text)?.readText() ?: fail("Expected text frame")
        return streamJson.decodeFromString(PresenceDeltaDto.serializer(), text)
    }

    private fun snapshots(online: Set<UUID>) =
        PresenceSnapshotService(
            presenceService = PresenceService(ReachPresence(online)),
            visibility = PresenceVisibility { true },
            blockRepository = NoopBlockRepository(),
        )

    private fun authService(): AuthService {
        val issued = Instant.now()
        val session =
            SessionRecord(
                id = UUID.randomUUID(),
                userId = viewer,
                accessTokenHash = Sha256.hash(token),
                refreshTokenHash = Sha256.hash("refresh-$token"),
                accessExpiresAt = issued.plus(1, ChronoUnit.HOURS),
                refreshExpiresAt = issued.plus(30, ChronoUnit.DAYS),
                revokedAt = null,
                userStatus = "active",
            )
        return AuthService(SingleSessionAuthRepository(session))
    }
}

private class ReachPresence(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
