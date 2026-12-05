package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.JsonStreamClient
import com.pynapli.shared.network.PresenceStreamClient
import com.pynapli.shared.network.PynapliJson
import com.pynapli.shared.network.StaticAccessTokenProvider
import com.pynapli.shared.network.StreamSession
import com.pynapli.shared.network.StreamSessionFactory
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * S2-7: live online dots on the Swipe deck. The window is the top card and the next two plus their
 * linked partners, watched only while Swipe is on screen; a delta flips the owner's dot and the partner
 * mini's dot in place; the coordinator opens a Swipe-surface socket only while there is something to
 * watch.
 */
class SwipePresenceTest {
    private fun card(
        id: String,
        partner: String? = null,
        online: Boolean = false,
        partnerOnline: Boolean = false,
    ) = SwipeCardDto(
        userId = id,
        displayName = id,
        rankToken = "rank-$id",
        online = online,
        linkedPartner = partner?.let { LinkedPartnerMiniDto(userId = it, online = partnerOnline) },
    )

    private val deck =
        listOf(
            card("a", partner = "a2"),
            card("b"),
            card("c", partner = "c2"),
            card("d", partner = "d2"),
            card("e"),
        )

    @Test
    fun theWindowIsTheTopThreeCardsAndTheirPartnersInDeckOrder() {
        assertEquals(listOf("a", "a2", "b", "c", "c2"), swipePresenceWindowIds(deck).toList())
        assertEquals(listOf("d", "d2", "e"), swipePresenceWindowIds(deck.drop(3)).toList())
        assertTrue(swipePresenceWindowIds(emptyList()).isEmpty())
        // At most six ids, well inside the server's Swipe cap.
        val couples = List(10) { card("u$it", partner = "p$it") }
        assertEquals(2 * SWIPE_PRESENCE_WINDOW_CARDS, swipePresenceWindowIds(couples).size)
    }

    @Test
    fun aDeltaFlipsTheOwnersDotAndThePartnerMinisDot() {
        val owner = deck.withPresence(PresenceDeltaDto(userId = "c", online = true, lastActiveAt = MINUTE))
        assertEquals(true, owner.first { it.userId == "c" }.online)
        assertEquals(false, owner.first { it.userId == "c" }.linkedPartner?.online)

        val partner = deck.withPresence(PresenceDeltaDto(userId = "a2", online = true, lastActiveAt = MINUTE))
        assertEquals(true, partner.first { it.userId == "a" }.linkedPartner?.online)
        assertEquals(false, partner.first { it.userId == "a" }.online)
        // Everything else on the deck is untouched, in the same order.
        assertEquals(deck.map { it.userId }, partner.map { it.userId })
        assertEquals(deck.drop(1), partner.drop(1))
    }

    @Test
    fun aDeltaForSomeoneNotOnTheDeckOrAlreadyInThatStateChangesNothing() {
        assertSame(deck, deck.withPresence(PresenceDeltaDto(userId = "stranger", online = true, lastActiveAt = MINUTE)))
        assertSame(deck, deck.withPresence(PresenceDeltaDto(userId = "b", online = false, lastActiveAt = MINUTE)))
    }

    @Test
    fun theHolderWatchesOnlyWhileOnScreenAndFollowsTheDeck() =
        runTest {
            val holder = SwipeStateHolder(DeckRepository(deck))
            holder.load()

            assertTrue(holder.presenceWatchedUserIds.first().isEmpty(), "nothing is watched off screen")
            holder.setOnScreen(true)
            assertEquals(setOf("a", "a2", "b", "c", "c2"), holder.presenceWatchedUserIds.first())

            // The deck advances: the window moves with it.
            holder.removeCardById("a")
            assertEquals(setOf("b", "c", "c2", "d", "d2"), holder.presenceWatchedUserIds.first())

            holder.setOnScreen(false)
            assertTrue(holder.presenceWatchedUserIds.first().isEmpty())
        }

    @Test
    fun theHolderAppliesDeltasToTheDeckState() =
        runTest {
            val holder = SwipeStateHolder(DeckRepository(deck))
            holder.load()

            holder.applyPresenceDelta(PresenceDeltaDto(userId = "b", online = true, lastActiveAt = MINUTE))
            holder.applyPresenceDelta(PresenceDeltaDto(userId = "c2", online = true, lastActiveAt = MINUTE))

            val cards = holder.state.value.cards
            assertEquals(true, cards.first { it.userId == "b" }.online)
            assertEquals(true, cards.first { it.userId == "c" }.linkedPartner?.online)
            assertEquals(deck.map { it.userId }, cards.map { it.userId })
        }

    @Test
    fun theCoordinatorOpensASwipeSocketOnlyWhileSwipeIsShowingAndAppliesItsDeltas() =
        runTest {
            val holder = SwipeStateHolder(DeckRepository(deck))
            holder.load()
            val appVisible = MutableStateFlow(true)
            val factory = RecordingSessionFactory()
            val client =
                PresenceStreamClient(
                    JsonStreamClient(
                        deserializer = PresenceDeltaDto.serializer(),
                        sessionFactory = factory,
                        tokenProvider = StaticAccessTokenProvider("token"),
                    ),
                )
            val job = backgroundScope.launch { SwipePresenceStreamCoordinator(client, holder, appVisible).run() }

            // Off screen: no socket at all.
            delay(50)
            assertTrue(factory.sessions.isEmpty())

            holder.setOnScreen(true)
            val session = withTimeout(5_000) { factory.awaitSession(0) }
            withTimeout(5_000) { while (session.sent.isEmpty()) delay(5) }
            val frame = PynapliJson.decodeFromString(PresenceStreamSubscribeDto.serializer(), session.sent.first())
            assertEquals(PresenceStreamSubscribeDto.SURFACE_SWIPE, frame.surface)
            assertEquals(setOf("a", "a2", "b", "c", "c2"), frame.userIds.toSet())

            session.incoming.send(PynapliJson.encodeToString(PresenceDeltaDto.serializer(), PresenceDeltaDto("a2", online = true, lastActiveAt = MINUTE)))
            withTimeout(5_000) {
                while (holder.state.value.cards
                        .first()
                        .linkedPartner
                        ?.online != true
                ) {
                    delay(5)
                }
            }

            // Leaving the Swipe tab closes the socket.
            holder.setOnScreen(false)
            withTimeout(5_000) { while (!session.closed) delay(5) }

            // Back on screen, but the app is in the background: still no socket.
            appVisible.value = false
            holder.setOnScreen(true)
            delay(50)
            assertEquals(1, factory.sessions.size)
            job.cancel()
        }

    private companion object {
        const val MINUTE = "2026-12-05T10:00:00Z"
    }
}

private class DeckRepository(
    private val cards: List<SwipeCardDto>,
) : SwipeRepository {
    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> = AppResult.Success(SwipeDeckUi(deckSessionId = "s1", cards = cards))

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> = AppResult.Success(null)

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}

private class RecordingPresenceSession : StreamSession {
    val sent = mutableListOf<String>()
    val incoming = Channel<String>(Channel.UNLIMITED)
    var closed = false

    override suspend fun send(text: String) {
        sent += text
    }

    override suspend fun receiveText(): String? = incoming.receiveCatching().getOrNull()

    override suspend fun close() {
        closed = true
        incoming.close()
    }
}

private class RecordingSessionFactory : StreamSessionFactory {
    val sessions = mutableListOf<RecordingPresenceSession>()

    override suspend fun connect(token: String): StreamSession = RecordingPresenceSession().also { sessions += it }

    suspend fun awaitSession(index: Int): RecordingPresenceSession {
        while (sessions.size <= index) delay(5)
        return sessions[index]
    }
}
