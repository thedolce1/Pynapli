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
 * "Client behavior", Grindr-style; the Swipe deck's top cards since S2-7). The stream otherwise carries
 * transitions only, so a card whose owner came online or went offline before it entered the window
 * would keep its old dot.
 *
 * Same rules as the transitions: "online" only for someone the subscribed surface could show
 * ([PresenceVisibility] for that surface: Grid- or Swipe-eligible, not incognito, not hidden while
 * travelling, not quarantined), not blocked either way and not hiding from the viewer ("Hide from
 * people you know"), and online in Redis now. Every other asked-for id gets the very same "offline"
 * frame, so the answer never tells a viewer who blocked them, hides from them, went incognito or left
 * that surface apart from who simply is offline. `lastActiveAt` is the answer time cut to the minute,
 * never anyone's real last activity. Any failure answers nothing (the card keeps what its page said).
 *
 * [swipeVisibility] is the Swipe surface's gate; without it a Swipe snapshot answers nothing (fails
 * closed). Live transitions are gated at emission instead (PresenceTransition carries the surfaces).
 */
class PresenceSnapshotService(
    private val presenceService: PresenceService,
    private val visibility: PresenceVisibility,
    private val blockRepository: BlockRepository,
    private val contactBlockVisibility: ContactBlockVisibility? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val swipeVisibility: PresenceVisibility? = null,
) {
    private fun gateFor(surface: PresenceSurface): PresenceVisibility? =
        when (surface) {
            PresenceSurface.GRID -> visibility
            PresenceSurface.SWIPE -> swipeVisibility
        }

    suspend fun snapshot(
        viewerId: UUID,
        userIds: Collection<UUID>,
        surface: PresenceSurface = PresenceSurface.GRID,
        // S2-7 review: when set, only these ids may read "online" (a Swipe watch's dealt cards); every
        // other asked id gets the same "offline" frame as an ineligible member.
        liveIds: Set<UUID>? = null,
        // SEC-5 review (#1-#3, #8), the Grid: every asked id that is not both live (followable) and showable to
        // the viewer gets the same "unknown" frame instead of "offline", so a Browse-a-city tile or a far
        // favorite keeps the dot its HTTP page showed, and the frame never tells online from offline, far
        // from near, or blocked/incognito from merely out of reach.
        unknownOutsideLive: Boolean = false,
    ): List<PresenceDeltaDto> {
        // Re-reading is harmless: the online key's lapse is jittered at its source
        // (RedisPresenceRepository, 0-60 s per refresh), so no reader, this one included, can time a
        // member going offline to the second (review 2026-12-01).
        val now = clock.instant()
        val asked = userIds.distinct().take(MAX_PRESENCE_SUBSCRIPTION)
        if (asked.isEmpty()) return emptyList()
        val gate = gateFor(surface) ?: return emptyList()
        var showable: Set<UUID> = emptySet()
        val online =
            try {
                val excluded =
                    blockRepository.listBlockedRelatedUserIds(viewerId) +
                        contactBlockVisibility?.hiddenFrom(viewerId).orEmpty()
                val candidates = asked.filter { it != viewerId && it !in excluded && (liveIds == null || it in liveIds) }
                val broadcastable = if (candidates.isEmpty()) emptySet() else gate.broadcastableAmong(candidates)
                val eligible = candidates.filter { it in broadcastable }
                showable = eligible.toSet()
                if (eligible.isEmpty()) emptySet() else presenceService.onlineUserIds(eligible)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return emptyList()
            }
        val answeredMinute = now.truncatedTo(ChronoUnit.MINUTES).toString()
        return asked.map { userId ->
            if (unknownOutsideLive && userId !in showable) {
                PresenceDeltaDto(userId = userId.toString(), online = false, lastActiveAt = answeredMinute, known = false)
            } else {
                PresenceDeltaDto(userId = userId.toString(), online = userId in online, lastActiveAt = answeredMinute)
            }
        }
    }
}
