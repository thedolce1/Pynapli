package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.realtime.MAX_STREAMS_PER_USER
import com.pynapli.server.realtime.RealtimeRelay
import com.pynapli.server.safety.BlockRecord
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.BlockSummaryRecord
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.server.testsupport.receiveWhileEmitting
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

class PresenceStreamRouteTest {
    private val streamJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @Test
    fun subscribedClientReceivesOnlineDeltaForSubscribedTarget() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val targetId = UUID.randomUUID()
            val viewerToken = "viewer-token"
            val authService = singleSessionAuthService(viewerToken, viewerId)
            val broadcaster = PresenceBroadcaster()
            val blockRepository = NoopBlockRepository()

            application {
                configurePresenceStreamRoutes(
                    authService = authService,
                    broadcaster = broadcaster,
                    blockRepository = blockRepository,
                )
            }

            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                client.webSocket("/v1/presence/stream", request = {
                    header(HttpHeaders.Authorization, "Bearer $viewerToken")
                }) {
                    send(
                        Frame.Text(
                            streamJson.encodeToString(
                                PresenceStreamSubscribeDto.serializer(),
                                PresenceStreamSubscribeDto(userIds = listOf(targetId.toString())),
                            ),
                        ),
                    )
                    val frame =
                        receiveWhileEmitting {
                            broadcaster.emit(
                                PresenceDeltaDto(
                                    userId = targetId.toString(),
                                    online = true,
                                    lastActiveAt = Instant.parse("2026-05-09T12:00:00Z").toString(),
                                ).onAllSurfaces(),
                            )
                        }
                    val text = (frame as? Frame.Text)?.readText() ?: fail("Expected text frame")
                    val delta = streamJson.decodeFromString(PresenceDeltaDto.serializer(), text)
                    assertEquals(targetId.toString(), delta.userId)
                    assertEquals(true, delta.online)
                }
            }
        }

    @Test
    fun deltaForUnsubscribedTargetIsNotDelivered() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val subscribedId = UUID.randomUUID()
            val unsubscribedId = UUID.randomUUID()
            val viewerToken = "viewer-token"
            val authService = singleSessionAuthService(viewerToken, viewerId)
            val broadcaster = PresenceBroadcaster()
            val blockRepository = NoopBlockRepository()

            application {
                configurePresenceStreamRoutes(
                    authService = authService,
                    broadcaster = broadcaster,
                    blockRepository = blockRepository,
                )
            }

            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                client.webSocket("/v1/presence/stream", request = {
                    header(HttpHeaders.Authorization, "Bearer $viewerToken")
                }) {
                    send(
                        Frame.Text(
                            streamJson.encodeToString(
                                PresenceStreamSubscribeDto.serializer(),
                                PresenceStreamSubscribeDto(userIds = listOf(subscribedId.toString())),
                            ),
                        ),
                    )
                    val first =
                        receiveWhileEmitting {
                            broadcaster.emit(
                                PresenceDeltaDto(
                                    userId = unsubscribedId.toString(),
                                    online = true,
                                    lastActiveAt = Instant.parse("2026-05-09T12:00:00Z").toString(),
                                ).onAllSurfaces(),
                            )

                            broadcaster.emit(
                                PresenceDeltaDto(
                                    userId = subscribedId.toString(),
                                    online = true,
                                    lastActiveAt = Instant.parse("2026-05-09T12:00:01Z").toString(),
                                ).onAllSurfaces(),
                            )
                            // Sentinel pattern: a delta that must arrive is emitted right after the one that must not.
                            // The first frame must be the sentinel; if the earlier delta leaked, it would arrive first.
                            // (A tryReceive() check returns immediately and could never fail.)
                        }
                    val text = (first as? Frame.Text)?.readText() ?: fail("Expected text frame")
                    assertTrue(subscribedId.toString() in text, "Expected the sentinel delta first, got: $text")
                    assertFalse(unsubscribedId.toString() in text, "No frame should arrive for an unsubscribed target")
                }
            }
        }

    @Test
    fun deltaForBlockedRelationshipIsFiltered() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val blockedTargetId = UUID.randomUUID()
            val visibleTargetId = UUID.randomUUID()
            val viewerToken = "viewer-token"
            val authService = singleSessionAuthService(viewerToken, viewerId)
            val broadcaster = PresenceBroadcaster()
            val blockRepository = BlockingBlockRepository(blockedPair = setOf(setOf(viewerId, blockedTargetId)))

            application {
                configurePresenceStreamRoutes(
                    authService = authService,
                    broadcaster = broadcaster,
                    blockRepository = blockRepository,
                )
            }

            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                client.webSocket("/v1/presence/stream", request = {
                    header(HttpHeaders.Authorization, "Bearer $viewerToken")
                }) {
                    send(
                        Frame.Text(
                            streamJson.encodeToString(
                                PresenceStreamSubscribeDto.serializer(),
                                PresenceStreamSubscribeDto(userIds = listOf(blockedTargetId.toString(), visibleTargetId.toString())),
                            ),
                        ),
                    )
                    val first =
                        receiveWhileEmitting {
                            broadcaster.emit(
                                PresenceDeltaDto(
                                    userId = blockedTargetId.toString(),
                                    online = true,
                                    lastActiveAt = Instant.parse("2026-05-09T12:00:00Z").toString(),
                                ).onAllSurfaces(),
                            )

                            broadcaster.emit(
                                PresenceDeltaDto(
                                    userId = visibleTargetId.toString(),
                                    online = true,
                                    lastActiveAt = Instant.parse("2026-05-09T12:00:01Z").toString(),
                                ).onAllSurfaces(),
                            )
                            // Sentinel pattern (see above): the unblocked target's delta must be the first frame.
                        }
                    val text = (first as? Frame.Text)?.readText() ?: fail("Expected text frame")
                    assertTrue(visibleTargetId.toString() in text, "Expected the sentinel delta first, got: $text")
                    assertFalse(blockedTargetId.toString() in text, "Blocked targets must not leak presence to viewer")
                }
            }
        }

    // S2-7 review: the emission gate's surfaces travel with the transition and each socket filters on its
    // own surface's flag (no gate query per delta, and no fail-open path without a snapshot service).
    @Test
    fun aGridSocketForwardsOnlyTransitionsFlaggedForTheGridAndSendsNoFlags() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val swipeOnlyId = UUID.randomUUID()
            val unflaggedId = UUID.randomUUID()
            val gridId = UUID.randomUUID()
            val viewerToken = "viewer-token"
            val broadcaster = PresenceBroadcaster()

            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(viewerToken, viewerId),
                    broadcaster = broadcaster,
                    blockRepository = NoopBlockRepository(),
                )
            }

            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                client.webSocket("/v1/presence/stream", request = {
                    header(HttpHeaders.Authorization, "Bearer $viewerToken")
                }) {
                    send(
                        Frame.Text(
                            streamJson.encodeToString(
                                PresenceStreamSubscribeDto.serializer(),
                                PresenceStreamSubscribeDto(userIds = listOf(swipeOnlyId, unflaggedId, gridId).map { it.toString() }),
                            ),
                        ),
                    )
                    val first =
                        receiveWhileEmitting {
                            broadcaster.emit(
                                PresenceTransition(swipeOnlyId.toString(), online = true, lastActiveAt = MINUTE, grid = false, swipe = true),
                            )
                            broadcaster.emit(
                                PresenceTransition(unflaggedId.toString(), online = true, lastActiveAt = MINUTE, grid = false, swipe = false),
                            )
                            broadcaster.emit(
                                PresenceTransition(gridId.toString(), online = true, lastActiveAt = MINUTE, grid = true, swipe = false),
                            )
                        }
                    val text = (first as? Frame.Text)?.readText() ?: fail("Expected text frame")
                    assertTrue(gridId.toString() in text, "Expected the Grid-flagged sentinel first, got: $text")
                    // The wire shape is unchanged: the surface flags never reach a client.
                    assertFalse("\"grid\"" in text || "\"swipe\"" in text, "Surface flags leaked to the client: $text")
                    assertEquals(
                        PresenceDeltaDto(gridId.toString(), online = true, lastActiveAt = MINUTE),
                        streamJson.decodeFromString(PresenceDeltaDto.serializer(), text),
                    )
                }
            }
        }

    // S2-7 review: the Grid and the Swipe deck each hold a presence socket on this one path, so its cap
    // is higher than the other streams' (a member on three devices must not evict their own sockets).
    @Test
    fun presenceKeepsMoreSocketsPerAccountThanTheOtherStreams() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val viewerToken = "many-devices"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(viewerToken, viewerId),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                )
            }
            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                // One more than every other stream allows: the oldest presence socket stays open.
                val sockets =
                    (0..MAX_STREAMS_PER_USER).map {
                        client
                            .webSocketSession("/v1/presence/stream") { header(HttpHeaders.Authorization, "Bearer $viewerToken") }
                            .also { delay(200) }
                    }
                delay(500)
                assertFalse(sockets.first().closeReason.isCompleted, "the oldest presence socket was evicted")
                assertTrue(MAX_PRESENCE_STREAMS_PER_USER > MAX_STREAMS_PER_USER)
                sockets.forEach { runCatching { it.close() } }
            }
        }

    // S2-7 second review: the total of 10 is split 5 per surface, so one account can't hold 10 Grid
    // sockets (twice the Grid ids it could watch before S2-7).
    @Test
    fun aSixthGridPresenceSocketClosesTheOldestGridOne() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val viewerToken = "six-grid-sockets"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(viewerToken, viewerId),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                )
            }
            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                val sockets =
                    (0..MAX_PRESENCE_STREAMS_PER_SURFACE).map {
                        client
                            .webSocketSession("/v1/presence/stream") { header(HttpHeaders.Authorization, "Bearer $viewerToken") }
                            .also { socket ->
                                socket.send(Frame.Text(subscribeFrame(surface = null)))
                                delay(200)
                            }
                    }
                val reason = withTimeout(5_000) { sockets.first().closeReason.await() }
                assertEquals("TOO_MANY_STREAMS", reason?.message, "six Grid sockets stayed open: the per-surface cap is gone")
                assertFalse(sockets.last().closeReason.isCompleted, "the newest Grid socket was closed")
                sockets.forEach { runCatching { it.close() } }
            }
        }

    @Test
    fun fiveGridAndFiveSwipePresenceSocketsAllStayOpen() =
        testApplication {
            val viewerId = UUID.randomUUID()
            val viewerToken = "grid-and-swipe-sockets"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(viewerToken, viewerId),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                )
            }
            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                val surfaces =
                    List(MAX_PRESENCE_STREAMS_PER_SURFACE) { null } +
                        List(MAX_PRESENCE_STREAMS_PER_SURFACE) { PresenceStreamSubscribeDto.SURFACE_SWIPE }
                val sockets =
                    surfaces.map { surface ->
                        client
                            .webSocketSession("/v1/presence/stream") { header(HttpHeaders.Authorization, "Bearer $viewerToken") }
                            .also { socket ->
                                socket.send(Frame.Text(subscribeFrame(surface)))
                                delay(200)
                            }
                    }
                delay(500)
                assertTrue(sockets.none { it.closeReason.isCompleted }, "a socket was evicted although each surface is within its cap")
                assertTrue(2 * MAX_PRESENCE_STREAMS_PER_SURFACE <= MAX_PRESENCE_STREAMS_PER_USER)
                sockets.forEach { runCatching { it.close() } }
            }
        }

    private fun subscribeFrame(surface: String?): String =
        streamJson.encodeToString(
            PresenceStreamSubscribeDto.serializer(),
            PresenceStreamSubscribeDto(userIds = listOf(UUID.randomUUID().toString()), surface = surface),
        )

    @Test
    fun aRelayedDeltaWithoutSurfaceFlagsNeverReachesTheBroadcaster() =
        runBlocking {
            // Through the production relay decoder (RealtimeFanout, ignoreUnknownKeys): a pre-review
            // payload (no flags) on the presence topic must be dropped, never read as "live everywhere".
            val relay = CapturingRelay()
            val broadcaster = PresenceBroadcaster(relay = relay)
            val received = mutableListOf<PresenceTransition>()
            coroutineScope {
                val collector = broadcaster.transitions.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                val deliver = relay.handlers["pynapli:realtime:presence.v2"] ?: fail("no presence.v2 relay subscription: ${relay.handlers.keys}")
                deliver(relayEnvelope(streamJson.encodeToString(PresenceDeltaDto.serializer(), PresenceDeltaDto("unflagged", online = true, lastActiveAt = MINUTE))))
                // Control through the same handler: a flagged payload from another replica arrives, so
                // "nothing arrived" above is not an envelope the test got wrong.
                deliver(
                    relayEnvelope(
                        streamJson.encodeToString(
                            PresenceTransition.serializer(),
                            PresenceTransition("flagged", online = true, lastActiveAt = MINUTE, grid = true, swipe = false),
                        ),
                    ),
                )
                withTimeoutOrNull(2_000) { while (received.isEmpty()) delay(5) }
                delay(100)
                collector.cancel()
            }
            assertEquals(listOf("flagged"), received.map { it.userId })
        }

    /** The relay's wire envelope (RealtimeFanout's private RelayEnvelope) from another replica. */
    private fun relayEnvelope(payload: String): String =
        buildJsonObject {
            put("origin", "another-replica")
            put("payload", payload)
        }.toString()

    private class CapturingRelay : RealtimeRelay {
        val handlers = java.util.concurrent.ConcurrentHashMap<String, (String) -> Unit>()

        override fun publish(
            channel: String,
            message: String,
        ) {}

        override fun subscribe(
            channel: String,
            onMessage: (String) -> Unit,
        ) {
            handlers[channel] = onMessage
        }
    }

    private fun singleSessionAuthService(
        token: String,
        userId: UUID,
    ): AuthService {
        val now = Instant.now()
        val session =
            SessionRecord(
                id = UUID.randomUUID(),
                userId = userId,
                accessTokenHash = Sha256.hash(token),
                refreshTokenHash = Sha256.hash("refresh-$token"),
                accessExpiresAt = now.plus(1, ChronoUnit.HOURS),
                refreshExpiresAt = now.plus(30, ChronoUnit.DAYS),
                revokedAt = null,
                userStatus = "active",
            )
        return AuthService(SingleSessionAuthRepository(session))
    }

    private companion object {
        const val MINUTE = "2026-05-09T12:00:00Z"
    }
}

/** A test transition the emission gate admitted for every surface (a Grid socket forwards it). */
internal fun PresenceDeltaDto.onAllSurfaces(): PresenceTransition = PresenceTransition.of(this, PresenceSurface.entries.toSet())

internal class NoopBlockRepository : BlockRepository {
    override suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord = throw UnsupportedOperationException()

    override suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean = false

    override suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord> = emptyList()

    override suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = false

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> = emptySet()
}

private class BlockingBlockRepository(
    private val blockedPair: Set<Set<UUID>>,
) : BlockRepository {
    override suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord = throw UnsupportedOperationException()

    override suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean = false

    override suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord> = emptyList()

    override suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = setOf(userIdA, userIdB) in blockedPair

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> = emptySet()
}
