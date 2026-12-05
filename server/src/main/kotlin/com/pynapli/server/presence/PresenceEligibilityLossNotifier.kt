package com.pynapli.server.presence

import com.pynapli.shared.network.dto.PresenceDeltaDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * S2-7 review: a member who stops being showable on a surface while online (Grid or Swipe visibility
 * off, hidden while travelling) would otherwise keep a stale "online" dot on that surface's watchers:
 * their later "went offline" is gated out there. Around a discovery-settings write, [surfacesBefore]
 * reads the surfaces they could be shown on, and [afterChange] sends an ordinary "went offline" for each
 * surface they lost, only if they are online, after the offline scanner's random delay so it reads like
 * any other offline. Best effort and fire-and-forget: a failure never fails the settings write.
 *
 * Account deletion is hooked too ([liveSurfacesBeforeDeletion] / [afterDeletion], S2-7 second review).
 * Other ways to become ineligible (incognito, quarantine, a profile hidden, a trip starting) are not
 * hooked; their watchers correct on the next snapshot (SWIPE_IMPLEMENTATION_SPEC "Live presence").
 */
class PresenceEligibilityLossNotifier(
    private val eligibility: PresenceSurfaceEligibility,
    private val presenceService: PresenceService,
    private val broadcaster: PresenceBroadcaster,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val jitterMillis: () -> Long = {
        kotlin.random.Random.nextLong(0, PresenceOfflineScanner.MAX_OFFLINE_JITTER_MILLIS + 1)
    },
    /**
     * Whether [userId] hides from anyone ("Hide from people you know"). The deletion releases those
     * rules before its "went offline" goes out, so the stream's contact-block filter would no longer
     * hold it back from the very people they hid from (S2-7 third review). Such a member gets no
     * deletion "offline" at all. Null (tests) means nobody hides.
     */
    private val hidesFromAnyone: (suspend (UUID) -> Boolean)? = null,
) {
    /** The surfaces [userId] could be shown on before a change; empty when unknown (nothing follows). */
    suspend fun surfacesBefore(userId: UUID): Set<PresenceSurface> = presenceSurfacesFor(userId, eligibility::surfacesOf)

    /** After the change: "went offline" on every surface in [before] that [userId] lost, if online. */
    fun afterChange(
        userId: UUID,
        before: Set<PresenceSurface>,
    ) {
        if (before.isEmpty()) return
        scope.launch {
            runCatching {
                // Offline at the change: their watchers already had their "went offline".
                if (userId !in presenceService.onlineUserIds(listOf(userId))) return@launch
                delay(jitterMillis().coerceAtLeast(0))
                // A failed read counts as every surface lost: an extra "offline" is harmless, a stale
                // "online" on a surface that can no longer show them is not.
                val after = runCatching { eligibility.surfacesOf(userId) }.getOrDefault(emptySet())
                val lost = before - after
                if (lost.isEmpty()) return@launch
                emitOffline(userId, lost)
            }
        }
    }

    /**
     * Account deletion (S2-7 second review): the surfaces [userId] is live on now (online and showable),
     * read BEFORE the deletion. Afterwards both are gone at once: the deletion removes every surface and
     * the route ends presence right after it, so neither can be read then, and the scanner's later
     * "went offline" is gated out (no surface shows a deleted account). Empty when offline or unknown.
     */
    suspend fun liveSurfacesBeforeDeletion(userId: UUID): Set<PresenceSurface> {
        val sendable =
            try {
                userId in presenceService.onlineUserIds(listOf(userId)) &&
                    hidesFromAnyone?.invoke(userId) != true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Unknown (online or hiding): send nothing; a stale dot is safer than a leak.
                false
            }
        return if (sendable) surfacesBefore(userId) else emptySet()
    }

    /** After a deletion: "went offline" on every surface in [liveBefore], after the same random delay. */
    fun afterDeletion(
        userId: UUID,
        liveBefore: Set<PresenceSurface>,
    ) {
        if (liveBefore.isEmpty()) return
        scope.launch {
            runCatching {
                delay(jitterMillis().coerceAtLeast(0))
                emitOffline(userId, liveBefore)
            }
        }
    }

    private suspend fun emitOffline(
        userId: UUID,
        surfaces: Set<PresenceSurface>,
    ) {
        broadcaster.emit(
            PresenceTransition.of(
                PresenceDeltaDto(
                    userId = userId.toString(),
                    online = false,
                    lastActiveAt = clock.instant().truncatedTo(ChronoUnit.MINUTES).toString(),
                ),
                surfaces,
            ),
        )
    }
}
