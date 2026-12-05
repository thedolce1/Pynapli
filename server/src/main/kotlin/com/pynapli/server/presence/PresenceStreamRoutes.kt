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
 * stream can't be used to watch a large list of members at once. Each socket watches one surface
 * (S2-7: the Grid, or the Swipe deck with [MAX_SWIPE_PRESENCE_SUBSCRIPTION]). The stream carries
 * transitions, only for members that surface could show (PresenceVisibility), plus, with a [PresenceSnapshotService], the current
 * state of the ids each subscription adds (at most one snapshot per [PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS]).
 */
const val MAX_PRESENCE_SUBSCRIPTION: Int = 200

/**
 * At most one subscribe snapshot per socket this often. The client already waits for the visible range
 * to settle (300 ms); this bounds a client that doesn't: a burst of subscribe frames coalesces into one
 * snapshot of the latest set's new ids, so a fast scroll costs at most one batched read a second.
 */
const val PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS: Long = 1_000L

/**
 * Most ids one Swipe presence subscription may watch (S2-7). The app watches the top card and the next
 * two, plus their linked partners (six ids); the tighter cap keeps the Swipe surface, whose gate admits
 * members the Grid never shows, from being used to watch a list of members.
 */
const val MAX_SWIPE_PRESENCE_SUBSCRIPTION: Int = 12

internal fun parseSubscription(
    userIds: List<String>,
    cap: Int = MAX_PRESENCE_SUBSCRIPTION,
): Set<UUID> =
    userIds
        .asSequence()
        .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        .distinct()
        .take(cap)
        .toSet()

/** What one presence socket watches: one surface (S2-7) and its ids, replaced whole by each frame. */
internal data class PresenceWatch(
    val surface: PresenceSurface,
    val userIds: Set<UUID>,
) {
    companion object {
        val NOTHING = PresenceWatch(PresenceSurface.GRID, emptySet())
    }
}

/**
 * The watch a subscribe frame asks for, or null for a frame to ignore (an unknown surface keeps the
 * previous watch). A missing surface is the Grid, as before S2-7.
 */
internal fun presenceWatchFor(payload: PresenceStreamSubscribeDto): PresenceWatch? {
    val surface = PresenceSurface.fromWire(payload.surface) ?: return null
    val cap = if (surface == PresenceSurface.SWIPE) MAX_SWIPE_PRESENCE_SUBSCRIPTION else MAX_PRESENCE_SUBSCRIPTION
    return PresenceWatch(surface, parseSubscription(payload.userIds, cap))
}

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

            val subscription = AtomicReference(PresenceWatch.NOTHING)

            val emitterJob =
                launch {
                    broadcaster.transitions
                        // Own bounded buffer: the block check below is a DB read, and a slow socket
                        // must drop its oldest presence deltas rather than hold up everyone else's.
                        .buffer(RealtimeFanout.PER_CONNECTION_BUFFER, BufferOverflow.DROP_OLDEST)
                        .filter { transition ->
                            val watch = subscription.get()
                            // S2-7 review: the surfaces the member could be shown on were read once at
                            // emission and travel with the transition, so this socket keeps only its
                            // own surface's without a query per delta. Unflagged: dropped (fail closed).
                            if (!transition.liveOn(watch.surface)) return@filter false
                            val targetId = runCatching { UUID.fromString(transition.userId) }.getOrNull() ?: return@filter false
                            targetId in watch.userIds &&
                                !blockRepository.isBlockedEitherWay(viewerId, targetId) &&
                                contactBlockVisibility?.isHiddenFrom(viewerUserId = viewerId, otherUserId = targetId) != true
                        }.collect { transition ->
                            runCatching {
                                // The wire delta only: the surface flags never reach a client.
                                send(streamJson.encodeToString(PresenceDeltaDto.serializer(), transition.toDto()))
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
                        var answeredSurface = PresenceSurface.GRID
                        for (signal in snapshotSignal) {
                            val watch = subscription.get()
                            // An answer holds only for the surface it was given on (S2-7).
                            if (watch.surface != answeredSurface) {
                                answered.clear()
                                answeredSurface = watch.surface
                            }
                            val entering = presenceIdsEntering(watch.userIds, answered)
                            if (entering.isEmpty()) continue
                            val frames = service.snapshot(viewerId, entering, watch.surface)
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
                    subscription.set(presenceWatchFor(payload) ?: continue)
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
