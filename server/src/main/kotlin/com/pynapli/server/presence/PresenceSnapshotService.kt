package com.pynapli.server.presence

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.safety.BlockRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The current online state of the cards entering a viewer's presence window (GRID_IMPLEMENTATION_SPEC
 * "Client behavior", Grindr-style). The stream otherwise carries transitions only, so a card whose
 * owner came online or went offline before it entered the window would keep its old dot.
 *
 * Same rules as the transitions: "online" only for someone the stream would broadcast
 * ([PresenceVisibility]: Grid-eligible, not incognito, not hidden while travelling, not quarantined),
 * not blocked either way and not hiding from the viewer ("Hide from people you know"), and online in
 * Redis now. Every other asked-for id gets the very same "offline" frame, so the answer never tells a
 * viewer who blocked them, hides from them or went incognito apart from who simply is offline.
 * `lastActiveAt` is the answer time cut to the minute, never anyone's real last activity. Any failure
 * answers nothing (the card keeps what the Grid page said).
 */
class PresenceSnapshotService(
    private val presenceService: PresenceService,
    private val visibility: PresenceVisibility,
    private val blockRepository: BlockRepository,
    private val contactBlockVisibility: ContactBlockVisibility? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun snapshot(
        viewerId: UUID,
        userIds: Collection<UUID>,
    ): List<PresenceDeltaDto> {
        // Re-reading is harmless: the online key's lapse is jittered at its source
        // (RedisPresenceRepository, 0-60 s per refresh), so no reader, this one included, can time a
        // member going offline to the second (review 2026-12-01).
        val now = clock.instant()
        val asked = userIds.distinct().take(MAX_PRESENCE_SUBSCRIPTION)
        if (asked.isEmpty()) return emptyList()
        val online =
            try {
                val excluded =
                    blockRepository.listBlockedRelatedUserIds(viewerId) +
                        contactBlockVisibility?.hiddenFrom(viewerId).orEmpty()
                val candidates = asked.filterNot { it == viewerId || it in excluded }
                val broadcastable = if (candidates.isEmpty()) emptySet() else visibility.broadcastableAmong(candidates)
                val eligible = candidates.filter { it in broadcastable }
                if (eligible.isEmpty()) emptySet() else presenceService.onlineUserIds(eligible)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return emptyList()
            }
        val answeredMinute = now.truncatedTo(ChronoUnit.MINUTES).toString()
        return asked.map { userId ->
            PresenceDeltaDto(userId = userId.toString(), online = userId in online, lastActiveAt = answeredMinute)
        }
    }
}
