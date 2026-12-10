package com.pynapli.app.activity

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityDeltaDto
import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Activity's feed, badge and banner (ACTIVITY_SPEC "Badge and seen rules").
 *
 * AC-2 badges (Activity comb A5, A6, A9, A11, A23):
 *  - Seen is a tab watermark (A5): opening a tab sends the feed's seenThrough back, and the server marks every row
 *    of the tab up to it seen, gated rows included. While Activity is on screen a silent refresh that moves the
 *    watermark marks it too (A11).
 *  - Each tab keeps its last page set (A23): switching back shows it at once and refreshes behind it.
 *  - A refresh merges page 1 into the loaded list (A9): a delta with page 2 loaded keeps both pages.
 *  - The in-app banner ([banners]) fires only when the summary's newest badge time rises past the highest seen
 *    this session, from a realtime delta, a reconnect or the socket-down poll; never on the first summary after
 *    sign-in or cold start, on a tab switch, a loadMore or a resume, and never while Activity is on screen (A6).
 */
class ActivityStateHolder(
    private val repository: ActivityFeedRepository,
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

    // A11: the watermark each tab was last marked seen through.
    private val markedThrough = mutableMapOf<ActivityTabUi, String>()
    private var loadMoreInFlight = false
    private var refreshGeneration = 0
    private var screenVisible = false

    // A6: the newest badge time seen this session, and whether the first summary (the baseline) has arrived.
    private var badgeHighWater: Instant? = null
    private var badgeBaselined = false

    /** The member opened Activity (or asked for a refresh): load the selected tab and mark it seen. */
    suspend fun load() {
        refresh(showLoading = true, surfaceErrors = true, markSeen = true)
    }

    /** A background refetch (resume, delta, reconnect): marks seen only while Activity is on screen (A11). */
    suspend fun refreshSilently() {
        refresh(showLoading = false, surfaceErrors = false, markSeen = false)
    }

    /**
     * [announce] false re-baselines without a banner: the resume refetch, where the push already told the member
     * about what came in while away.
     */
    suspend fun refreshSummarySilently(announce: Boolean = true) = refreshSummary(surfaceErrors = false, announce = announce)

    /**
     * A realtime delta. Refetches the selected tab only when the delta is for it (A9), then the summary; a rise in
     * the newest badge time is the banner, named only by a row that came in with this refresh (a delta carries no
     * actor, and a gated row is never served).
     */
    suspend fun onRealtimeDelta(delta: ActivityDeltaDto) {
        val newRows =
            if (delta.tab == _state.value.selectedTab.apiValue) {
                refresh(showLoading = false, surfaceErrors = false, markSeen = false)
            } else {
                emptyList()
            }
        refreshSummary(
            surfaceErrors = false,
            announce = true,
            bannerType = delta.type,
            bannerRow = newRows.firstOrNull { it.type == delta.type && it.isUnreadBadgeActivity() },
        )
    }

    /** The socket came back: deltas sent while it was down are gone, so refetch (HTTP is canonical). */
    suspend fun onRealtimeReconnected() {
        refreshSilently()
        refreshSummary(surfaceErrors = false, announce = true)
    }

    fun setRealtimeConnected(connected: Boolean) {
        _realtimeConnected.value = connected
    }

    /** A6/A11: Activity is the screen in front of a visible app. No banner then, and silent refreshes mark seen. */
    fun setScreenVisible(visible: Boolean) {
        screenVisible = visible
    }

    fun reset() {
        loadMoreInFlight = false
        refreshGeneration += 1
        tabCache.clear()
        markedThrough.clear()
        badgeHighWater = null
        badgeBaselined = false
        _state.value = ActivityUiState()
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
            tabCache[current.selectedTab] = current.toTabPage()
            val cached = tabCache[tab]
            _state.update { existing ->
                existing.copy(
                    selectedTab = tab,
                    items = cached?.items.orEmpty(),
                    nextCursor = cached?.nextCursor,
                    entitlementTier = cached?.entitlementTier ?: existing.entitlementTier,
                    revealLimit = cached?.revealLimit,
                    gatedCount = cached?.gatedCount ?: 0,
                    isLoadingMore = false,
                    focusedEventId = null,
                    actionFeedback = null,
                    errorMessage = null,
                )
            }
        }
        refresh(showLoading = _state.value.items.isEmpty(), surfaceErrors = true, markSeen = true)
    }

    fun focusEvent(eventId: String?) {
        _state.update { current -> current.copy(focusedEventId = eventId) }
    }

    /** Returns the rows this refresh added to the list (none when it was dropped or failed). */
    private suspend fun refresh(
        showLoading: Boolean,
        surfaceErrors: Boolean,
        markSeen: Boolean,
    ): List<ActivityEventDto> {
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

        when (val result = repository.loadActivity(tab = selectedTab)) {
            is AppResult.Success -> {
                var accepted = false
                var newRows = emptyList<ActivityEventDto>()
                _state.update { current ->
                    if (generation != refreshGeneration || current.selectedTab != selectedTab) {
                        current
                    } else {
                        accepted = true
                        val knownIds = current.items.mapTo(HashSet()) { it.eventId }
                        newRows = result.value.items.filterNot { it.eventId in knownIds }
                        val merged = mergeRefreshedPage(current.items, current.nextCursor, result.value)
                        current.copy(
                            items = merged.items,
                            nextCursor = merged.nextCursor,
                            entitlementTier = result.value.entitlementTier,
                            revealLimit = result.value.revealLimit,
                            gatedCount = result.value.gatedCount,
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = null,
                        )
                    }
                }
                if (!accepted) return emptyList()
                val through = result.value.seenThrough
                // A5/A11: opening the tab marks it seen; a silent refresh does when Activity is on screen and the
                // watermark moved.
                if (through != null && (markSeen || (screenVisible && markedThrough[selectedTab] != through))) {
                    markTabSeen(selectedTab, through)
                } else if (markSeen) {
                    refreshSummary(surfaceErrors = false, announce = false)
                }
                return newRows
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
                return emptyList()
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
                        val appended = result.value.items.filterNot { it.eventId in existingIds }
                        existing.copy(
                            items = existing.items + appended,
                            nextCursor = result.value.nextCursor,
                            entitlementTier = result.value.entitlementTier,
                            revealLimit = result.value.revealLimit,
                            gatedCount = result.value.gatedCount,
                            isLoadingMore = false,
                            errorMessage = null,
                        )
                    }
                    // No seen call: page 1's watermark already covered every older row.
                }

                is AppResult.Failure -> {
                    _state.update { existing ->
                        if (existing.selectedTab != current.selectedTab) return@update existing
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
        val result =
            if (pairSessionId != null) {
                repository.likeBackCouple(item.actorUserId, pairSessionId)
            } else {
                repository.likeBack(item.actorUserId)
            }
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

    suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ) {
        _state.update { current ->
            current.copy(
                pendingAlbumActionEventId = eventId,
                actionFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.respondToAlbumRequest(eventId, approve)) {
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
                        pendingAlbumActionEventId = null,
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
                        pendingAlbumActionEventId = null,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun dismissActivityEvent(eventId: String) {
        _state.update { current ->
            current.copy(
                pendingDismissEventId = eventId,
                actionFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.dismissActivityEvent(eventId)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        items = current.items.filterNot { it.eventId == result.value.eventId },
                        pendingDismissEventId = null,
                        actionFeedback = "Activity dismissed",
                    )
                }
                refreshSummary(surfaceErrors = false, announce = false)
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        pendingDismissEventId = null,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    private suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ) {
        if (repository.markTabSeen(tab, through) is AppResult.Success) {
            markedThrough[tab] = through
        }
        refreshSummary(surfaceErrors = false, announce = false)
    }

    private suspend fun refreshSummary(
        surfaceErrors: Boolean,
        announce: Boolean,
        bannerType: String? = null,
        bannerRow: ActivityEventDto? = null,
    ) {
        when (val result = repository.loadSummary()) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        summary = result.value,
                        errorMessage = if (surfaceErrors) null else current.errorMessage,
                    )
                }
                if (badgeTimeRose(result.value.latestBadgeOccurredAt) && announce && !screenVisible) {
                    _banners.tryEmit(ActivityBannerSignal(type = bannerRow?.type ?: bannerType, item = bannerRow))
                }
            }

            is AppResult.Failure -> {
                if (surfaceErrors) {
                    _state.update { current ->
                        current.copy(errorMessage = result.error.message)
                    }
                }
            }
        }
    }

    /**
     * A6: whether [latestBadgeOccurredAt] rose past the highest seen this session (the first summary only sets
     * the baseline). Compared as instants, never as strings; the high-water never goes down, so marking a tab
     * seen (which lowers or clears the latest) can never make an old row look new.
     */
    @OptIn(ExperimentalTime::class)
    private fun badgeTimeRose(latestBadgeOccurredAt: String?): Boolean {
        val latest = latestBadgeOccurredAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val previous = badgeHighWater
        val baselined = badgeBaselined
        badgeBaselined = true
        if (latest == null || (previous != null && latest <= previous)) return false
        badgeHighWater = latest
        return baselined
    }
}

/** A6: a new badge-worthy event to announce. [item] names the actor when the row came in with the refresh. */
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
    val gatedCount: Int,
)

private fun ActivityUiState.toTabPage(): ActivityTabPage =
    ActivityTabPage(
        items = items,
        nextCursor = nextCursor,
        entitlementTier = entitlementTier,
        revealLimit = revealLimit,
        gatedCount = gatedCount,
    )

internal data class MergedActivityPage(
    val items: List<ActivityEventDto>,
    val nextCursor: String?,
)

/**
 * A9: a refreshed page 1 merged into the loaded list. Older loaded rows (past page 1's oldest) stay with their
 * cursor, so a delta with page 2 loaded keeps both pages. Replaced outright when page 1 is the whole tab (no next
 * cursor) or the plan is capped ([ActivityFeedUi.revealLimit]): a capped tab's reveal moves with each new row, and
 * keeping the old tail would let a member collect every liker over time.
 */
@OptIn(ExperimentalTime::class)
internal fun mergeRefreshedPage(
    loaded: List<ActivityEventDto>,
    loadedCursor: String?,
    fresh: ActivityFeedUi,
): MergedActivityPage {
    val replaced = MergedActivityPage(fresh.items, fresh.nextCursor)
    if (loaded.isEmpty() || fresh.nextCursor == null || fresh.revealLimit != null) return replaced
    val oldestFresh = fresh.items.lastOrNull()?.occurredAtInstant() ?: return replaced
    val freshIds = fresh.items.mapTo(HashSet()) { it.eventId }
    val tail =
        loaded.filter { item ->
            item.eventId !in freshIds && item.occurredAtInstant()?.let { it <= oldestFresh } == true
        }
    return if (tail.isEmpty()) replaced else MergedActivityPage(fresh.items + tail, loadedCursor)
}

@OptIn(ExperimentalTime::class)
private fun ActivityEventDto.occurredAtInstant(): Instant? = runCatching { Instant.parse(occurredAt) }.getOrNull()
