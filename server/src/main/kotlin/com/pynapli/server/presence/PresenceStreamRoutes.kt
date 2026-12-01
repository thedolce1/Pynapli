package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.realtime.RealtimeFanout
import com.pynapli.server.realtime.authenticateStream
import com.pynapli.server.realtime.installRealtimeWebSocketsIfNeeded
import com.pynapli.server.realtime.streamJson
import com.pynapli.server.safety.BlockRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Most ids one presence socket may watch. A Grid screen subscribes to its visible cards (a few pages at
 * most); a longer list is cut to the first [MAX_PRESENCE_SUBSCRIPTION] distinct valid ids, so the
 * stream can't be used to watch a large list of members at once. The stream carries transitions, only
 * for broadcastable members (PresenceVisibility), plus, with a [PresenceSnapshotService], the current
 * state of the ids each subscription adds (at most one snapshot per [PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS]).
 */
const val MAX_PRESENCE_SUBSCRIPTION: Int = 200

/**
 * At most one subscribe snapshot per socket this often. The client already waits for the visible range
 * to settle (300 ms); this bounds a client that doesn't: a burst of subscribe frames coalesces into one
 * snapshot of the latest set's new ids, so a fast scroll costs at most one batched read a second.
 */
const val PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS: Long = 1_000L

internal fun parseSubscription(userIds: List<String>): Set<UUID> =
    userIds
        .asSequence()
        .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        .distinct()
        .take(MAX_PRESENCE_SUBSCRIPTION)
        .toSet()

/**
 * The ids of [current] that still need a snapshot: those not answered on this socket since they last
 * entered. [answered] is trimmed to [current] first, so a card that left the window and came back is
 * answered again (its transitions were not sent while it was out). Measured against what was answered,
 * not the previous subscription, so a subscription superseded before its snapshot ran loses nothing.
 */
internal fun presenceIdsEntering(
    current: Set<UUID>,
    answered: MutableSet<UUID>,
): Set<UUID> {
    answered.retainAll(current)
    return current - answered
}

fun Application.configurePresenceStreamRoutes(
    authService: AuthService,
    broadcaster: PresenceBroadcaster,
    blockRepository: BlockRepository,
    // "Hide from people you know": a viewer never gets presence of someone hiding from them.
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // Cards entering the window get their current state (null: transitions only, as before).
    snapshots: PresenceSnapshotService? = null,
    snapshotMinIntervalMillis: Long = PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS,
) {
    installRealtimeWebSocketsIfNeeded()

    val logger = LoggerFactory.getLogger("PresenceStreamRoutes")

    routing {
        webSocket("/v1/presence/stream") {
            val viewerId = authenticateStream(authService) ?: return@webSocket

            val subscription = AtomicReference<Set<UUID>>(emptySet())

            val emitterJob =
                launch {
                    broadcaster.deltas
                        // Own bounded buffer: the block check below is a DB read, and a slow socket
                        // must drop its oldest presence deltas rather than hold up everyone else's.
                        .buffer(RealtimeFanout.PER_CONNECTION_BUFFER, BufferOverflow.DROP_OLDEST)
                        .filter { delta ->
                            val targetId = runCatching { UUID.fromString(delta.userId) }.getOrNull() ?: return@filter false
                            targetId in subscription.get() &&
                                !blockRepository.isBlockedEitherWay(viewerId, targetId) &&
                                contactBlockVisibility?.isHiddenFrom(viewerUserId = viewerId, otherUserId = targetId) != true
                        }.collect { delta ->
                            runCatching {
                                send(streamJson.encodeToString(PresenceDeltaDto.serializer(), delta))
                            }.onFailure { error ->
                                logger.debug("Failed to send presence delta to viewer={}: {}", viewerId, error.message)
                            }
                        }
                }

            // One snapshot worker per socket: a conflated signal, so subscribe frames that arrive while
            // a snapshot runs (or during the pause after it) collapse into one pass over the latest set.
            val snapshotSignal = Channel<Unit>(Channel.CONFLATED)
            val snapshotJob =
                snapshots?.let { service ->
                    launch {
                        val answered = mutableSetOf<UUID>()
                        for (signal in snapshotSignal) {
                            val entering = presenceIdsEntering(subscription.get(), answered)
                            if (entering.isEmpty()) continue
                            val frames = service.snapshot(viewerId, entering)
                            // A failed snapshot answers nothing; leave its ids unanswered so the next
                            // subscription frame tries them again.
                            if (frames.isNotEmpty()) answered += entering
                            for (frame in frames) {
                                runCatching {
                                    send(streamJson.encodeToString(PresenceDeltaDto.serializer(), frame))
                                }.onFailure { error ->
                                    if (error is kotlinx.coroutines.CancellationException) throw error
                                    logger.debug("Failed to send presence snapshot to viewer={}: {}", viewerId, error.message)
                                }
                            }
                            delay(snapshotMinIntervalMillis)
                        }
                    }
                }

            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val payload =
                        runCatching {
                            streamJson.decodeFromString(PresenceStreamSubscribeDto.serializer(), frame.readText())
                        }.getOrNull() ?: continue
                    subscription.set(parseSubscription(payload.userIds))
                    snapshotSignal.trySend(Unit)
                }
            } catch (_: ClosedReceiveChannelException) {
                // Client disconnected; fall through.
            } finally {
                snapshotSignal.close()
                snapshotJob?.cancel()
                emitterJob.cancel()
            }
        }
    }
}
