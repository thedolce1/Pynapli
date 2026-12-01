package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.safety.BlockRecord
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.BlockSummaryRecord
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * Cards entering the presence window get their current state (GRID_IMPLEMENTATION_SPEC "Client
 * behavior"): one batched, gated snapshot of the ids a subscription adds, bounded per socket.
 */
class PresenceSnapshotTest {
    private val streamJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private val now: Instant = Instant.parse("2026-12-01T21:14:37Z")
    private val viewer: UUID = UUID.randomUUID()

    private fun service(
        online: Set<UUID>,
        broadcastable: (UUID) -> Boolean = { true },
        blocked: Set<UUID> = emptySet(),
        hiddenFromViewer: Set<UUID> = emptySet(),
        presenceFails: Boolean = false,
    ) = PresenceSnapshotService(
        presenceService = PresenceService(SnapshotPresence(online, presenceFails)),
        visibility = PresenceVisibility { broadcastable(it) },
        blockRepository = RelatedBlocks(blocked),
        contactBlockVisibility = HidingFrom(hiddenFromViewer),
        clock = Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun answersEveryAskedIdWithItsCurrentStateAndNoRealTimestamp() =
        runBlocking {
            val on = UUID.randomUUID()
            val off = UUID.randomUUID()

            val frames = service(online = setOf(on)).snapshot(viewer, listOf(on, off))

            assertEquals(mapOf(on.toString() to true, off.toString() to false), frames.associate { it.userId to it.online })
            // The answer time cut to the minute, the same shape as a transition: never last activity.
            assertTrue(frames.all { it.lastActiveAt == "2026-12-01T21:14:00Z" }, frames.toString())
        }

    @Test
    fun gatedMembersReadExactlyLikeSomeoneOffline() =
        runBlocking {
            val incognito = UUID.randomUUID()
            val blocked = UUID.randomUUID()
            val hiding = UUID.randomUUID()
            val offline = UUID.randomUUID()
            val everyone = listOf(incognito, blocked, hiding, offline)

            val frames =
                service(
                    // All "online" in Redis: only the gates can make them read offline.
                    online = everyone.toSet(),
                    broadcastable = { it != incognito },
                    blocked = setOf(blocked),
                    hiddenFromViewer = setOf(hiding),
                ).snapshot(viewer, everyone)

            val online = frames.associate { it.userId to it.online }
            assertEquals(false, online[incognito.toString()], "not broadcastable (incognito, hidden, quarantined)")
            assertEquals(false, online[blocked.toString()], "blocked either way")
            assertEquals(false, online[hiding.toString()], "hides from the viewer")
            assertEquals(true, online[offline.toString()])
            // A frame for every asked id, identical in shape: silence would single the gated ones out.
            assertEquals(everyone.map { it.toString() }.toSet(), online.keys)
            assertEquals(1, frames.map { it.lastActiveAt }.distinct().size)
        }

    @Test
    fun aFailureAnswersNothingAndTheCardKeepsWhatThePageSaid() =
        runBlocking {
            val dbDown = service(online = emptySet(), broadcastable = { error("db down") })
            assertTrue(dbDown.snapshot(viewer, listOf(UUID.randomUUID())).isEmpty())
            val redisDown = service(online = emptySet(), presenceFails = true)
            assertTrue(redisDown.snapshot(viewer, listOf(UUID.randomUUID())).isEmpty())
        }

    @Test
    fun theSnapshotIsCappedLikeTheSubscription() =
        runBlocking {
            val ids = List(MAX_PRESENCE_SUBSCRIPTION + 50) { UUID.randomUUID() }
            assertEquals(MAX_PRESENCE_SUBSCRIPTION, service(online = emptySet()).snapshot(viewer, ids).size)
        }

    @Test
    fun onlyIdsNotYetAnsweredSinceTheyEnteredAreAnswered() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val c = UUID.randomUUID()
        val answered = mutableSetOf<UUID>()

        assertEquals(setOf(a, b), presenceIdsEntering(setOf(a, b), answered))
        answered += setOf(a, b)
        // Scrolling on: only the newcomer.
        assertEquals(setOf(c), presenceIdsEntering(setOf(b, c), answered))
        answered += c
        // a left the window and came back: its transitions were not sent meanwhile, so ask again.
        assertEquals(setOf(a), presenceIdsEntering(setOf(a, b, c), answered))
    }

    @Test
    fun subscribingSendsTheCurrentStateOfCardsEnteringAndRepeatsNothing() =
        testApplication {
            val first = UUID.randomUUID()
            val second = UUID.randomUUID()
            val token = "viewer-token"
            val reads = AtomicInteger(0)
            val snapshots =
                PresenceSnapshotService(
                    presenceService = PresenceService(SnapshotPresence(online = setOf(first), fail = false, reads = reads)),
                    visibility = PresenceVisibility { true },
                    blockRepository = NoopBlockRepository(),
                )

            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = NoopBlockRepository(),
                    snapshots = snapshots,
                    snapshotMinIntervalMillis = 0,
                )
            }
            val client = createClient { install(ClientWebSockets) }

            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    suspend fun subscribe(vararg ids: UUID) =
                        send(
                            Frame.Text(
                                streamJson.encodeToString(
                                    PresenceStreamSubscribeDto.serializer(),
                                    PresenceStreamSubscribeDto(userIds = ids.map { it.toString() }),
                                ),
                            ),
                        )

                    suspend fun next(): PresenceDeltaDto {
                        val frame = withTimeout(10_000) { incoming.receive() }
                        val text = (frame as? Frame.Text)?.readText() ?: fail("Expected text frame")
                        return streamJson.decodeFromString(PresenceDeltaDto.serializer(), text)
                    }

                    // No transition was ever emitted: the frame is the snapshot.
                    subscribe(first)
                    val firstAnswer = next()
                    assertEquals(first.toString(), firstAnswer.userId)
                    assertEquals(true, firstAnswer.online)

                    // The window moves on: only the card entering it is answered, not the one already in.
                    subscribe(first, second)
                    val secondAnswer = next()
                    assertEquals(second.toString(), secondAnswer.userId)
                    assertEquals(false, secondAnswer.online)
                    assertEquals(2, reads.get(), "one batched presence read per snapshot")
                }
            }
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
}

private class SnapshotPresence(
    private val online: Set<UUID>,
    private val fail: Boolean,
    private val reads: AtomicInteger = AtomicInteger(0),
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> {
        reads.incrementAndGet()
        if (fail) error("redis down")
        return userIds.filterTo(mutableSetOf()) { it in online }
    }
}

private class RelatedBlocks(
    private val blocked: Set<UUID>,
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
    ): Boolean = userIdA in blocked || userIdB in blocked

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> = blocked
}

private class HidingFrom(
    private val hidden: Set<UUID>,
) : ContactBlockVisibility {
    override suspend fun hiddenFrom(viewerUserId: UUID): Set<UUID> = hidden

    override suspend fun isHiddenFrom(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): Boolean = otherUserId in hidden

    override fun viewerToken(viewerUserId: UUID): String = "test"
}
