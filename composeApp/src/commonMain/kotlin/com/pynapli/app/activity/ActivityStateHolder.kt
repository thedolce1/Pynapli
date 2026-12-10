package com.pynapli.app.activity

import com.pynapli.shared.activity.ActivityBadgeRules
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityDeltaDto
import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Activity's feed, badge and banner (ACTIVITY_SPEC "Badge and seen rules").
 *
 * AC-2 badges (Activity comb A5, A6, A9, A11, A23):
 *  - Seen is a tab watermark (A5): opening a tab sends the feed's seenThrough (the server clock at the read, less 2s) back,
 *    and the server marks every row of the tab up to it seen, gated rows included. While Activity is on screen a
 *    silent refresh marks it too when new rows arrived or the summary's newest badge time rose (A11).
 *  - Each tab keeps its last page set (A23): switching back shows it at once and refreshes behind it.
 *  - A refresh is canonical (A9): it replaces the list and its cursor, so there is never a stale tail or gap. An
 *    explicit open or reload ([load]) refetches as deep as the rows loaded (at least a page, at most
 *    [MAX_REFRESH_DEPTH]) so the member keeps their place; a realtime delta, reconnect, resume or tab switch refetches
 *    page 1 only (cheap), and the member scrolls on from its cursor.
 *  - The in-app banner ([banners]) fires only when the summary's newest badge time rises past the highest seen
 *    this session, from a realtime delta, a reconnect or the socket-down poll; never on the first summary after
 *    sign-in or cold start, on a tab switch, a loadMore, a resume (or a reconnect racing one), and never while
 *    Activity is in front (A6). It names someone only when the served row is exactly that newest badge time.
 *  - A "seen" delta (the member's other device marked seen or dismissed) refetches only the summary.
 *  - [reset] (sign-out) drops every result still in flight from the old session.
 *
 * AC-7 (A20): "Remove from Activity" hides the row at once and offers Undo for [undoWindow]. The server has no
 * undismiss, so the dismiss call waits out the window (a dismissed row keeps its reveal slot, AC-2 A2, so the
 * delay reveals nobody); a refresh meanwhile never brings the row back, nor does one that read the feed just
 * before the dismiss landed (committed ids stay filtered for the session). A dismiss that finds the row already
 * gone (dismissed on another device, the actor blocked or deleted) counts as done. The Undo bar shows only on the
 * tab the removal came from; on another tab the removal stays pending and still commits when the window ends.
 */
class ActivityStateHolder(
    private val repository: ActivityFeedRepository,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val undoWindow: Duration = REMOVE_UNDO_WINDOW,
) {
    private val _state = MutableStateFlow(ActivityUiState(isLoading = true))
    val state: StateFlow<ActivityUiState> = _state.asStateFlow()

    private val _banners = MutableSharedFlow<ActivityBannerSignal>(extraBufferCapacity = 8)

    /** A6: one signal per new badge-worthy event the member should hear about now (AppEffects shows the banner). */
    val banners: SharedFlow<ActivityBannerSignal> = _banners.asSharedFlow()

    private val _realtimeConnected = MutableStateFlow(false)

    /** A10: the Activity socket is open. The slow summary poll runs only while it is not (AppEffects). */
    val realtimeConnected: StateFlow<Boolean> = _realtimeConnected.asStateFlow()

    // A23: every tab's last page set, so a tab switch shows it at once (no skeleton) and refreshes behind it.
    private val tabCache = mutableMapOf<ActivityTabUi, ActivityTabPage>()

    private var loadMoreInFlight = false
    private var refreshGeneration = 0
    private var screenVisible = false

    // Bumped by reset() (sign-out): a summary, seen or action result from the old session is dropped on arrival.
    private var sessionEpoch = 0

    // A6: when the app last came back to the front; a reconnect summary landing soon after never banners.
    private var resumedAt: TimeMark? = null

    // A6: the newest badge time seen this session, and whether the first summary (the baseline) has arrived.
    private var badgeHighWater: Instant? = null
    private var badgeBaselined = false

    // AC-7 (A20): the removal still undoable, and every removed row whose dismiss hasn't landed yet (kept out of
    // every refresh, page and cached tab until it has).
    private var pendingRemoval: PendingRemoval? = null
    private val removingEventIds = mutableSetOf<String>()

    // AC-7 (A20): rows whose dismiss landed this session. A refresh or page read just before the dismiss committed
    // can still serve them, so they stay filtered until sign-out (a dismissed row never comes back on the server).
    private val dismissedEventIds = mutableSetOf<String>()
    private var removalToken = 0L

    /** The member opened Activity (or asked for a refresh): load the selected tab and mark it seen. */
    suspend fun load() {
        refresh(showLoading = true, surfaceErrors = true, markSeen = true, deep = true)
    }

    /** A background refetch (resume): marks seen only while Activity is in front and new rows arrived (A11). */
    suspend fun refreshSilently() {
        val outcome = refresh(showLoading = false, surfaceErrors = false, markSeen = false) ?: return
        val through = outcome.page.seenThrough
        if (screenVisible && through != null && outcome.newRows.isNotEmpty()) markTabSeen(outcome.tab, through)
    }

    /**
     * [announce] false re-baselines without a banner: the resume refetch, where the push already told the member
     * about what came in while away.
     */
    suspend fun refreshSummarySilently(announce: Boolean = true) {
        refreshSummary(surfaceErrors = false, announce = announce)
    }

    /**
     * A realtime delta. Refetches the selected tab only when the delta is for it (A9), then the summary; a rise in
     * the newest badge time is the banner. A "seen" delta (another device of theirs marked seen or dismissed)
     * refetches the summary only: no feed, no seen call, no banner, and it never moves the banner's high-water.
     */
    suspend fun onRealtimeDelta(delta: ActivityDeltaDto) {
        if (delta.type == ActivityBadgeRules.SEEN_DELTA_TYPE) {
            refreshSummary(surfaceErrors = false, announce = false, trackBadgeTime = false)
            return
        }
        val outcome =
            if (delta.tab == _state.value.selectedTab.apiValue) {
                refresh(showLoading = false, surfaceErrors = false, markSeen = false)
            } else {
                null
            }
        afterSilentRefresh(outcome, bannerType = delta.type, reconnect = false)
    }

    /** The socket came back: deltas sent while it was down are gone, so refetch (HTTP is canonical). */
    suspend fun onRealtimeReconnected() {
        val outcome = refresh(showLoading = false, surfaceErrors = false, markSeen = false)
        afterSilentRefresh(outcome, bannerType = null, reconnect = true)
    }

    /**
     * A6: the app came back to the front (each shell's resume refetch). A reconnect summary racing the resume one
     * (web: a laptop waking with the tab open) must not banner what came in while away: the push told them.
     */
    fun onAppResumed() {
        resumedAt = timeSource.markNow()
    }

    fun setRealtimeConnected(connected: Boolean) {
        _realtimeConnected.value = connected
    }

    /**
     * A6/A11: Activity is the front surface of a visible app (no Tonight, Psync, Store, profile sheet or conversation
     * over it). No banner then, and silent refreshes mark what arrives seen.
     */
    fun setScreenVisible(visible: Boolean) {
        screenVisible = visible
    }

    fun reset() {
        loadMoreInFlight = false
        refreshGeneration += 1
        sessionEpoch += 1
        tabCache.clear()
        resumedAt = null
        badgeHighWater = null
        badgeBaselined = false
        pendingRemoval = null
        removingEventIds.clear()
        dismissedEventIds.clear()
        _state.value = ActivityUiState()
    }

    /**
     * After a silent refetch: the summary (the banner when its newest badge time rose), then, with Activity in front,
     * mark the refetched tab seen when new rows arrived or the badge time rose (a gated row is never served, but it
     * is on the tab the member is looking at).
     */
    private suspend fun afterSilentRefresh(
        outcome: RefreshOutcome?,
        bannerType: String?,
        reconnect: Boolean,
    ) {
        // The outcome was accepted under this session; a sign-out during the summary below must not mark the next
        // member's tab with the old member's watermark.
        val epoch = sessionEpoch
        val rose =
            refreshSummary(
                surfaceErrors = false,
                announce = true,
                bannerType = bannerType,
                bannerCandidates = outcome?.page?.items.orEmpty(),
                quietAfterResume = reconnect,
            )
        if (outcome == null || epoch != sessionEpoch) return
        val through = outcome.page.seenThrough ?: return
        if (screenVisible && outcome.tab == _state.value.selectedTab && (outcome.newRows.isNotEmpty() || rose)) {
            markTabSeen(outcome.tab, through)
        }
    }

    /**
     * Switch tabs. A tab loaded before shows its last page set at once and refreshes behind it (A23). [force]: a
     * push or banner deep link, which refetches even when the tab is already showing (A11).
     */
    suspend fun selectTab(
        tab: ActivityTabUi,
        force: Boolean = false,
    ) {
        val current = _state.value
        if (current.selectedTab == tab) {
            if (!force && current.items.isNotEmpty()) return
        } else {
            swapToTab(tab)
        }
        refresh(showLoading = _state.value.items.isEmpty(), surfaceErrors = true, markSeen = true)
    }

    /**
     * A15: the member tapped into Activity from the nav (never a push, banner or Likes You deep link, which name their
     * own tab): switch to the tab holding the newest unseen item ([initialActivityTab], from the last summary) without
     * fetching. The screen's open [load] then fetches that tab and marks it seen, so the wrong tab is never marked.
     */
    fun preselectTabOnOpen() {
        val current = _state.value
        val tab = initialActivityTab(current.summary, current.selectedTab)
        if (tab != current.selectedTab) swapToTab(tab)
    }

    /**
     * A22: the member pulled to refresh. An explicit reload, the same as [load] (the deep refetch, then mark the tab
     * seen, AC-2); only the pull indicator is its own.
     */
    suspend fun pullToRefresh() {
        val epoch = sessionEpoch
        _state.update { it.copy(isPullRefreshing = true) }
        try {
            load()
        } finally {
            if (epoch == sessionEpoch) _state.update { it.copy(isPullRefreshing = false) }
        }
    }

    /** A23: shows [tab]'s cached page set at once (empty when never loaded), keeping the tab left behind. */
    private fun swapToTab(tab: ActivityTabUi) {
        val current = _state.value
        tabCache[current.selectedTab] = current.toTabPage()
        val cached = tabCache[tab]
        _state.update { existing ->
            existing.copy(
                selectedTab = tab,
                items = cached?.items.orEmpty().withoutRemoving(),
                nextCursor = cached?.nextCursor,
                entitlementTier = cached?.entitlementTier ?: existing.entitlementTier,
                revealLimit = cached?.revealLimit,
                hasGated = cached?.hasGated ?: false,
                isLoadingMore = false,
                actionFeedback = null,
                errorMessage = null,
            )
        }
    }

    /**
     * Refetches the selected tab and replaces its list and cursor (A9: a refresh is canonical). [deep]: an explicit
     * open or reload refetches as deep as the rows loaded (capped at [MAX_REFRESH_DEPTH]) so the member keeps their
     * place; otherwise (delta, reconnect, resume, tab switch) page 1 only. [markSeen]: opening the tab marks it seen
     * (A5). Returns what was served and which rows are new to the list; null when the result was dropped (a newer
     * refresh, a tab switch, sign-out) or failed.
     */
    private suspend fun refresh(
        showLoading: Boolean,
        surfaceErrors: Boolean,
        markSeen: Boolean,
        deep: Boolean = false,
    ): RefreshOutcome? {
        val generation = ++refreshGeneration
        if (showLoading) {
            _state.update { current ->
                current.copy(
                    isLoading = true,
                    isLoadingMore = false,
                    errorMessage = null,
                )
            }
        }
        val selectedTab = _state.value.selectedTab
        val depth =
            if (deep) {
                _state.value.items.size
                    .coerceIn(ActivityFeedUi.DEFAULT_PAGE_SIZE, MAX_REFRESH_DEPTH)
            } else {
                ActivityFeedUi.DEFAULT_PAGE_SIZE
            }

        when (val result = repository.loadActivity(tab = selectedTab, limit = depth)) {
            is AppResult.Success -> {
                var accepted = false
                var newRows = emptyList<ActivityEventDto>()
                _state.update { current ->
                    if (generation != refreshGeneration || current.selectedTab != selectedTab) {
                        current
                    } else {
                        accepted = true
                        val knownIds = current.items.mapTo(HashSet()) { it.eventId }
                        val served = result.value.items.withoutRemoving()
                        newRows = served.filterNot { it.eventId in knownIds }
                        current.copy(
                            items = served,
                            nextCursor = result.value.nextCursor,
                            entitlementTier = result.value.entitlementTier,
                            revealLimit = result.value.revealLimit,
                            hasGated = result.value.hasGated,
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = null,
                        )
                    }
                }
                if (!accepted) return null
                val through = result.value.seenThrough
                // A5: opening the tab marks it seen (and refreshes the badge).
                if (markSeen && through != null) {
                    markTabSeen(selectedTab, through)
                } else if (markSeen) {
                    refreshSummary(surfaceErrors = false, announce = false)
                }
                return RefreshOutcome(tab = selectedTab, page = result.value, newRows = newRows)
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    if (generation != refreshGeneration || current.selectedTab != selectedTab) {
                        current
                    } else {
                        current.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage =
                                if (surfaceErrors || current.items.isEmpty()) {
                                    result.error.message
                                } else {
                                    current.errorMessage
                                },
                        )
                    }
                }
                if (markSeen) {
                    refreshSummary(surfaceErrors = false, announce = false)
                }
                return null
            }
        }
    }

    suspend fun loadMore() {
        val current = _state.value
        val cursor = current.nextCursor ?: return
        if (current.isLoading || current.isLoadingMore || loadMoreInFlight) return
        loadMoreInFlight = true
        val generation = refreshGeneration
        _state.update { it.copy(isLoadingMore = true, errorMessage = null) }

        try {
            when (val result = repository.loadActivity(tab = current.selectedTab, cursor = cursor)) {
                is AppResult.Success -> {
                    _state.update { existing ->
                        if (existing.selectedTab != current.selectedTab) return@update existing
                        // A9: a refresh replaced the list meanwhile; this page may not follow it. Dropped: the
                        // member scrolls again.
                        if (generation != refreshGeneration) return@update existing.copy(isLoadingMore = false)
                        val existingIds = existing.items.mapTo(mutableSetOf()) { it.eventId }
                        val appended =
                            result.value.items
                                .withoutRemoving()
                                .filterNot { it.eventId in existingIds }
                        existing.copy(
                            items = existing.items + appended,
                            nextCursor = result.value.nextCursor,
                            entitlementTier = result.value.entitlementTier,
                            revealLimit = result.value.revealLimit,
                            hasGated = result.value.hasGated,
                            isLoadingMore = false,
                            errorMessage = null,
                        )
                    }
                    // No seen call: page 1's watermark already covered every older row.
                }

                is AppResult.Failure -> {
                    _state.update { existing ->
                        if (existing.selectedTab != current.selectedTab || generation != refreshGeneration) return@update existing
                        existing.copy(
                            isLoadingMore = false,
                            errorMessage = result.error.message,
                        )
                    }
                }
            }
        } finally {
            loadMoreInFlight = false
        }
    }

    /**
     * Like back someone who liked the viewer, straight from their Activity card. A match goes to
     * Matches and Messages on its own (the server opens the conversation); here it's just named.
     * A couple who liked you together (P-3b): ONE call answers the card as the couple, and the
     * message names exactly who matched (never "A & B" when only one went through).
     */
    suspend fun likeBack(item: ActivityEventDto) {
        if (item.eventId in _state.value.likedBackEventIds) return
        _state.update { it.copy(likedBackEventIds = it.likedBackEventIds + item.eventId, actionFeedback = null, errorMessage = null) }
        val pairSessionId = item.pairSessionId?.takeIf { item.pairUserId != null }
        val epoch = sessionEpoch
        val result =
            if (pairSessionId != null) {
                repository.likeBackCouple(item.actorUserId, pairSessionId)
            } else {
                repository.likeBack(item.actorUserId)
            }
        if (epoch != sessionEpoch) return
        when (result) {
            is AppResult.Success -> {
                _state.update { it.copy(actionFeedback = item.likeBackFeedback(result.value)) }
            }
            is AppResult.Failure ->
                _state.update {
                    it.copy(likedBackEventIds = it.likedBackEventIds - item.eventId, errorMessage = result.error.message)
                }
        }
    }

    /**
     * A14 inline Deny/Grant. Each row's decision is tracked on its own ([ActivityUiState.pendingAlbumActionEventIds]),
     * claimed synchronously before the network call: a second tap on the same row (Grant then Deny within one frame,
     * or after another row's answer lands) is dropped, and answering one row never re-enables another's buttons.
     */
    suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ) {
        var claimed = false
        _state.update { current ->
            claimed = eventId !in current.pendingAlbumActionEventIds
            if (!claimed) {
                current
            } else {
                current.copy(
                    pendingAlbumActionEventIds = current.pendingAlbumActionEventIds + eventId,
                    actionFeedback = null,
                    errorMessage = null,
                )
            }
        }
        if (!claimed) return

        val epoch = sessionEpoch
        try {
            val result = repository.respondToAlbumRequest(eventId, approve)
            if (epoch != sessionEpoch) return
            when (result) {
                is AppResult.Success -> {
                    _state.update { current ->
                        current.copy(
                            items =
                                current.items.map { item ->
                                    if (item.eventId == eventId) {
                                        item.copy(albumRequestStatus = result.value.status)
                                    } else {
                                        item
                                    }
                                },
                            pendingAlbumActionEventIds = current.pendingAlbumActionEventIds - eventId,
                            actionFeedback =
                                if (result.value.status == "approved") {
                                    "Album access granted"
                                } else {
                                    "Album request denied"
                                },
                        )
                    }
                    refreshSummary(surfaceErrors = false, announce = false)
                }

                is AppResult.Failure -> {
                    _state.update { current ->
                        current.copy(
                            pendingAlbumActionEventIds = current.pendingAlbumActionEventIds - eventId,
                            errorMessage = result.error.message,
                        )
                    }
                }
            }
        } finally {
            // Cancelled mid-call (the member left the tab): release the row, or its buttons would stay disabled for
            // good. After a sign-out (a new epoch) the state is already fresh; leave it alone.
            if (epoch == sessionEpoch) {
                _state.update { it.copy(pendingAlbumActionEventIds = it.pendingAlbumActionEventIds - eventId) }
            }
        }
    }

    /**
     * AC-7 (A20): "Remove from Activity" (the profile sheet opened from a row or tile, or a Requests row's X). The
     * row leaves the list at once and [ActivityUiState.undoableRemoval] offers Undo; the dismiss goes to the
     * server only once [undoWindow] has passed without one. A second removal commits the first straight away.
     * Cancelled early (the caller's scope went away), it still commits, unless the member signed out.
     */
    suspend fun removeFromActivity(eventId: String) {
        val current = _state.value
        val index = current.items.indexOfFirst { it.eventId == eventId }
        if (index < 0 || eventId in removingEventIds) return
        val item = current.items[index]
        val removal = PendingRemoval(item = item, tab = current.selectedTab, index = index, token = ++removalToken, epoch = sessionEpoch)
        val previous = pendingRemoval
        pendingRemoval = removal
        removingEventIds += eventId
        _state.update { existing ->
            existing.copy(
                items = existing.items.filterNot { it.eventId == eventId },
                undoableRemoval = item,
                undoableRemovalTab = removal.tab,
                actionFeedback = null,
                errorMessage = null,
            )
        }
        try {
            if (previous != null) withContext(NonCancellable) { commitRemoval(previous) }
            delay(undoWindow)
        } finally {
            if (pendingRemoval?.token == removal.token) {
                pendingRemoval = null
                _state.update { existing ->
                    if (existing.undoableRemoval?.eventId == eventId) existing.withoutUndo() else existing
                }
                withContext(NonCancellable) { commitRemoval(removal) }
            }
        }
    }

    /** AC-7 (A20): Undo puts the row back where it was; nothing was sent to the server. */
    fun undoRemoval() {
        val removal = pendingRemoval ?: return
        pendingRemoval = null
        removingEventIds -= removal.item.eventId
        restoreRemoved(removal)
        _state.update { it.withoutUndo() }
    }

    private suspend fun commitRemoval(removal: PendingRemoval) {
        if (removal.epoch != sessionEpoch) return
        val result = repository.dismissActivityEvent(removal.item.eventId)
        if (removal.epoch != sessionEpoch) return
        removingEventIds -= removal.item.eventId
        // Already gone on the server (dismissed on another device, the actor blocked or deleted, moderation): the
        // member's intent holds, so it counts as done; only a transport or server failure puts the row back.
        val dismissed = result is AppResult.Success || (result is AppResult.Failure && result.error.isNotFound())
        if (dismissed) {
            dismissedEventIds += removal.item.eventId
            refreshSummary(surfaceErrors = false, announce = false)
        } else if (result is AppResult.Failure) {
            restoreRemoved(removal)
            _state.update { it.copy(errorMessage = result.error.message) }
        }
    }

    private fun restoreRemoved(removal: PendingRemoval) {
        val eventId = removal.item.eventId
        if (_state.value.selectedTab != removal.tab) {
            tabCache[removal.tab]?.let { page ->
                if (page.items.none { it.eventId == eventId }) {
                    tabCache[removal.tab] = page.copy(items = page.items.inserting(removal.index, removal.item))
                }
            }
            return
        }
        _state.update { current ->
            if (current.selectedTab != removal.tab || current.items.any { it.eventId == eventId }) {
                current
            } else {
                current.copy(items = current.items.inserting(removal.index, removal.item))
            }
        }
    }

    private fun List<ActivityEventDto>.withoutRemoving(): List<ActivityEventDto> =
        if (removingEventIds.isEmpty() && dismissedEventIds.isEmpty()) {
            this
        } else {
            filterNot { it.eventId in removingEventIds || it.eventId in dismissedEventIds }
        }

    private suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ) {
        val epoch = sessionEpoch
        repository.markTabSeen(tab, through)
        if (epoch != sessionEpoch) return
        refreshSummary(surfaceErrors = false, announce = false)
    }

    /**
     * Refetches the summary (the nav badge). Returns whether its newest badge time rose past this session's
     * high-water; then, when [announce] and Activity is not in front, emits the banner. The banner names the actor
     * only by a row of [bannerCandidates] (the page this refresh served) that is unread and occurred exactly at that
     * newest badge time; otherwise it names nobody (a gated or unserved row, a couple card, an older row).
     * [trackBadgeTime] false (a "seen" delta) leaves the high-water alone. [quietAfterResume]: a reconnect, which
     * never banners shortly after a resume. A result from before [reset] is dropped.
     */
    @OptIn(ExperimentalTime::class)
    private suspend fun refreshSummary(
        surfaceErrors: Boolean,
        announce: Boolean,
        bannerType: String? = null,
        bannerCandidates: List<ActivityEventDto> = emptyList(),
        trackBadgeTime: Boolean = true,
        quietAfterResume: Boolean = false,
    ): Boolean {
        val epoch = sessionEpoch
        val result = repository.loadSummary()
        if (epoch != sessionEpoch) return false
        return when (result) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        summary = result.value,
                        errorMessage = if (surfaceErrors) null else current.errorMessage,
                    )
                }
                if (!trackBadgeTime) return false
                val latest = result.value.latestBadgeOccurredAt?.toInstantOrNull()
                val rose = badgeTimeRose(latest)
                if (rose && announce && !screenVisible && !(quietAfterResume && resumedRecently())) {
                    val row = bannerCandidates.firstOrNull { it.isUnreadBadgeActivity() && it.occurredAt.toInstantOrNull() == latest }
                    _banners.tryEmit(ActivityBannerSignal(type = row?.type ?: bannerType, item = row))
                }
                rose
            }

            is AppResult.Failure -> {
                if (surfaceErrors) {
                    _state.update { current ->
                        current.copy(errorMessage = result.error.message)
                    }
                }
                false
            }
        }
    }

    private fun resumedRecently(): Boolean = resumedAt?.let { it.elapsedNow() < RESUME_QUIET_WINDOW } == true

    /**
     * A6: whether [latest] rose past the highest seen this session (the first summary only sets the baseline).
     * Compared as instants, never as strings; the high-water never goes down, so marking a tab seen (which lowers
     * or clears the latest) can never make an old row look new.
     */
    @OptIn(ExperimentalTime::class)
    private fun badgeTimeRose(latest: Instant?): Boolean {
        val previous = badgeHighWater
        val baselined = badgeBaselined
        badgeBaselined = true
        if (latest == null || (previous != null && latest <= previous)) return false
        badgeHighWater = latest
        return baselined
    }

    companion object {
        /** A9: a refresh refetches as many rows as are loaded, at most this many (the server's page cap). */
        const val MAX_REFRESH_DEPTH = 100

        /** A6: how long after a resume a reconnect summary stays quiet (web: the wake and the reconnect race). */
        val RESUME_QUIET_WINDOW: Duration = 30.seconds

        /** AC-7 (A20): how long "Remove from Activity" can be undone before the dismiss is sent. */
        val REMOVE_UNDO_WINDOW: Duration = 5.seconds
    }
}

/** AC-7 (A20): a removal still undoable: the row, the tab and place it came from, and the session it belongs to. */
private class PendingRemoval(
    val item: ActivityEventDto,
    val tab: ActivityTabUi,
    val index: Int,
    val token: Long,
    val epoch: Int,
)

private fun ActivityUiState.withoutUndo(): ActivityUiState = copy(undoableRemoval = null, undoableRemovalTab = null)

/** AC-7 (A20): the dismiss found no such row: it is already gone on the server. */
private fun AppError.isNotFound(): Boolean = code == ACTIVITY_EVENT_NOT_FOUND_CODE || code == HTTP_NOT_FOUND_CODE

private const val ACTIVITY_EVENT_NOT_FOUND_CODE = "ACTIVITY_EVENT_NOT_FOUND"
private const val HTTP_NOT_FOUND_CODE = "HTTP_404"

private fun List<ActivityEventDto>.inserting(
    index: Int,
    item: ActivityEventDto,
): List<ActivityEventDto> = toMutableList().apply { add(index.coerceIn(0, size), item) }

/** A6: a new badge-worthy event to announce. [item] names the actor when the served row is that newest badge time. */
data class ActivityBannerSignal(
    val type: String?,
    val item: ActivityEventDto?,
)

/** A23: one tab's last page set. */
internal data class ActivityTabPage(
    val items: List<ActivityEventDto>,
    val nextCursor: String?,
    val entitlementTier: String?,
    val revealLimit: Int?,
    val hasGated: Boolean,
)

private fun ActivityUiState.toTabPage(): ActivityTabPage =
    ActivityTabPage(
        items = items,
        nextCursor = nextCursor,
        entitlementTier = entitlementTier,
        revealLimit = revealLimit,
        hasGated = hasGated,
    )

/** A refresh that landed: its tab, the page served, and the rows new to the list. */
internal class RefreshOutcome(
    val tab: ActivityTabUi,
    val page: ActivityFeedUi,
    val newRows: List<ActivityEventDto>,
)

@OptIn(ExperimentalTime::class)
private fun String.toInstantOrNull(): Instant? = runCatching { Instant.parse(this) }.getOrNull()
