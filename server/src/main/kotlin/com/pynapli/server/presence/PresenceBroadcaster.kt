package com.pynapli.server.presence

import com.pynapli.server.realtime.LocalOnlyRealtimeRelay
import com.pynapli.server.realtime.RealtimeFanout
import com.pynapli.server.realtime.RealtimeRelay
import com.pynapli.shared.network.dto.PresenceDeltaDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/**
 * One online/offline transition inside the server (S2-7 review): the wire delta plus the surfaces the
 * member could be shown on when it was emitted ([PresenceSurfaceEligibility], read once at emission).
 * Each presence socket forwards it only when its own surface's flag is set, so no socket runs an
 * eligibility query per delta. The flags never reach a client: sockets send [toDto]. No defaults, so a
 * relayed payload without the flags fails to decode and is dropped (fail closed).
 */
@Serializable
data class PresenceTransition(
    val userId: String,
    val online: Boolean,
    val lastActiveAt: String,
    val grid: Boolean,
    val swipe: Boolean,
) {
    fun liveOn(surface: PresenceSurface): Boolean =
        when (surface) {
            PresenceSurface.GRID -> grid
            PresenceSurface.SWIPE -> swipe
        }

    fun toDto(): PresenceDeltaDto = PresenceDeltaDto(userId = userId, online = online, lastActiveAt = lastActiveAt)

    companion object {
        fun of(
            delta: PresenceDeltaDto,
            surfaces: Set<PresenceSurface>,
        ): PresenceTransition =
            PresenceTransition(
                userId = delta.userId,
                online = delta.online,
                lastActiveAt = delta.lastActiveAt,
                grid = PresenceSurface.GRID in surfaces,
                swipe = PresenceSurface.SWIPE in surfaces,
            )
    }
}

class PresenceBroadcaster(
    extraBufferCapacity: Int = DEFAULT_BUFFER_CAPACITY,
    relay: RealtimeRelay = LocalOnlyRealtimeRelay,
) {
    private val fanout =
        RealtimeFanout(
            // "v2" since S2-7 review: transitions carry their surfaces. A new topic, so during a rolling
            // deploy an older replica never receives (and forwards to its Grid sockets, which it does
            // not gate per surface) a transition emitted for a Swipe-only member; cross-version presence
            // simply doesn't relay until the deploy finishes (deltas are convenience; HTTP is canonical).
            topic = "presence.v2",
            serializer = PresenceTransition.serializer(),
            relay = relay,
            extraBufferCapacity = extraBufferCapacity,
            replay = 0,
        )

    /** Every transition with its surfaces: what the presence stream route filters on. */
    val transitions: SharedFlow<PresenceTransition> = fanout.deltas

    /**
     * The wire shape of every transition, for observers that don't deliver to a socket (tests). Never
     * feed a socket from this: it has dropped the surfaces each socket must filter on.
     */
    val deltas: Flow<PresenceDeltaDto> = transitions.map { it.toDto() }

    /** Live count of active subscribers — useful for connection metrics and for tests to await readiness. */
    val subscriptionCount: StateFlow<Int> = fanout.subscriptionCount

    suspend fun emit(transition: PresenceTransition) {
        fanout.emit(transition)
    }

    companion object {
        const val DEFAULT_BUFFER_CAPACITY: Int = 256
    }
}
