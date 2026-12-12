package com.pynapli.app.swipe

import com.pynapli.app.location.LOCATION_REQUIRED_CODE
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.core.result.runCatchingCancellable
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.PineappleLikeNote
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SwipeStateHolder(
    private val repository: SwipeRepository,
    private val actionIdFactory: () -> String = ::newSwipeActionId,
    private val queueStore: SwipeActionQueueStore = NoOpSwipeActionQueueStore,
    /**
     * Where a new match goes: the app-wide match moment (MatchCelebrationStateHolder). Without one
     * the match stays in [SwipeUiState.pendingMatch] for the Swipe screen to show itself.
     */
    private val onMatch: ((MatchDto) -> Unit)? = null,
    // G3-C "Browse a city": the live browse token (TravelLocationStateHolder), sent on deck requests
    // and kept on each queued action; and what to do when the server says it expired.
    private val browseToken: () -> String? = { null },
    private val onBrowseTokenRejected: () -> Unit = {},
    // S2-2: the browsed city's name, for "Liking people in Lisbon needs Select" (null when unknown).
    private val browsePlaceLabel: () -> String? = { null },
    // Wall clock (survives device sleep, unlike a monotonic mark) for the deck's age (S2-1).
    private val nowMillis: () -> Long = ::swipeNowMillis,
    // S2-6b: the solo deck's filters across cold starts, bound to the signed-in account.
    private val filterStore: SwipeFilterStore = NoOpSwipeFilterStore,
    // LOC-1: the deck answered LOCATION_REQUIRED (the server holds no location for this account), so
    // the silent heal runs from Swipe as it does from the Grid (GridStateHolder.markServerLocationMissing).
    private val onLocationRequired: () -> Unit = {},
) {
    // Bumped by every deal and by sign-out: an answer to an older one is dropped, so a refusal from
    // before a location landed (or from the previous account) never overwrites the newer deck.
    private var loadGeneration = 0

    private val _state = MutableStateFlow(SwipeUiState())
    val state: StateFlow<SwipeUiState> = _state.asStateFlow()
    private val pendingActions = mutableListOf<QueuedSwipeAction>()
    private var isFlushingActions = false
    private var restoredQueueOwnerUserId: String? = null

    // When the deck on screen was dealt (null before the first deal). A card's token is only good with
    // the deck session it was dealt in, so each card remembers its own (a rewound card comes with a new
    // session while the rest of the deck keeps the old one).
    private var deckDealtAtMillis: Long? = null
    private val cardDeckSessionIds = mutableMapOf<String, String>()
    private var isRedealing = false

    // S2-6a: a held like's server check is under way (one at a time).
    private var likeCheckInFlight = false

    // A dropped-swipe notice to show again after the next deal (an ended city browse reloads the deck).
    private var noticeAfterReload: String? = null

    private val _deckStale = MutableStateFlow(false)

    /**
     * True when the deck describes a place the viewer has left (Travel switched on or off, from the
     * Grid or from here). The Swipe screen reloads when it sees it; any [load] clears it.
     */
    val deckStale: StateFlow<Boolean> = _deckStale.asStateFlow()

    fun markStale() {
        _deckStale.value = true
    }

    // The last plan tier seen (S2-2), so only a real change re-deals.
    private var observedPlanTier: String? = null

    /**
     * S2-2: the deck's `beyondReach` locks and its reach line belong to the plan it was dealt for. When
     * the plan changes (a Select purchase from the reach upsell, a lapse), mark the deck stale so the
     * Swipe screen deals a fresh one. The first tier seen only records it.
     */
    fun onPlanTierObserved(tier: String?) {
        if (tier == null) return
        val previous = observedPlanTier
        observedPlanTier = tier
        if (previous != null && previous != tier) markStale()
    }

    suspend fun load(ownerUserId: String? = restoredQueueOwnerUserId) {
        // First, before any suspension, so a screen effect racing this load sees it already handled.
        _deckStale.value = false
        val effectiveOwnerUserId = ownerUserId.normalizedOwnerUserId() ?: restoredQueueOwnerUserId
        restorePendingActions(effectiveOwnerUserId)
        restoreFiltersOnce()
        val current = _state.value
        val swipeFilters = current.swipeFilters
        _state.update {
            it.copy(
                isLoading = true,
                isPaging = false,
                nextCursor = null,
                errorCode = null,
                errorMessage = null,
                everyoneWouldShowMore = false,
            )
        }
        val token = browseToken()
        val generation = ++loadGeneration
        val deckResult = repository.loadDeck(swipeFilters.toSwipeDeckRequest().copy(browseToken = token))
        // Superseded (a newer deal, a sign-out) while on the wire: the newer one answers.
        if (generation != loadGeneration) return
        when (val result = deckResult) {
            is AppResult.Success -> {
                deckDealtAtMillis = nowMillis()
                cardDeckSessionIds.clear()
                rememberDeckSession(result.value.cards, result.value.deckSessionId)
                _state.update {
                    it.copy(
                        deckSessionId = result.value.deckSessionId,
                        cards = result.value.cards.filterNotPending(),
                        nextCursor = result.value.nextCursor,
                        paywallMessage = null,
                        isLoading = false,
                        contactReachMeters = result.value.contactReachMeters,
                        everyoneWouldShowMore = result.value.everyoneWouldShowMore && !swipeFilters.showEveryone,
                        // A fresh deck: a refusal on an earlier deck no longer holds back a like.
                        reachRefusedUserIds = emptySet(),
                        browsing = token != null,
                        browsePlaceLabel = if (token != null) browsePlaceLabel() else null,
                        // S2-6a: the like allowance this deck was dealt with (null: unlimited).
                        likesRemaining = result.value.likesRemaining,
                    )
                }
                noticeAfterReload?.let { notice ->
                    noticeAfterReload = null
                    _state.update { if (it.errorCode == null) it.copy(errorCode = SWIPE_ACTIONS_DROPPED, errorMessage = notice) else it }
                }
            }
            is AppResult.Failure -> {
                if (result.error.code == INVALID_BROWSE_TOKEN) {
                    // The browse ended server-side: back to nearby, whose reload replaces this answer.
                    _state.update { it.copy(isLoading = false) }
                    onBrowseTokenRejected()
                    return
                }
                // Every filter is free (founder decision 2, 2026-11-26). The one filter gate left is
                // age verification for lifestyle tags: take out only those and ask again, once (the
                // re-ask carries none, so it cannot be refused for them).
                if (result.error.code == LOCATION_REQUIRED_CODE) onLocationRequired()
                val ageGated = result.error.code == AGE_VERIFICATION_REQUIRED && swipeFilters.lifestyleTags.isNotEmpty()
                _state.update {
                    it.copy(
                        isLoading = false,
                        nextCursor = null,
                        swipeFilters = if (ageGated) swipeFilters.copy(lifestyleTags = emptySet()) else it.swipeFilters,
                        errorCode = result.error.code,
                        errorMessage = result.error.message,
                    )
                }
                if (ageGated) {
                    // Remembered without them, so a cold start does not ask (and get refused) again.
                    persistFilters(_state.value.swipeFilters)
                    load(ownerUserId)
                    // Say why the lifestyle tags went, as the inline notice over the deck, unless the re-ask failed
                    // for another reason or came back empty (an error there would replace the empty deck).
                    _state.update {
                        if (it.errorCode == null && it.cards.isNotEmpty()) {
                            it.copy(errorCode = AGE_VERIFICATION_REQUIRED, errorMessage = LIFESTYLE_AGE_GATE_MESSAGE)
                        } else {
                            it
                        }
                    }
                    return
                }
            }
        }
        if (pendingActions.isNotEmpty()) {
            flushPendingActions()
        }
    }

    suspend fun loadMoreIfNeeded() {
        val current = _state.value
        if (current.isPaging || current.isLoading) return
        val cursor = current.nextCursor ?: return
        if (current.cards.size >= LOAD_MORE_THRESHOLD) return
        _state.update { it.copy(isPaging = true) }
        when (val result = repository.loadDeck(current.swipeFilters.toSwipeDeckRequest(cursor = cursor).copy(browseToken = browseToken()))) {
            is AppResult.Success -> {
                rememberDeckSession(result.value.cards, result.value.deckSessionId ?: current.deckSessionId)
                _state.update { state ->
                    val existingIds = state.cards.mapTo(mutableSetOf()) { it.userId }
                    val pendingIds = pendingActions.mapTo(mutableSetOf()) { it.card.userId }
                    val appended =
                        result.value.cards.filter { card ->
                            card.userId !in existingIds && card.userId !in pendingIds
                        }
                    state.copy(
                        cards = state.cards + appended,
                        deckSessionId = result.value.deckSessionId ?: state.deckSessionId,
                        nextCursor = result.value.nextCursor,
                        isPaging = false,
                        contactReachMeters = result.value.contactReachMeters ?: state.contactReachMeters,
                        // S2-6a: every page says what is left, so a window the server has reset unlocks here.
                        likesRemaining = result.value.likesRemaining,
                    )
                }
            }
            is AppResult.Failure -> {
                // Stale deck recovery (S2-1): the deck session (30 minutes) ended under the cursor.
                // Deal a fresh deck instead of stranding the user; queued swipes are kept and replayed.
                if (result.error.code in STALE_DECK_CODES) {
                    _state.update { it.copy(isPaging = false) }
                    load()
                    return
                }
                _state.update {
                    it.copy(
                        isPaging = false,
                        errorCode = result.error.code,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    /**
     * Stale deck recovery (S2-1): on return to the app, a deck dealt [DECK_REFRESH_AFTER_MILLIS] or
     * more ago is marked stale, so the Swipe screen deals a fresh one (when it is on screen; entering
     * the screen deals one anyway). Queued swipes are kept: their card tokens stay acceptable to the
     * server for 24 hours. Never touches the network itself.
     */
    fun markStaleIfDeckExpired() {
        val dealtAt = deckDealtAtMillis ?: return
        if (nowMillis() - dealtAt >= DECK_REFRESH_AFTER_MILLIS) markStale()
    }

    /** A queued card back on the deck swipes again with the session it was dealt in (S2-1). */
    private fun restoreCardSession(queued: QueuedSwipeAction) {
        val sessionId = queued.deckSessionId?.takeIf { it.isNotBlank() } ?: return
        cardDeckSessionIds[queued.card.userId] = sessionId
    }

    private fun rememberDeckSession(
        cards: List<SwipeCardDto>,
        deckSessionId: String?,
        replace: Boolean = false,
    ) {
        val sessionId = deckSessionId?.takeIf { it.isNotBlank() } ?: return
        for (card in cards) {
            if (replace || card.userId !in cardDeckSessionIds) cardDeckSessionIds[card.userId] = sessionId
        }
    }

    /**
     * A quick chip (S2-6b): a toggle on the member's own filters (SwipeFilterPresets.kt `chipTap`).
     * Returns [SwipeChipTap.OpenAgeFilter] when "Age" has no range to clear, so the screen opens the
     * filter sheet on its Age section; nothing changes here then.
     */
    suspend fun selectFilter(type: SwipeFilterType): SwipeChipTap {
        restoreFiltersOnce()
        val tap = _state.value.swipeFilters.chipTap(type)
        when (tap) {
            is SwipeChipTap.Apply -> applyFilters(tap.filters)
            SwipeChipTap.OpenAgeFilter, SwipeChipTap.NoChange -> _state.update { it.copy(paywallMessage = null) }
        }
        return tap
    }

    /**
     * S2-4a "Matches you / Everyone": switches the deck mode, keeping every other filter, and deals a
     * fresh deck. The empty state's "Show everyone" calls this with true.
     */
    suspend fun setShowEveryone(showEveryone: Boolean) {
        val current = _state.value.swipeFilters
        if (current.showEveryone == showEveryone) return
        val updated = current.copy(showEveryone = showEveryone)
        _state.update {
            it.copy(
                swipeFilters = updated,
                paywallMessage = null,
                errorCode = null,
                errorMessage = null,
            )
        }
        persistFilters(updated)
        load()
    }

    /**
     * The filter sheet's "Clear all": every filter back to its default, but "Matches you / Everyone" is a
     * deck mode, not a filter, so it stays as it was (S2-4a review).
     */
    suspend fun clearFilters() {
        applyFilters(SwipeFilters.defaults.copy(showEveryone = _state.value.swipeFilters.showEveryone))
    }

    /**
     * Replace the entire swipe filter state in one shot. Used by the filter sheet
     * (Phase C2+) when the user applies a customized filter set. Triggers a fresh
     * deck load per FILTERS_SPEC L401 ("client should request a new deck session
     * for changes").
     */
    suspend fun applyFilters(filters: SwipeFilters) {
        // A choice made before the stored filters came back wins over them.
        filtersRestored = true
        _state.update {
            it.copy(
                swipeFilters = filters,
                paywallMessage = null,
                errorCode = null,
                errorMessage = null,
            )
        }
        persistFilters(filters)
        load()
    }

    // S2-6b filter persistence, the Grid's mechanics (GridStateHolder.restoreFiltersOnce).
    private var filtersRestored = false
    private var persistedFilters: SwipeFilters? = null

    /** Bumped by [clearFiltersForSignOut]: a read or write begun before it belongs to the old account. */
    private var filterAccountEpoch = 0

    /** Serialises store reads, writes and the sign-out clear, so a clear always lands last. */
    private val filterStoreLock = Mutex()

    /** Cold start: the member's last filters come back before the first deck query asks with them. */
    private suspend fun restoreFiltersOnce() {
        if (filtersRestored) return
        filtersRestored = true
        val epoch = filterAccountEpoch
        val saved = filterStoreLock.withLock { runCatchingCancellable { filterStore.load() }.getOrNull() } ?: return
        if (epoch != filterAccountEpoch) return
        persistedFilters = saved
        // Only into untouched filters: a choice made meanwhile wins over the stored one.
        _state.update { if (it.swipeFilters == SwipeFilters.defaults) it.copy(swipeFilters = saved) else it }
    }

    private suspend fun persistFilters(filters: SwipeFilters) {
        val epoch = filterAccountEpoch
        if (filters == persistedFilters) return
        persistedFilters = filters
        filterStoreLock.withLock {
            // Signed out while waiting: never write the previous account's choices back.
            if (epoch == filterAccountEpoch) runCatchingCancellable { filterStore.save(filters) }
        }
    }

    /**
     * Signed out (or the session died): forget this account's Swipe filters, in memory and on the
     * device, so the next account starts from its own. The deck and the swipe queue are not touched
     * here (the queue is owner-keyed already).
     */
    suspend fun clearFiltersForSignOut() {
        filterAccountEpoch += 1
        // A deal still on the wire belongs to the account that signed out.
        loadGeneration += 1
        filtersRestored = false
        persistedFilters = null
        _state.update { it.copy(swipeFilters = SwipeFilters.defaults, everyoneWouldShowMore = false) }
        filterStoreLock.withLock { runCatchingCancellable { filterStore.clear() } }
    }

    suspend fun like() = act(SwipeAction.LIKE)

    suspend fun pass() = act(SwipeAction.PASS)

    /** A Pineapple Like, with an optional note (blank sends none). One Pineapple Like is spent either way. */
    suspend fun submitPineappleLike(
        card: SwipeCardDto,
        noteText: String?,
    ) {
        val note = PineappleLikeNote.normalize(noteText)
        if (note != null && note.length > PineappleLikeNote.MAX_LENGTH) {
            _state.update { it.copy(errorMessage = PINEAPPLE_NOTE_TOO_LONG_MESSAGE) }
            return
        }
        _state.update { it.copy(noteRefusedCard = null) }
        submitAction(card = card, action = SwipeAction.PINEAPPLE_LIKE, noteText = note)
    }

    /** The recipient doesn't accept notes: send the same Pineapple Like without one. */
    suspend fun sendPineappleLikeWithoutNote() {
        val card = _state.value.noteRefusedCard ?: return
        submitPineappleLike(card, noteText = null)
    }

    fun dismissNoteRefusal() {
        _state.update { it.copy(noteRefusedCard = null) }
    }

    /**
     * S2-2 reach honesty, founder decision 2026-12-02 ("try it, match if mutual"): a Like or Pineapple
     * Like on a card the server marked `beyondReach` IS sent; the mark is only the "needs Select" hint
     * (it ignores the paid "they liked me" ties, so the server may still record the like and match).
     * Only once the server refused a like on this card in this deck ([SwipeUiState.reachRefusedUserIds])
     * is the next like on it stopped without a request: the card stays on top, the Select upsell says
     * why ("Liking people this far away needs Select" at home, "Liking people in Lisbon needs Select" in
     * a browse), and Pass stays free. Returns true when the like was stopped, so the screen opens the
     * Select plans.
     */
    fun stopLikeAfterReachRefusal(
        card: SwipeCardDto,
        action: String,
    ): Boolean {
        if (action == SwipeAction.PASS || card.userId !in _state.value.reachRefusedUserIds) return false
        _state.update {
            it.copy(
                paywallMessage = swipeReachUpsellMessage(browsing = it.browsing, placeLabel = it.browsePlaceLabel),
                errorCode = DESTINATION_SELECT_REQUIRED,
                errorMessage = null,
            )
        }
        return true
    }

    suspend fun submitAction(
        card: SwipeCardDto,
        action: String,
        noteText: String? = null,
    ) {
        // S2-2: a card the server already refused for reach in this deck upsells instead (no request),
        // so the same card never hammers the server.
        if (stopLikeAfterReachRefusal(card, action)) return
        // S2-6a: no like left as last known: the card stays and the "out of likes" sheet opens; the like
        // goes to the server only as an unqueued check (never into the offline queue).
        if (holdLikeWhenOutOfLikes(card, action)) return
        if (pendingActions.size >= MAX_PENDING_ACTIONS) {
            _state.update {
                it.copy(
                    errorCode = "SWIPE_ACTION_QUEUE_FULL",
                    errorMessage = "Reconnect to sync pending swipes before swiping more.",
                )
            }
            return
        }

        // The session this card was dealt in (a rewound card has its own); the deck's otherwise.
        val deckSessionId = cardDeckSessionIds[card.userId] ?: _state.value.deckSessionId
        if (_state.value.topCard?.userId != card.userId) return
        val queuedAction =
            QueuedSwipeAction(
                actionId = actionIdFactory(),
                deckSessionId = deckSessionId,
                card = card,
                action = action,
                noteText = noteText,
                browseToken = browseToken(),
            )
        pendingActions += queuedAction
        persistPendingActions()
        _state.update { current ->
            current.copy(
                cards = current.cards.drop(1),
                pendingActionCount = pendingActions.size,
                paywallMessage = null,
                errorCode = null,
                errorMessage = null,
            )
        }
        flushPendingActions()
    }

    suspend fun retryPendingActions() {
        flushPendingActions()
    }

    suspend fun rewind() {
        val pendingAction =
            if (pendingActions.isNotEmpty()) {
                pendingActions.removeAt(pendingActions.lastIndex)
            } else {
                null
            }
        if (pendingAction != null) {
            persistPendingActions()
            restoreCardSession(pendingAction)
            _state.update { current ->
                current.copy(
                    cards = current.cards.withRestoredTopCard(pendingAction.card),
                    pendingActionCount = pendingActions.size,
                    isSubmitting = pendingActions.isNotEmpty(),
                    paywallMessage = null,
                    errorCode = null,
                    errorMessage = null,
                )
            }
            return
        }

        _state.update {
            it.copy(
                isRewinding = true,
                paywallMessage = null,
                errorCode = null,
                errorMessage = null,
            )
        }
        when (val result = repository.rewind()) {
            is AppResult.Success ->
                _state.update { current ->
                    val rewind = result.value
                    if (rewind == null) {
                        current.copy(
                            isRewinding = false,
                            errorCode = null,
                            // S2-1: only the last swipe, within 24 hours, can come back.
                            errorMessage = NOTHING_TO_REWIND_MESSAGE,
                        )
                    } else {
                        rememberDeckSession(listOf(rewind.card), rewind.deckSessionId, replace = true)
                        // RT-4 (R7), SEC-4 (#20): a rewound Pineapple Like comes back as a card, but its unit
                        // stays spent (it was delivered when recorded, with or without a note).
                        // Said once, as the deck's inline notice (cleared by the next action); never when
                        // anything refills, never a count.
                        val notRefunded = rewind.pineappleRefunded == false
                        current.copy(
                            deckSessionId = rewind.deckSessionId.takeIf { it.isNotBlank() } ?: current.deckSessionId,
                            cards = current.cards.withRestoredTopCard(rewind.card),
                            isRewinding = false,
                            paywallMessage = null,
                            errorCode = PINEAPPLE_NOTE_NOT_REFUNDED.takeIf { notRefunded },
                            errorMessage = PINEAPPLE_NOTE_NOT_REFUNDED_MESSAGE.takeIf { notRefunded },
                        )
                    }
                }
            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        isRewinding = false,
                        paywallMessage =
                            if (result.error.code == "ENTITLEMENT_REQUIRED") {
                                "Rewind is included with Social or Select."
                            } else {
                                it.paywallMessage
                            },
                        errorCode = result.error.code,
                        errorMessage =
                            if (result.error.code == "ENTITLEMENT_REQUIRED") {
                                null
                            } else {
                                result.error.message
                            },
                    )
                }
        }
    }

    private suspend fun flushQueue(): DroppedSwipeActions? {
        if (isFlushingActions) return null
        isFlushingActions = true
        _state.update { it.copy(isSubmitting = pendingActions.isNotEmpty()) }
        val dropped = DroppedSwipeActions()
        try {
            while (pendingActions.isNotEmpty()) {
                val queued = pendingActions.first()
                when (val result = repository.submitActionOutcome(queued)) {
                    is AppResult.Success -> {
                        pendingActions.removeAt(0)
                        persistPendingActions()
                        noteLikeAllowance(result.value)
                        // The swipe response carries ids only; the card the person just swiped has the rest.
                        val match = result.value.match?.withCardDetails(queued.card)
                        val handOff = onMatch
                        if (match != null && handOff != null) handOff(match)
                        _state.update { current ->
                            current.copy(
                                isSubmitting = pendingActions.isNotEmpty(),
                                pendingActionCount = pendingActions.size,
                                errorCode = null,
                                errorMessage = null,
                                pendingMatch = match.takeIf { handOff == null } ?: current.pendingMatch,
                            )
                        }
                    }
                    is AppResult.Failure -> {
                        val code = result.error.code
                        // S2-6a: out of likes. Never retried: every queued plain like comes back to the deck
                        // and the sheet opens; queued passes and Pineapple Likes keep going.
                        if (code == OUT_OF_LIKES && queued.action == SwipeAction.LIKE) {
                            restoreLikesRefusedForCap()
                            continue
                        }
                        // S2-2: a like refused for reach. DESTINATION_SELECT_REQUIRED, or RATE_LIMITED on a
                        // card marked beyond reach (the server's far-attempt cap; the general swipe cap
                        // answers the same code, so this is a best guess on such a card). Either way the
                        // card comes back and the Select upsell explains, instead of a retry loop.
                        val reachRefused =
                            queued.action != SwipeAction.PASS &&
                                (code == DESTINATION_SELECT_REQUIRED || (code == RATE_LIMITED && queued.card.beyondReach))
                        if (result.error.recoverable && !reachRefused) {
                            _state.update {
                                it.copy(
                                    isSubmitting = false,
                                    pendingActionCount = pendingActions.size,
                                    errorCode = result.error.code,
                                    errorMessage = SWIPE_RETRY_NOTICE,
                                )
                            }
                            return dropped
                        }
                        // Stale deck recovery (S2-1): a swipe the server can no longer accept (its card
                        // token is past the 24-hour window, or the person can't be swiped on any more)
                        // is dropped for good. Its card is not put back (its token is dead); the rest of
                        // the queue keeps going, and the user is told honestly afterwards.
                        // S2-1: another device already swiped this card: the swipe is saved. Drop the
                        // copy quietly (no error, no re-deal) and keep going.
                        if (code == SWIPE_CARD_ALREADY_USED) {
                            pendingActions.removeAt(0)
                            persistPendingActions()
                            _state.update { it.copy(pendingActionCount = pendingActions.size).withoutStaleRetryNotice() }
                            continue
                        }
                        if (code in STALE_DECK_CODES || code == INVALID_SWIPE_TARGET || code == INVALID_BROWSE_TOKEN) {
                            pendingActions.removeAt(0)
                            persistPendingActions()
                            when (code) {
                                INVALID_SWIPE_TARGET -> dropped.unavailable += 1
                                INVALID_BROWSE_TOKEN -> dropped.browseEnded += 1
                                else -> dropped.stale += 1
                            }
                            // The server answered, so an earlier "we will retry" notice no longer holds and
                            // must not mask the honest drop message below.
                            _state.update { it.copy(pendingActionCount = pendingActions.size).withoutStaleRetryNotice() }
                            continue
                        }
                        pendingActions.removeAt(0)
                        persistPendingActions()
                        // The card goes back with the deck session it was dealt in: a re-deal since may
                        // have mapped this person to the new session, which their old token can't use.
                        restoreCardSession(queued)
                        // S2-2: a like refused for reach comes back marked (also a card dealt before the
                        // flag) and remembered for this deck, so the next like on it upsells without asking
                        // the server again.
                        val returningCard = if (reachRefused) queued.card.copy(beyondReach = true) else queued.card
                        _state.update {
                            it.copy(
                                cards =
                                    if (it.cards.any { cardInDeck -> cardInDeck.userId == queued.card.userId }) {
                                        it.cards.map { cardInDeck ->
                                            if (reachRefused && cardInDeck.userId == returningCard.userId) returningCard else cardInDeck
                                        }
                                    } else {
                                        listOf(returningCard) + it.cards
                                    },
                                isSubmitting = false,
                                pendingActionCount = pendingActions.size,
                                paywallMessage =
                                    if (reachRefused) {
                                        swipeReachUpsellMessage(browsing = queued.browseToken != null, placeLabel = it.browsePlaceLabel)
                                    } else {
                                        queued.paywallMessageFor(code, browsePlaceLabel = it.browsePlaceLabel) ?: it.paywallMessage
                                    },
                                noteRefusedCard = queued.card.takeIf { code == PINEAPPLE_NOTE_NOT_ACCEPTED },
                                reachRefusedUserIds = if (reachRefused) it.reachRefusedUserIds + queued.card.userId else it.reachRefusedUserIds,
                                // The upsell row sells Select for either reach refusal.
                                errorCode = if (reachRefused) DESTINATION_SELECT_REQUIRED else code,
                                // The note-refused prompt and the Select upsell explain themselves; no inline
                                // error on top of them.
                                errorMessage = result.error.message.takeUnless { code == PINEAPPLE_NOTE_NOT_ACCEPTED || reachRefused },
                            )
                        }
                        return dropped
                    }
                }
            }
        } finally {
            isFlushingActions = false
            if (pendingActions.isEmpty()) {
                _state.update { it.copy(isSubmitting = false, pendingActionCount = 0) }
            }
        }
        return dropped
    }

    private suspend fun flushPendingActions() {
        val dropped = flushQueue() ?: return
        if (dropped.isEmpty()) return
        // Honest copy for what was lost (S2-1); a later failure in the same flush keeps its own message.
        dropped.message()?.let { message ->
            _state.update { current ->
                if (current.errorCode != null && current.errorCode != SWIPE_ACTIONS_DROPPED) {
                    current
                } else {
                    current.copy(errorCode = SWIPE_ACTIONS_DROPPED, errorMessage = message)
                }
            }
        }
        if (dropped.browseEnded > 0) {
            // The browse ended server-side: back to nearby, whose reload replaces the deck. That reload
            // clears the notice, so it is shown again once the nearby deck is dealt.
            noticeAfterReload = _state.value.errorMessage.takeIf { _state.value.errorCode == SWIPE_ACTIONS_DROPPED }
            onBrowseTokenRejected()
            return
        }
        // Dead card tokens mean the deck on screen is dead too: deal a fresh one, once (a re-deal's own
        // flush can only drop more of the finite queue, never loop).
        if (dropped.stale > 0 && !isRedealing) {
            isRedealing = true
            try {
                val notice = _state.value.errorMessage.takeIf { _state.value.errorCode == SWIPE_ACTIONS_DROPPED }
                load()
                if (notice != null && _state.value.errorCode == null) {
                    _state.update { it.copy(errorCode = SWIPE_ACTIONS_DROPPED, errorMessage = notice) }
                }
            } finally {
                isRedealing = false
            }
        }
    }

    /**
     * S2-6a: a plain like while the server last said 0 likes are left. The card stays on top (no
     * fly-out-and-back) and the "out of likes" sheet opens at once, but the device never decides on its
     * own: the same like goes to the server as an unqueued check ([checkLikeWithServer]), because there
     * is no reset time on the device (founder rule 2026-12-04). Pass and the Pineapple Like are never
     * held. True when the like was held.
     */
    suspend fun holdLikeWhenOutOfLikes(
        card: SwipeCardDto,
        action: String,
    ): Boolean {
        if (action != SwipeAction.LIKE || !_state.value.plainLikeLocked) return false
        _state.update { it.copy(outOfLikesSheetVisible = true) }
        checkLikeWithServer(card)
        return true
    }

    /**
     * S2-6a: the held like, sent straight to the server, never through the offline queue (so an
     * OUT_OF_LIKES is never retried) and one at a time. Accepted (the server's window has reset): the
     * like landed, so its card leaves the deck, the sheet closes and the allowance the server answered
     * with unlocks the next likes. OUT_OF_LIKES: nothing changes. Offline or a server error: nothing
     * changes either; the next like attempt or deck page asks again. Any other refusal says nothing
     * about the cap: the lock is dropped so the next like takes the normal path and the server answers.
     */
    private suspend fun checkLikeWithServer(card: SwipeCardDto) {
        if (likeCheckInFlight) return
        likeCheckInFlight = true
        try {
            val check =
                QueuedSwipeAction(
                    actionId = actionIdFactory(),
                    deckSessionId = cardDeckSessionIds[card.userId] ?: _state.value.deckSessionId,
                    card = card,
                    action = SwipeAction.LIKE,
                    browseToken = browseToken(),
                )
            when (val result = repository.submitActionOutcome(check)) {
                is AppResult.Success -> {
                    noteLikeAllowance(result.value)
                    val match = result.value.match?.withCardDetails(card)
                    val handOff = onMatch
                    if (match != null && handOff != null) handOff(match)
                    _state.update { current ->
                        current.copy(
                            cards = current.cards.filterNot { it.userId == card.userId },
                            outOfLikesSheetVisible = false,
                            pendingMatch = match.takeIf { handOff == null } ?: current.pendingMatch,
                        )
                    }
                }
                is AppResult.Failure -> {
                    val error = result.error
                    if (error.code != OUT_OF_LIKES && !error.recoverable) _state.update { it.copy(likesRemaining = null) }
                }
            }
        } finally {
            likeCheckInFlight = false
        }
    }

    /** "Keep browsing" (or the sheet closed): the sheet goes; a like still checks with the server first. */
    fun dismissOutOfLikes() {
        _state.update { it.copy(outOfLikesSheetVisible = false) }
    }

    /** S2-6a: the allowance a swipe answered with, when the repository could say. */
    private fun noteLikeAllowance(outcome: SwipeActionOutcome) {
        if (!outcome.allowanceReported) return
        _state.update { it.copy(likesRemaining = outcome.likesRemaining) }
    }

    /**
     * S2-6a: the server refused a queued like as OUT_OF_LIKES. That like, and every other plain like
     * still queued (they would be refused the same), leave the queue (never retried) and their cards go
     * back on top, the first refused one first, with the session they were dealt in. The sheet opens.
     */
    private suspend fun restoreLikesRefusedForCap() {
        val refused = pendingActions.filter { it.action == SwipeAction.LIKE }
        pendingActions.removeAll { it.action == SwipeAction.LIKE }
        persistPendingActions()
        refused.forEach(::restoreCardSession)
        _state.update { current ->
            val inDeck = current.cards.mapTo(mutableSetOf()) { it.userId }
            val returning = refused.map { it.card }.filter { it.userId !in inDeck }.distinctBy { it.userId }
            current
                .copy(
                    cards = returning + current.cards,
                    pendingActionCount = pendingActions.size,
                    isSubmitting = pendingActions.isNotEmpty(),
                    likesRemaining = 0,
                    outOfLikesSheetVisible = true,
                ).withoutStaleRetryNotice()
        }
    }

    fun dismissMatch() {
        _state.update { it.copy(pendingMatch = null) }
    }

    fun removeCardById(userId: String) {
        _state.update { current ->
            current.copy(cards = current.cards.filterNot { it.userId == userId })
        }
    }

    private val _onScreen = MutableStateFlow(false)

    /** True while the Swipe screen is composed (its tab is showing); gates the live presence watch (S2-7). */
    val onScreen: StateFlow<Boolean> = _onScreen.asStateFlow()

    fun setOnScreen(visible: Boolean) {
        _onScreen.value = visible
    }

    /**
     * Who the Swipe presence socket should watch (S2-7): the top card, the next two and their linked
     * partners ([swipePresenceWindowIds]), only while the Swipe screen is showing; empty otherwise, which
     * closes the socket (SwipePresenceStreamCoordinator). Follows the deck as it advances.
     */
    val presenceWatchedUserIds: Flow<Set<String>> =
        combine(state.map { it.cards }.distinctUntilChanged(), _onScreen) { cards, showing ->
            if (showing) swipePresenceWindowIds(cards) else emptySet()
        }.distinctUntilChanged()

    /**
     * Someone on the deck came online or went offline: flip their dot in place, on their own card and
     * on any card that shows them as the linked partner. Nothing else on the deck changes.
     */
    fun applyPresenceDelta(delta: PresenceDeltaDto) {
        _state.update { current ->
            val cards = current.cards.withPresence(delta)
            if (cards === current.cards) current else current.copy(cards = cards)
        }
    }

    private suspend fun act(action: String) {
        val card = _state.value.topCard ?: return
        submitAction(card, action)
    }

    private suspend fun restorePendingActions(ownerUserId: String?) {
        val normalizedOwnerUserId = ownerUserId.normalizedOwnerUserId()
        if (restoredQueueOwnerUserId == normalizedOwnerUserId) return
        val ownerActions = queueStore.load(normalizedOwnerUserId)
        val anonymousActions =
            if (normalizedOwnerUserId != null) {
                queueStore.load(null)
            } else {
                emptyList()
            }
        restoredQueueOwnerUserId = normalizedOwnerUserId
        pendingActions.clear()
        pendingActions +=
            (ownerActions + anonymousActions)
                .distinctBy { it.actionId }
                .take(MAX_PENDING_ACTIONS)
        if (normalizedOwnerUserId != null && anonymousActions.isNotEmpty()) {
            queueStore.clear(null)
            queueStore.save(normalizedOwnerUserId, pendingActions)
        }
        _state.update {
            it.copy(
                pendingActionCount = pendingActions.size,
                isSubmitting = false,
            )
        }
    }

    private suspend fun persistPendingActions() {
        val ownerUserId = restoredQueueOwnerUserId
        runCatchingCancellable {
            if (pendingActions.isEmpty()) {
                queueStore.clear(ownerUserId)
            } else {
                queueStore.save(ownerUserId, pendingActions.take(MAX_PENDING_ACTIONS))
            }
        }
    }

    private fun List<SwipeCardDto>.filterNotPending(): List<SwipeCardDto> {
        if (pendingActions.isEmpty()) return this
        val pendingTargetIds = pendingActions.mapTo(mutableSetOf()) { it.card.userId }
        return filterNot { it.userId in pendingTargetIds }
    }

    private fun String?.normalizedOwnerUserId(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
}

private fun MatchDto.withCardDetails(card: SwipeCardDto): MatchDto =
    copy(
        matchedDisplayName = matchedDisplayName ?: card.displayName.takeIf { matchedUserId == card.userId },
        matchedPhotoUrl = matchedPhotoUrl ?: card.photoUrl.takeIf { matchedUserId == card.userId },
    )

private const val AGE_VERIFICATION_REQUIRED = "AGE_VERIFICATION_REQUIRED"

internal const val LIFESTYLE_AGE_GATE_MESSAGE: String = "Verify your age to use lifestyle filters. Your other filters still apply."
