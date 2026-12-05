package com.pynapli.app.swipe

import com.pynapli.shared.network.PresenceStreamClient
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Live online dots on the Swipe deck (S2-7, the Grid's G3-A behaviour on Swipe): one presence socket
 * on the Swipe surface, watching [swipePresenceWindowIds] while the Swipe screen shows cards and the
 * app is visible, and closed otherwise.
 *
 * Its own socket rather than a share of the Grid's: each socket watches one surface, because the server
 * gates each surface separately (a Swipe-only member is live here and never on the Grid), and the
 * Grid's socket stays up with its window whatever tab is showing. This one is open only while Swipe
 * is on screen, so at most one extra socket, and only for the screen being looked at. Each (re)open
 * gets a snapshot of the window from the server, so dots missed while it was closed are put right.
 */
class SwipePresenceStreamCoordinator(
    private val client: PresenceStreamClient,
    private val swipeStateHolder: SwipeStateHolder,
    // Browser tab or app in the background: no socket (Android and iOS also cancel the realtime jobs).
    private val appVisible: Flow<Boolean> = flowOf(true),
) {
    suspend fun run() {
        val watched =
            swipeStateHolder.presenceWatchedUserIds
                .combine(appVisible) { ids, visible -> if (visible) ids else emptySet() }
                .distinctUntilChanged()
        watched
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
            .collectLatest { active ->
                if (!active) return@collectLatest
                client
                    .connect(watched.filter { it.isNotEmpty() }, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)
                    .collect { delta -> swipeStateHolder.applyPresenceDelta(delta) }
            }
    }
}

/** Cards watched from the top of the deck: the one on screen and the two under it (S2-7). */
internal const val SWIPE_PRESENCE_WINDOW_CARDS: Int = 3

/**
 * The Swipe deck's presence window: the top [depth] cards, each followed by its linked partner, in
 * deck order (at most six ids; the server caps a Swipe watch at twelve). As the deck advances the
 * window moves with it.
 */
internal fun swipePresenceWindowIds(
    cards: List<SwipeCardDto>,
    depth: Int = SWIPE_PRESENCE_WINDOW_CARDS,
): Set<String> {
    val ids = LinkedHashSet<String>()
    for (card in cards.take(depth.coerceAtLeast(0))) {
        ids += card.userId
        card.linkedPartner?.userId?.let { ids += it }
    }
    return ids
}

/**
 * [delta] applied to a deck: the owner's dot on their own card and the partner mini's dot wherever they
 * are the linked partner. Returns the same list instance when nothing changed.
 */
internal fun List<SwipeCardDto>.withPresence(delta: PresenceDeltaDto): List<SwipeCardDto> {
    var changed = false
    val updated =
        map { card ->
            var next = card
            if (card.userId == delta.userId && card.online != delta.online) {
                next = next.copy(online = delta.online)
            }
            val partner = card.linkedPartner
            if (partner != null && partner.userId == delta.userId && partner.online != delta.online) {
                next = next.copy(linkedPartner = partner.copy(online = delta.online))
            }
            if (next !== card) changed = true
            next
        }
    return if (changed) updated else this
}
