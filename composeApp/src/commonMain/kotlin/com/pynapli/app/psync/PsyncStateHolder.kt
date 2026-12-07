package com.pynapli.app.psync

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.CurrentPsyncSessionDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.app.swipe.swipePresenceWindowIds
import com.pynapli.app.swipe.withPresence
import com.pynapli.shared.network.dto.PresenceDeltaDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Client-side seam over the Psync HTTP API (PS-5a). The state holder talks only to this; the
 * Ktor client never reaches a screen. Every call returns an [AppResult] so the state holder can
 * surface failures without throwing.
 */
interface PsyncRepository {
    suspend fun loadCurrentSession(): AppResult<CurrentPsyncSessionDto>

    /** One session by id, whatever its status (the "current" read only returns a live one). */
    suspend fun loadSession(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun createSession(
        deckSize: Int,
        filters: SwipeDeckRequestDto,
    ): AppResult<PsyncSessionDto>

    /**
     * Propose different filters, and a different deck size when [deckSize] is given. Resets both
     * approvals except the suggester's.
     */
    suspend fun suggestFilters(
        sessionId: String,
        filters: SwipeDeckRequestDto,
        deckSize: Int? = null,
    ): AppResult<PsyncSessionDto>

    suspend fun accept(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun deny(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun leave(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun start(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun loadDeck(sessionId: String): AppResult<PsyncDeckResponseDto>

    suspend fun submitAction(
        sessionId: String,
        cardToken: String,
        action: String,
    ): AppResult<PsyncActionResponseDto>

    suspend fun pause(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun resume(sessionId: String): AppResult<PsyncSessionDto>

    suspend fun complete(sessionId: String): AppResult<PsyncRecapDto>

    suspend fun loadRecap(sessionId: String): AppResult<PsyncRecapDto>

    suspend fun nudge(sessionId: String): AppResult<Unit>
}

class ApiPsyncRepository(
    private val apiClient: PynapliApiClient,
) : PsyncRepository {
    override suspend fun loadCurrentSession() = apiClient.getCurrentPsyncSession()

    override suspend fun loadSession(sessionId: String) = apiClient.getPsyncSession(sessionId)

    override suspend fun createSession(
        deckSize: Int,
        filters: SwipeDeckRequestDto,
    ) = apiClient.createPsyncSession(CreatePsyncSessionRequestDto(filters = filters, deckSize = deckSize))

    override suspend fun suggestFilters(
        sessionId: String,
        filters: SwipeDeckRequestDto,
        deckSize: Int?,
    ) = apiClient.suggestPsyncFilters(sessionId, SuggestPsyncFiltersRequestDto(filters, deckSize))

    override suspend fun accept(sessionId: String) = apiClient.acceptPsyncSession(sessionId)

    override suspend fun deny(sessionId: String) = apiClient.denyPsyncSession(sessionId)

    override suspend fun leave(sessionId: String) = apiClient.leavePsyncSession(sessionId)

    override suspend fun start(sessionId: String) = apiClient.startPsyncSession(sessionId)

    override suspend fun loadDeck(sessionId: String) = apiClient.getPsyncDeck(sessionId)

    override suspend fun submitAction(
        sessionId: String,
        cardToken: String,
        action: String,
    ) = apiClient.submitPsyncAction(sessionId, SubmitPsyncActionRequestDto(cardToken, action))

    override suspend fun pause(sessionId: String) = apiClient.pausePsyncSession(sessionId)

    override suspend fun resume(sessionId: String) = apiClient.resumePsyncSession(sessionId)

    override suspend fun complete(sessionId: String) = apiClient.completePsyncSession(sessionId)

    override suspend fun loadRecap(sessionId: String) = apiClient.getPsyncRecap(sessionId)

    override suspend fun nudge(sessionId: String): AppResult<Unit> =
        when (val result = apiClient.nudgePsyncSession(sessionId)) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> AppResult.Failure(result.error)
        }
}

/**
 * Drives the Psync flow client-side (PS-5a). Holds an immutable [PsyncUiState]; the screens
 * (PS-5b/PS-5c) render it and call these suspend actions. The server stays authoritative — every
 * mutation refetches/maps the server session, and the deck is (re)loaded whenever a session is
 * active so both partners see the same canonical state on reconnect.
 */
class PsyncStateHolder(
    private val repository: PsyncRepository,
    private val viewerUserId: String?,
) {
    private val _state = MutableStateFlow(PsyncUiState())
    val state: StateFlow<PsyncUiState> = _state.asStateFlow()

    /** The current session id, if a session is loaded. */
    private val currentSessionId: String? get() = _state.value.session?.id

    /** First load / pull-to-refresh: the viewer's current session (+ deck if it's live). */
    suspend fun refresh() {
        _state.update { it.copy(isLoading = true, errorMessage = null, errorCode = null) }
        when (val result = repository.loadCurrentSession()) {
            is AppResult.Success -> {
                val live = result.value.session
                val held = _state.value.session
                when {
                    // Looking at a finished session (a recap, or one opened from Activity): keep it
                    // until the viewer leaves it, even if another session is live by now.
                    held != null && held.phase in PsyncPhase.FINISHED -> Unit
                    live != null -> applySession(live)
                    // The server only reports a LIVE session as current. Ours stopped being live
                    // (finished, a partner left, it expired), so ask what became of it rather than
                    // dropping back to the start screen and losing the recap.
                    held != null && held.phase !in PsyncPhase.FINISHED -> followEndedSession(held.id)
                    else -> applySession(null)
                }
                _state.update { it.copy(isLoading = false, setupMaxDeckSize = result.value.maxDeckSize) }
                when (_state.value.session?.status) {
                    "active", "paused" -> loadDeck()
                    "completed" -> loadRecap()
                    else -> Unit
                }
            }
            is AppResult.Failure ->
                _state.update { it.copy(isLoading = false, errorMessage = result.error.message, errorCode = result.error.code) }
        }
    }

    /** Invite the linked partner to a session over [filters] with a deck of [deckSize]. */
    suspend fun createSession(
        deckSize: Int = DEFAULT_DECK_SIZE,
        filters: SwipeDeckRequestDto = SwipeDeckRequestDto(),
    ) = mutateSession { repository.createSession(deckSize, filters) }

    /**
     * Propose different filters (and, with [deckSize], a different deck size) before the deck starts;
     * the partner must approve them again.
     */
    suspend fun suggestFilters(
        filters: SwipeDeckRequestDto,
        deckSize: Int? = null,
    ) = onSession { sessionId -> mutateSession { repository.suggestFilters(sessionId, filters, deckSize) } }

    /**
     * P-4: the deck-empty screen's one-tap "Widen distance": suggest the next radius step within the
     * couple's plan reach, through the normal suggest flow (the partner agrees to it). Does nothing when
     * there is no wider step to offer (the screen offers the Store or nothing then).
     */
    suspend fun widenDistance() {
        val session = _state.value.session ?: return
        val offer = session.widenOffer as? PsyncWidenOffer.Widen ?: return
        suggestFilters(session.filters.copy(radiusMeters = offer.radiusMeters))
    }

    suspend fun accept() = onSession { mutateSession { repository.accept(it) } }

    suspend fun deny() = onSession { mutateSession { repository.deny(it) } }

    suspend fun leave() = onSession { mutateSession { repository.leave(it) } }

    suspend fun pause() = onSession { mutateSession { repository.pause(it) } }

    suspend fun resume() = onSession { mutateSession { repository.resume(it) } }

    /** Tap Start; once the session goes active, load the shared deck. */
    suspend fun start() =
        onSession { sessionId ->
            mutateSession { repository.start(sessionId) }
            if (_state.value.errorCode == LOCATION_CHANGED) {
                // The server sent the session back for both to review; show the new setup.
                refresh()
                _state.update { it.copy(errorMessage = LOCATION_CHANGED_MESSAGE, errorCode = LOCATION_CHANGED) }
            }
            if (_state.value.errorCode == DECK_EMPTY) {
                // P-2 M3: nobody matched. The server cleared both Start taps and marked the session, so
                // the refetched setup says so (for the partner too) and offers to change it.
                refresh()
            }
            refreshDeckIfActive()
        }

    /** Reload the shared deck for the active session. */
    suspend fun loadDeck() =
        onSession { sessionId ->
            when (val result = repository.loadDeck(sessionId)) {
                is AppResult.Success -> _state.update { it.copy(deck = result.value.cards.map { card -> card.toUi() }) }
                is AppResult.Failure -> _state.update { it.copy(errorMessage = result.error.message, errorCode = result.error.code) }
            }
        }

    /**
     * Record the viewer's private decision on a card; auto-completion loads the recap.
     *
     * Optimistic: the card leaves the stack at once so swiping never waits on the network, and
     * comes back if the server refuses the decision (no Pineapple Likes left, session ended).
     * Retrying is safe because the server keeps the first decision per card.
     */
    suspend fun submitAction(
        cardToken: String,
        action: String,
    ) = onSession { sessionId ->
        val previous =
            _state.value.deck
                .firstOrNull { it.cardToken == cardToken }
                ?.viewerAction
        // The viewer's own choice only (private — never the partner's).
        setViewerAction(cardToken, action)
        _state.update { it.copy(errorMessage = null, errorCode = null) }
        when (val result = repository.submitAction(sessionId, cardToken, action)) {
            is AppResult.Success -> {
                // P-3: this like was the second on the card. The partner hears it from the realtime delta.
                if (result.value.bothLiked) markBothLiked(cardToken, announce = !result.value.sessionCompleted)
                if (result.value.sessionCompleted) {
                    // That was the last decision of the deck: show the recap.
                    _state.update { current -> current.copy(session = current.session?.copy(status = "completed")) }
                    loadRecap()
                } else if (!result.value.recorded) {
                    // L3 (P-2): the server kept an earlier decision on this card (another device, a
                    // retried request) or wrote nothing. Show what it holds, never the optimistic guess.
                    loadDeck()
                }
            }
            is AppResult.Failure -> {
                setViewerAction(cardToken, previous)
                if (result.error.code in SESSION_GONE_CODES) {
                    // The session ended under us (partner left, link ended, deadline passed) and
                    // the realtime update was missed. Follow it to the recap instead of leaving a
                    // dead deck with an error on it.
                    refresh()
                } else {
                    _state.update { it.copy(errorMessage = result.error.message, errorCode = result.error.code) }
                }
            }
        }
    }

    /** P-3: mark a card both partners liked, and say so once ("You both liked Sam."). */
    private fun markBothLiked(
        cardToken: String,
        announce: Boolean,
    ) {
        val card = _state.value.deck.firstOrNull { it.cardToken == cardToken } ?: return
        if (card.bothLiked) return // already said (the delta's refetch got here first)
        _state.update { current ->
            current.copy(
                deck = current.deck.map { if (it.cardToken == cardToken) it.copy(bothLiked = true) else it },
                notice = if (announce) psyncBothLikedNotice(card.displayName) else current.notice,
            )
        }
    }

    /**
     * P-3: the partner's like just made a card "both liked". The delta says nothing about which card, so
     * refetch the deck and announce a card that has newly become both-liked. The server only ever sets it
     * for a card the viewer liked too, so this never reveals a partner's lone like or a pass.
     */
    private suspend fun revealBothLiked() =
        onSession { sessionId ->
            val known =
                _state.value.deck
                    .filter { it.bothLiked }
                    .map { it.userId }
                    .toSet()
            when (val result = repository.loadDeck(sessionId)) {
                is AppResult.Success -> {
                    val deck = result.value.cards.map { card -> card.toUi() }
                    val fresh = deck.firstOrNull { it.bothLiked && it.userId !in known }
                    _state.update { current ->
                        current.copy(deck = deck, notice = fresh?.let { psyncBothLikedNotice(it.displayName) } ?: current.notice)
                    }
                }
                // The session may have ended meanwhile: the canonical refetch follows it.
                is AppResult.Failure -> refresh()
            }
        }

    private fun setViewerAction(
        cardToken: String,
        action: String?,
    ) = _state.update { current ->
        current.copy(deck = current.deck.map { if (it.cardToken == cardToken) it.copy(viewerAction = action) else it })
    }

    suspend fun complete() =
        onSession { sessionId ->
            _state.update { it.copy(isMutating = true, errorMessage = null, errorCode = null) }
            when (val result = repository.complete(sessionId)) {
                is AppResult.Success ->
                    _state.update { it.copy(isMutating = false, recap = result.value.toUi()) }
                is AppResult.Failure ->
                    _state.update { it.copy(isMutating = false, errorMessage = result.error.message, errorCode = result.error.code) }
            }
            refresh()
        }

    suspend fun loadRecap() =
        onSession { sessionId ->
            when (val result = repository.loadRecap(sessionId)) {
                is AppResult.Success -> _state.update { it.copy(recap = result.value.toUi()) }
                is AppResult.Failure -> _state.update { it.copy(errorMessage = result.error.message, errorCode = result.error.code) }
            }
        }

    /** Nudge the partner. A cooldown rejection surfaces as a (non-fatal) error message. */
    suspend fun nudge() =
        onSession { sessionId ->
            when (val result = repository.nudge(sessionId)) {
                // Without this the button did nothing visible.
                is AppResult.Success -> _state.update { it.copy(notice = "Nudge sent.", errorMessage = null, errorCode = null) }
                is AppResult.Failure -> _state.update { it.copy(errorMessage = result.error.message, errorCode = result.error.code) }
            }
        }

    /**
     * A realtime delta arrived for [sessionId]. Deltas only say that something changed, never what
     * was swiped, so most just trigger a refetch of the canonical session.
     */
    suspend fun onRealtimeDelta(
        sessionId: String,
        type: String,
    ) {
        val partner = _state.value.session?.partnerDisplayName ?: "Your partner"
        when (type) {
            // A nudge changes nothing server-side; it only needs to be seen.
            DELTA_NUDGE -> _state.update { it.copy(notice = "$partner is ready when you are.") }
            DELTA_PARTNER_FINISHED -> {
                if (sessionId == currentSessionId) _state.update { it.copy(partnerFinished = true) }
                refresh()
            }
            DELTA_BOTH_LIKED -> if (sessionId == currentSessionId) revealBothLiked() else refresh()
            else -> refresh()
        }
    }

    /**
     * S2-7 on Psync (P-4 L4): who the presence socket should watch while the deck is live: the top card,
     * the next two and their linked partners, exactly the Swipe deck's window ([swipePresenceWindowIds]).
     * Empty otherwise, which closes the socket (PsyncPresenceStreamCoordinator).
     */
    val presenceWatchedUserIds: Flow<Set<String>> =
        state
            .map { current ->
                if (current.phase == PsyncPhase.ACTIVE) swipePresenceWindowIds(current.remainingCards.map { it.card }) else emptySet()
            }.distinctUntilChanged()

    /** A live presence change: the owner's dot on their card and a partner mini's dot wherever shown. */
    fun applyPresenceDelta(delta: PresenceDeltaDto) =
        _state.update { current ->
            val cards = current.deck.map { it.card }
            val updated = cards.withPresence(delta)
            if (updated === cards) {
                current
            } else {
                current.copy(deck = current.deck.mapIndexed { index, card -> card.copy(card = updated[index], online = updated[index].online) })
            }
        }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    fun clearError() = _state.update { it.copy(errorMessage = null, errorCode = null) }

    /**
     * Open one session by id (from an Activity card or a push): an invite, a live deck, or a
     * finished session's recap. A finished one stays on screen until the viewer leaves it.
     */
    suspend fun openSession(sessionId: String) {
        _state.update { it.copy(isLoading = true, errorMessage = null, errorCode = null) }
        when (val result = repository.loadSession(sessionId)) {
            is AppResult.Success -> {
                _state.update { it.copy(deck = emptyList(), recap = null, partnerFinished = false) }
                applySession(result.value)
                _state.update { it.copy(isLoading = false) }
                when (result.value.status) {
                    "active", "paused" -> loadDeck()
                    "completed" -> loadRecap()
                    else -> Unit
                }
            }
            is AppResult.Failure ->
                _state.update { it.copy(isLoading = false, errorMessage = result.error.message, errorCode = result.error.code) }
        }
    }

    /** Leave a finished session's recap for the setup screen, to start another session. */
    fun startAnother() {
        if (_state.value.phase in PsyncPhase.FINISHED) _state.value = PsyncUiState(setupMaxDeckSize = _state.value.setupMaxDeckSize)
    }

    /** Leave a finished session behind (recap or ended notice dismissed) so a new one can start. */
    fun dismissFinished() {
        if (_state.value.phase in PsyncPhase.FINISHED) _state.value = PsyncUiState(setupMaxDeckSize = _state.value.setupMaxDeckSize)
    }

    private suspend fun followEndedSession(sessionId: String) {
        when (val result = repository.loadSession(sessionId)) {
            is AppResult.Success -> applySession(result.value)
            // Can't tell what happened to it; fall back to the start screen.
            is AppResult.Failure -> applySession(null)
        }
    }

    private suspend fun mutateSession(call: suspend () -> AppResult<PsyncSessionDto>) {
        _state.update { it.copy(isMutating = true, errorMessage = null, errorCode = null) }
        when (val result = call()) {
            is AppResult.Success -> {
                applySession(result.value)
                _state.update { it.copy(isMutating = false) }
            }
            is AppResult.Failure ->
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message, errorCode = result.error.code) }
        }
    }

    private suspend fun onSession(block: suspend (String) -> Unit) {
        val sessionId = currentSessionId ?: return
        block(sessionId)
    }

    private suspend fun refreshDeckIfActive() {
        if (_state.value.session?.status == "active") loadDeck()
    }

    private fun applySession(session: PsyncSessionDto?) {
        _state.update { current ->
            if (session == null) {
                current.copy(session = null, deck = emptyList(), partnerFinished = false, notice = null)
            } else {
                val sameLiveSession = current.session?.id == session.id && session.status == "active"
                current.copy(
                    session = session.toUi(viewerUserId),
                    // "Partner finished" only means something for the deck it was said about.
                    partnerFinished = current.partnerFinished && sameLiveSession,
                )
            }
        }
    }

    private companion object {
        const val DEFAULT_DECK_SIZE = 25
        const val DELTA_NUDGE = "nudge"
        const val LOCATION_CHANGED = "PSYNC_LOCATION_CHANGED"
        const val DECK_EMPTY = "PSYNC_DECK_EMPTY"
        const val LOCATION_CHANGED_MESSAGE = "Where you're swiping changed since you both agreed. Take another look and agree again."
        const val DELTA_PARTNER_FINISHED = "partner_finished"
        const val DELTA_BOTH_LIKED = "both_liked"
        val SESSION_GONE_CODES = setOf("PSYNC_INVALID_STATE", "PSYNC_SESSION_NOT_FOUND")
    }
}
