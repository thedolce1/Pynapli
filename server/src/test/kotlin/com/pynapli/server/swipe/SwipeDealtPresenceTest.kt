package com.pynapli.server.swipe

import com.pynapli.server.presence.PresenceRepository
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceState
import com.pynapli.server.presence.PresenceVisibility
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S2-7: a dealt card's dots (owner and partner mini, Swipe and Psync) follow the live stream's Swipe
 * rule, so a partner hidden while travelling or off Swipe never shows online at deal time either.
 */
class SwipeDealtPresenceTest {
    private val owner = UUID.randomUUID()
    private val partnerHidden = UUID.randomUUID()
    private val offline = UUID.randomUUID()

    private val presence = PresenceService(DealtCardPresence(setOf(owner, partnerHidden)))

    @Test
    fun onlyMembersTheSwipeGateAdmitsShowOnline() =
        runBlocking {
            val gate = PresenceVisibility { it != partnerHidden }
            assertEquals(setOf(owner), onlineSwipeUserIdsFor(presence, listOf(owner, partnerHidden, offline), gate))
        }

    @Test
    fun theGateIsAskedOnlyAboutMembersOnlineNow() =
        runBlocking {
            val asked = mutableListOf<UUID>()
            val gate =
                PresenceVisibility { id ->
                    asked += id
                    true
                }
            onlineSwipeUserIdsFor(presence, listOf(owner, offline), gate)
            assertEquals(listOf(owner), asked)
        }

    @Test
    fun aFailingGateShowsNobodyOnline() =
        runBlocking {
            val gate = PresenceVisibility { error("db down") }
            assertTrue(onlineSwipeUserIdsFor(presence, listOf(owner, partnerHidden), gate).isEmpty())
        }

    @Test
    fun withoutAGateThePlainRedisAnswerStands() =
        runBlocking {
            assertEquals(setOf(owner, partnerHidden), onlineSwipeUserIdsFor(presence, listOf(owner, partnerHidden, offline)))
            assertTrue(onlineSwipeUserIdsFor(null, listOf(owner)).isEmpty())
        }
}

private class DealtCardPresence(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
