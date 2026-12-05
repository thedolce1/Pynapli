package com.pynapli.server.presence

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S2-7 review: a member who turns a surface off while online sends that surface's watchers an ordinary
 * "went offline" (flagged for the lost surface only), so their dot never stays stuck on "online".
 */
class PresenceEligibilityLossNotifierTest {
    private class Surfaces(
        var current: Set<PresenceSurface>,
    ) : PresenceSurfaceEligibility {
        override suspend fun surfacesOf(userId: UUID): Set<PresenceSurface> = current
    }

    private class OnlineSet(
        private val online: Set<UUID>,
    ) : PresenceRepository {
        override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

        override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
    }

    private suspend fun transitionsAfter(
        online: Boolean,
        before: Set<PresenceSurface>,
        after: Set<PresenceSurface>?,
    ): List<PresenceTransition> {
        val userId = UUID.randomUUID()
        val broadcaster = PresenceBroadcaster()
        val eligibility =
            if (after == null) {
                PresenceSurfaceEligibility { error("db down") }
            } else {
                Surfaces(before)
            }
        val received = mutableListOf<PresenceTransition>()
        coroutineScope {
            val job = broadcaster.transitions.onEach { received += it }.launchIn(this)
            withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
            val notifier =
                PresenceEligibilityLossNotifier(
                    eligibility = eligibility,
                    presenceService = PresenceService(OnlineSet(if (online) setOf(userId) else emptySet())),
                    broadcaster = broadcaster,
                    scope = this,
                    jitterMillis = { 0 },
                )
            val surfacesBefore = if (after == null) before else notifier.surfacesBefore(userId)
            if (eligibility is Surfaces && after != null) eligibility.current = after
            notifier.afterChange(userId, surfacesBefore)
            withTimeoutOrNull(1_000) { while (received.isEmpty()) delay(5) }
            delay(100)
            job.cancel()
        }
        return received
    }

    @Test
    fun turningTheGridOffWhileOnlineSendsOfflineToGridWatchersOnly() =
        runBlocking {
            val sent =
                transitionsAfter(
                    online = true,
                    before = setOf(PresenceSurface.GRID, PresenceSurface.SWIPE),
                    after = setOf(PresenceSurface.SWIPE),
                )
            assertEquals(1, sent.size)
            val transition = sent.single()
            assertEquals(false, transition.online)
            assertTrue(transition.grid, "Grid watchers must be told")
            assertEquals(false, transition.swipe, "Swipe watchers still see them live; nothing to correct there")
        }

    @Test
    fun nothingIsSentWhenNoSurfaceWasLostOrTheMemberIsOffline() =
        runBlocking {
            val both = setOf(PresenceSurface.GRID, PresenceSurface.SWIPE)
            assertEquals(emptyList(), transitionsAfter(online = true, before = both, after = both))
            assertEquals(emptyList(), transitionsAfter(online = false, before = both, after = emptySet()))
            assertEquals(emptyList(), transitionsAfter(online = true, before = emptySet(), after = emptySet()))
        }

    @Test
    fun aFailedReadAfterTheChangeCountsAsEverySurfaceLost() =
        runBlocking {
            val sent = transitionsAfter(online = true, before = setOf(PresenceSurface.SWIPE), after = null)
            assertEquals(1, sent.size)
            assertEquals(false, sent.single().online)
            assertTrue(sent.single().swipe)
        }
}
