package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.realtime.RealtimeFanout
import com.pynapli.server.realtime.StreamConnectionLimiter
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Clock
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
 * SEC-5 review #12: a watch change refused for the PRESENCE_SUBSCRIBE budget is kept and tried again this much
 * later (unless a newer frame replaced it), so a socket never stays on an old id set once budget returns.
 */
const val PRESENCE_SUBSCRIBE_RETRY_MILLIS: Long = 60_000L

/** After a failed snapshot (a read failed), the socket tries again on its own this much later. */
const val PRESENCE_SNAPSHOT_RETRY_MILLIS: Long = 30_000L

/**
 * Most ids one Swipe presence subscription may watch (S2-7). The app watches the top card and the next
 * two, plus their linked partners (six ids); the tighter cap keeps the Swipe surface, whose gate admits
 * members the Grid never shows, from being used to watch a list of members.
 */
const val MAX_SWIPE_PRESENCE_SUBSCRIPTION: Int = 12

/**
 * Presence sockets one account may hold per replica (S2-7 review). Higher than the other streams'
 * MAX_STREAMS_PER_USER: the Grid and the Swipe deck each open their own presence socket on the same
 * path, so a member on a few devices would otherwise evict their own sockets in a loop. Each surface has
 * its own cap inside it ([MAX_PRESENCE_STREAMS_PER_SURFACE]).
 */
const val MAX_PRESENCE_STREAMS_PER_USER: Int = 10

/**
 * Presence sockets one account may hold per surface per replica (S2-7 second review), inside the total
 * above: 5 watching the Grid and 5 watching the Swipe deck, the other streams' per-account cap each. So
 * the higher total never lets one account watch more Grid ids than before S2-7 (5 x 200). A socket is
 * counted against a surface from its first subscribe frame (it watches nothing before), and moves to
 * the other count when a frame switches its surface; over the cap, that surface's oldest socket closes
 * (TOO_MANY_STREAMS), as for the total.
 */
const val MAX_PRESENCE_STREAMS_PER_SURFACE: Int = 5

/** The connection limiter's key for [surface]'s presence sockets (separate from the path's total). */
private fun presenceSurfaceStreamKey(surface: PresenceSurface): String = "/v1/presence/stream#${surface.wire}"

/**
 * How long a Swipe watch's resolved live ids are trusted (S2-7 second review). The dealt lookup reads
 * "dealt in the last 24 hours, not unmatched" at one moment, and a socket can stay open for days with
 * the same watch, so it is read again once the answer is older than this: before the next transition
 * is forwarded, and on a repeated frame. Five minutes: a card stays live at most 5 minutes past its 24
 * hours (0.35%) and an unmatch stops the dots within 5 minutes, for at most one indexed query per Swipe
 * socket per 5 minutes (the app's watch changes as the deck advances, which resolves it afresh anyway).
 */
const val SWIPE_PRESENCE_WATCH_REFRESH_MILLIS: Long = 5 * 60_000L

/**
 * Which of [userIds] a viewer may follow live on the Swipe surface (S2-7 review): only members actually
 * dealt to them recently, as a card's owner or as the partner shown on it (production: the batched
 * RecentlyDealtLookup over swipe_deck_cards, 24 hours, never an unmatched pair; re-read every
 * [SWIPE_PRESENCE_WATCH_REFRESH_MILLIS] on a long-lived socket). Without this bound a Swipe watch would follow
 * any member id, at any distance, including someone who turned the Grid off.
 */
fun interface SwipePresenceWatchScope {
    suspend fun watchableAmong(
        viewerId: UUID,
        userIds: Set<UUID>,
    ): Set<UUID>
}

/**
 * SEC-5 (#36/#39): which Grid ids a viewer may follow live: members their own Grid could reach, or with a
 * tie they can see (production: [JdbcGridPresenceWatchScope]). Without it a Grid watch followed any
 * member id worldwide. Resolved like a Swipe watch: when the watch changes and again once older than
 * [SWIPE_PRESENCE_WATCH_REFRESH_MILLIS]; a failed read leaves nothing live.
 */
fun interface GridPresenceWatchScope {
    suspend fun followableAmong(
        viewerId: UUID,
        userIds: Set<UUID>,
    ): Set<UUID>
}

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

/**
 * What one presence socket watches: one surface (S2-7) and its ids, replaced whole by each frame.
 * [live] is the part of [userIds] whose live state this socket may be told: on the Grid the ids within the
 * viewer's reach or tied to them ([GridPresenceWatchScope], SEC-5); on
 * Swipe only the ids dealt to the viewer ([SwipePresenceWatchScope]), resolved when the watch changes
 * and again once [resolvedAtMillis] is older than [SWIPE_PRESENCE_WATCH_REFRESH_MILLIS]. Every other id
 * reads "offline" in the snapshot (on a reach-scoped Grid, "unknown": SEC-5 review) and gets no transitions.
 */
internal data class PresenceWatch(
    val surface: PresenceSurface,
    val userIds: Set<UUID>,
    val live: Set<UUID>,
    // When [live] was resolved (clock millis); stamped on every outcome, a failed read included.
    val resolvedAtMillis: Long = 0L,
) {
    companion object {
        val NOTHING = PresenceWatch(PresenceSurface.GRID, emptySet(), emptySet())
    }
}

/**
 * The watch a subscribe frame asks for, or null for a frame to ignore (an unknown surface keeps the
 * previous watch). A missing surface is the Grid, as before S2-7. A Swipe watch starts with nothing
 * live (fail closed); [resolveSwipeWatch] fills it in.
 */
internal fun presenceWatchFor(payload: PresenceStreamSubscribeDto): PresenceWatch? {
    val surface = PresenceSurface.fromWire(payload.surface) ?: return null
    return when (surface) {
        PresenceSurface.GRID -> parseSubscription(payload.userIds).let { ids -> PresenceWatch(surface, ids, ids) }
        PresenceSurface.SWIPE -> PresenceWatch(surface, parseSubscription(payload.userIds, MAX_SWIPE_PRESENCE_SUBSCRIPTION), emptySet())
    }
}

/**
 * [watch] with its live ids resolved at [nowMillis]: a Grid watch as is; a Swipe watch keeps live only
 * the ids [scope] says were dealt to [viewerId], in one batched read. No scope or a failed read: nothing
 * live. Every outcome is stamped, so a failing read is retried once per bound, never once per delta.
 */
internal suspend fun resolveSwipeWatch(
    watch: PresenceWatch,
    viewerId: UUID,
    scope: SwipePresenceWatchScope?,
    nowMillis: Long = 0L,
): PresenceWatch {
    if (watch.surface != PresenceSurface.SWIPE) return watch.copy(resolvedAtMillis = nowMillis)
    if (scope == null || watch.userIds.isEmpty()) return watch.copy(live = emptySet(), resolvedAtMillis = nowMillis)
    val dealt =
        try {
            scope.watchableAmong(viewerId, watch.userIds)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptySet()
        }
    return watch.copy(live = watch.userIds intersect dealt, resolvedAtMillis = nowMillis)
}

/** True when this is a Swipe watch whose live ids were resolved [boundMillis] or more before [nowMillis]. */
internal fun PresenceWatch.isStaleAt(
    nowMillis: Long,
    boundMillis: Long,
): Boolean = surface == PresenceSurface.SWIPE && nowMillis - resolvedAtMillis >= boundMillis

/** [isStaleAt], and with [gridScoped] a Grid watch too (SEC-5: a Grid watch is reach-scoped as well). */
internal fun PresenceWatch.isStaleAt(
    nowMillis: Long,
    boundMillis: Long,
    gridScoped: Boolean,
): Boolean = (surface == PresenceSurface.SWIPE || gridScoped) && nowMillis - resolvedAtMillis >= boundMillis

/**
 * [watch] with its live ids resolved at [nowMillis]: a Swipe watch by [resolveSwipeWatch]; a Grid watch
 * keeps live only the ids [gridScope] says the viewer may follow (SEC-5), in one batched read, nothing on
 * a failed read. Without a [gridScope] (unit tests and local wiring only) a Grid watch stays as parsed.
 */
internal suspend fun resolvePresenceWatch(
    watch: PresenceWatch,
    viewerId: UUID,
    swipeScope: SwipePresenceWatchScope?,
    gridScope: GridPresenceWatchScope?,
    nowMillis: Long = 0L,
): PresenceWatch {
    if (watch.surface == PresenceSurface.SWIPE || gridScope == null) {
        return resolveSwipeWatch(watch, viewerId, swipeScope, nowMillis)
    }
    if (watch.userIds.isEmpty()) return watch.copy(live = emptySet(), resolvedAtMillis = nowMillis)
    val followable =
        try {
            gridScope.followableAmong(viewerId, watch.userIds)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptySet()
        }
    return watch.copy(live = watch.userIds intersect followable, resolvedAtMillis = nowMillis)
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
    // S2-7 review: who a Swipe watch may follow live (cards dealt to the viewer). Null: nobody (fail closed).
    swipeWatchScope: SwipePresenceWatchScope? = null,
    // S2-7 second review: a Swipe watch's live ids are read again once older than the bound.
    clock: Clock = Clock.systemUTC(),
    swipeWatchRefreshMillis: Long = SWIPE_PRESENCE_WATCH_REFRESH_MILLIS,
    // SEC-5 (#36/#39): who a Grid watch may follow live (the viewer's reach or a visible tie). Null keeps
    // every parsed Grid id live: unit tests and local wiring only; production always supplies it.
    gridWatchScope: GridPresenceWatchScope? = null,
    // SEC-5 (#39): a cross-replica budget on applied watch changes (PRESENCE_SUBSCRIBE). Null: no budget.
    rateLimitService: com.pynapli.server.safety.RateLimitService? = null,
    // SEC-5 (#35): at most one watch resolve (a DB read) per socket this often; frames in between coalesce.
    watchResolveMinIntervalMillis: Long = snapshotMinIntervalMillis,
    // SEC-5 review #12: a watch change refused for budget is tried again this much later.
    subscribeRetryMillis: Long = PRESENCE_SUBSCRIBE_RETRY_MILLIS,
) {
    installRealtimeWebSocketsIfNeeded()

    val logger = LoggerFactory.getLogger("PresenceStreamRoutes")

    routing {
        webSocket("/v1/presence/stream") {
            val viewerId = authenticateStream(authService, maxStreamsPerUser = MAX_PRESENCE_STREAMS_PER_USER) ?: return@webSocket

            val session = this
            // The surface this socket is counted against (MAX_PRESENCE_STREAMS_PER_SURFACE); none until
            // its first frame. Only the frame loop below and its finally touch it.
            var countedSurface: PresenceSurface? = null

            fun countAgainst(surface: PresenceSurface) {
                if (countedSurface == surface) return
                countedSurface?.let { previous -> StreamConnectionLimiter.unregister(presenceSurfaceStreamKey(previous), viewerId, session) }
                countedSurface = surface
                StreamConnectionLimiter
                    .register(presenceSurfaceStreamKey(surface), viewerId, session, MAX_PRESENCE_STREAMS_PER_SURFACE)
                    ?.let(StreamConnectionLimiter::evict)
            }

            val subscription = AtomicReference(PresenceWatch.NOTHING)
            // One resolve at a time per socket (a frame's or a refresh's), so a slow refresh never
            // overwrites a newer frame's watch.
            val watchLock = Mutex()
            // One snapshot worker per socket: a conflated signal, so subscribe frames that arrive while
            // a snapshot runs (or during the pause after it) collapse into one pass over the latest set.
            val snapshotSignal = Channel<Unit>(Channel.CONFLATED)

            // S2-7 second review: the watch, with a Swipe watch's live ids read again first once they are
            // older than the bound. At most one dealt lookup per bound per socket (the stamp moves on
            // success and failure alike). Ids whose live status changed are answered again by the
            // snapshot worker: the identical "offline" frame for an id that left (its 24 hours ran out,
            // an unmatch, a failed read), the current state for one that joined (a card dealt since).
            val gridScoped = gridWatchScope != null

            suspend fun currentWatch(): PresenceWatch {
                val seen = subscription.get()
                if (!seen.isStaleAt(clock.millis(), swipeWatchRefreshMillis, gridScoped)) return seen
                return watchLock.withLock {
                    val current = subscription.get()
                    if (!current.isStaleAt(clock.millis(), swipeWatchRefreshMillis, gridScoped)) return@withLock current
                    val refreshed = resolvePresenceWatch(current, viewerId, swipeWatchScope, gridWatchScope, clock.millis())
                    if (!subscription.compareAndSet(current, refreshed)) return@withLock subscription.get()
                    if (refreshed.live != current.live) snapshotSignal.trySend(Unit)
                    refreshed
                }
            }

            val emitterJob =
                launch {
                    broadcaster.transitions
                        // Own bounded buffer: the block check below is a DB read, and a slow socket
                        // must drop its oldest presence deltas rather than hold up everyone else's.
                        .buffer(RealtimeFanout.PER_CONNECTION_BUFFER, BufferOverflow.DROP_OLDEST)
                        .filter { transition ->
                            // Re-resolved first when stale, so an expired or unmatched card never passes
                            // on an old answer; while fresh this is one clock read.
                            val watch = currentWatch()
                            // S2-7 review: the surfaces the member could be shown on were read once at
                            // emission and travel with the transition, so this socket keeps only its
                            // own surface's without a query per delta. Unflagged: dropped (fail closed).
                            if (!transition.liveOn(watch.surface)) return@filter false
                            val targetId = runCatching { UUID.fromString(transition.userId) }.getOrNull() ?: return@filter false
                            targetId in watch.live &&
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

            val snapshotJob =
                snapshots?.let { service ->
                    launch {
                        val answered = mutableSetOf<UUID>()
                        var answeredSurface = PresenceSurface.GRID
                        var answeredLive = emptySet<UUID>()
                        for (signal in snapshotSignal) {
                            // Never answers "online" on a stale Swipe answer either.
                            val watch = currentWatch()
                            // An answer holds only for the surface it was given on (S2-7).
                            if (watch.surface != answeredSurface) {
                                answered.clear()
                                answeredSurface = watch.surface
                            }
                            // ...and for the live status it was given under: an id that left or joined
                            // the live set since (a re-resolved Swipe watch) is answered again.
                            answered.removeAll((answeredLive - watch.live) + (watch.live - answeredLive))
                            val entering = presenceIdsEntering(watch.userIds, answered)
                            if (entering.isEmpty()) {
                                answeredLive = watch.live
                                continue
                            }
                            // Ids outside watch.live read "offline" on Swipe (a card never dealt to this viewer) and
                            // "unknown" on a reach-scoped Grid (SEC-5 review: the client keeps its HTTP dot).
                            val frames =
                                service.snapshot(
                                    viewerId,
                                    entering,
                                    watch.surface,
                                    liveIds = watch.live,
                                    unknownOutsideLive = gridScoped && watch.surface == PresenceSurface.GRID,
                                )
                            // A failed snapshot answers nothing; leave its ids unanswered, and keep the live
                            // set they were last answered under, so the next pass still sees an id that left
                            // scope as changed and answers it "offline" (S2-7 third review).
                            if (frames.isNotEmpty()) {
                                answered += entering
                                answeredLive = watch.live
                            } else {
                                // Retry on its own, slowly: nothing else may signal (the watch is fresh and
                                // unchanged), and a card that left scope must not keep its "online" dot.
                                launch {
                                    delay(PRESENCE_SNAPSHOT_RETRY_MILLIS)
                                    snapshotSignal.trySend(Unit)
                                }
                            }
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

            // SEC-5 (#35): the latest requested watch, resolved by one worker at most once per
            // [watchResolveMinIntervalMillis]; frames arriving faster replace it (only the newest counts),
            // so a client flipping between id sets costs at most one DB read a second per socket.
            val pendingWatch = AtomicReference<PresenceWatch?>(null)
            val resolveSignal = Channel<Unit>(Channel.CONFLATED)

            // SEC-5 (#39): each applied watch change spends the account's PRESENCE_SUBSCRIBE budget, across
            // replicas. A Redis failure never closes the socket: the watch is still reach-scoped.
            suspend fun withinSubscribeBudget(): Boolean {
                val limiter = rateLimitService ?: return true
                val action = com.pynapli.server.safety.RateLimitedAction.PRESENCE_SUBSCRIBE
                return try {
                    // Peek first, so a refused change (and each retry of it) never spends the budget.
                    limiter.peek(viewerId, action).allowed && limiter.check(viewerId, action).allowed
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    logger.debug("Presence subscribe budget unavailable: {}", error.message)
                    true
                }
            }

            // SEC-5 review #12: at most one budget retry pending per socket.
            val budgetRetryScheduled =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)

            fun retryAfterBudget(requested: PresenceWatch) {
                // A newer frame wins; otherwise the refused change waits for the retry.
                pendingWatch.compareAndSet(null, requested)
                if (!budgetRetryScheduled.compareAndSet(false, true)) return
                launch {
                    delay(subscribeRetryMillis)
                    budgetRetryScheduled.set(false)
                    resolveSignal.trySend(Unit)
                }
            }

            val resolverJob =
                launch {
                    for (signal in resolveSignal) {
                        val requested = pendingWatch.getAndSet(null) ?: continue
                        // A changed watch is resolved before it is set, so the emitter and the snapshot never
                        // see unchecked ids. A repeat of the current watch keeps its resolved live ids until
                        // they are older than the bound; then the snapshot worker (and the emitter) resolve it
                        // again through currentWatch, so a card dealt since goes live on a repeated frame too.
                        val current = subscription.get()
                        val changed = requested.surface != current.surface || requested.userIds != current.userIds
                        if (changed) {
                            // Over budget: the previous watch stays (a refused change follows nobody new) and the
                            // change is tried again later, so it is applied once budget returns (review #12).
                            if (!withinSubscribeBudget()) {
                                retryAfterBudget(requested)
                                continue
                            }
                            watchLock.withLock {
                                subscription.set(resolvePresenceWatch(requested, viewerId, swipeWatchScope, gridWatchScope, clock.millis()))
                            }
                        }
                        snapshotSignal.trySend(Unit)
                        // Only a resolve that read the database waits out the interval.
                        val readDatabase =
                            if (requested.surface == PresenceSurface.SWIPE) swipeWatchScope != null else gridWatchScope != null
                        if (changed && readDatabase) delay(watchResolveMinIntervalMillis)
                    }
                }

            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val payload =
                        runCatching {
                            streamJson.decodeFromString(PresenceStreamSubscribeDto.serializer(), frame.readText())
                        }.getOrNull() ?: continue
                    val requested = presenceWatchFor(payload) ?: continue
                    countAgainst(requested.surface)
                    pendingWatch.set(requested)
                    resolveSignal.trySend(Unit)
                }
            } catch (_: ClosedReceiveChannelException) {
                // Client disconnected; fall through.
            } finally {
                countedSurface?.let { surface -> StreamConnectionLimiter.unregister(presenceSurfaceStreamKey(surface), viewerId, session) }
                resolveSignal.close()
                resolverJob.cancel()
                snapshotSignal.close()
                snapshotJob?.cancel()
                emitterJob.cancel()
            }
        }
    }
}
