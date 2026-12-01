package com.pynapli.app.tonight

import com.pynapli.app.safetycheckin.SafetyCheckInStateHolder
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.TonightFeedItemDto
import com.pynapli.shared.network.dto.TonightMapBubbleDto
import com.pynapli.shared.network.dto.TonightSessionDto
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * State holder for the Playing Tonight map surface (PT-4). Reads the public feed + the viewer's
 * current session through [TonightRepository] and exposes immutable [PlayingTonightUiState];
 * DTOs never leak into the screen. Server stays the product authority — this only renders what
 * the feed allows (zone-only location, individual rows). Proposing/approving sessions is a later
 * slice and is not wired here.
 */
class PlayingTonightStateHolder(
    private val repository: TonightRepository,
    private val radiusMeters: Int = DEFAULT_RADIUS_METERS,
    /** "Share my night" (TRUST_AND_SAFETY_SPEC "Safety check-in"); also shown in the Safety center. */
    val safetyCheckIn: SafetyCheckInStateHolder? = null,
) {
    private val _state = MutableStateFlow(PlayingTonightUiState())
    val state: StateFlow<PlayingTonightUiState> = _state.asStateFlow()

    /** Parallel first load: the public feed and the viewer's own session at once. */
    suspend fun load() {
        _state.update { it.copy(isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter
        coroutineScope {
            val feedDeferred = async { repository.loadFeedPage(radiusMeters, intent?.serverValue, _state.value.feedFilters, _state.value.showEveryone) }
            val sessionDeferred = async { repository.loadCurrentSession() }
            val photosDeferred = async { repository.loadProfilePhotos() }
            val feedResult = feedDeferred.await()
            val sessionResult = sessionDeferred.await()
            val photosResult = photosDeferred.await()

            _state.update { current ->
                val withFeed = if (feedResult is AppResult.Success) current.withPage(feedResult.value) else current
                withFeed.copy(
                    isLoading = false,
                    currentSession =
                        when (sessionResult) {
                            is AppResult.Success -> sessionResult.value
                            is AppResult.Failure -> current.currentSession
                        },
                    // Best-effort: a photo-list failure shouldn't surface an error or block the surface.
                    photoOptions =
                        when (photosResult) {
                            is AppResult.Success -> photosResult.value
                            is AppResult.Failure -> current.photoOptions
                        },
                    errorMessage = (feedResult as? AppResult.Failure)?.error?.message,
                )
            }
        }
    }

    /** Re-query the feed for the chosen intent (null = All). Leaves the current session untouched. */
    suspend fun setIntentFilter(intent: TonightIntent?) {
        if (_state.value.intentFilter == intent) return
        _state.update { it.copy(intentFilter = intent, isLoading = true, errorMessage = null) }
        when (val result = repository.loadFeedPage(radiusMeters, intent?.serverValue, _state.value.feedFilters, _state.value.showEveryone)) {
            is AppResult.Success ->
                _state.update { it.withPage(result.value).copy(isLoading = false, errorMessage = null) }

            is AppResult.Failure ->
                _state.update { it.copy(isLoading = false, errorMessage = result.error.message) }
        }
    }

    /** Re-query the feed with new orientation/lifestyle/boundary filters. */
    suspend fun setFeedFilters(filters: TonightFeedFilters) {
        val previous = _state.value.feedFilters
        if (previous == filters) return
        _state.update { it.copy(feedFilters = filters, isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter?.serverValue
        when (val result = repository.loadFeedPage(radiusMeters, intent, filters, _state.value.showEveryone)) {
            is AppResult.Success ->
                _state.update { it.withPage(result.value).copy(isLoading = false) }
            is AppResult.Failure -> {
                // Lifestyle filters are age-gated like the Grid's (every filter is free since founder
                // decision 2, so there is no plan gate). Keep the rest of the filters but drop the gated part, so later
                // refreshes don't keep failing, and say why.
                val gated = result.error.code in TONIGHT_GATED_FILTER_CODES
                _state.update {
                    it.copy(
                        isLoading = false,
                        feedFilters = if (gated) filters.copy(lifestyleTags = emptySet()) else previous,
                        errorMessage =
                            when (result.error.code) {
                                "AGE_VERIFICATION_REQUIRED" -> "Verify your age to use lifestyle filters."
                                else -> result.error.message
                            },
                    )
                }
                if (gated) refreshSilently()
            }
        }
    }

    /**
     * T2: the "Matches you" / "Everyone" toggle. The server derives who the viewer is and does the
     * matching; this only says which of the two lists to show.
     */
    suspend fun setShowEveryone(showEveryone: Boolean) {
        if (_state.value.showEveryone == showEveryone) return
        _state.update { it.copy(showEveryone = showEveryone, isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter?.serverValue
        when (val result = repository.loadFeedPage(radiusMeters, intent, _state.value.feedFilters, showEveryone)) {
            is AppResult.Success ->
                _state.update { it.withPage(result.value).copy(isLoading = false) }
            is AppResult.Failure ->
                _state.update { it.copy(isLoading = false, errorMessage = result.error.message) }
        }
    }

    suspend fun refresh() = load()

    /** Set by the screen while it is showing, so a resume refetch only runs when someone is looking. */
    var isOnScreen: Boolean = false

    /** A quiet refetch of the feed and the viewer's own session: no spinner, keeps content on failure. */
    suspend fun refreshSilently() {
        val intent = _state.value.intentFilter
        val showEveryone = _state.value.showEveryone
        coroutineScope {
            val feedDeferred = async { repository.loadFeedPage(radiusMeters, intent?.serverValue, _state.value.feedFilters, showEveryone) }
            val sessionDeferred = async { repository.loadCurrentSession() }
            val feedResult = feedDeferred.await()
            val sessionResult = sessionDeferred.await()
            // A filter change while this was in flight wins: its own load already set the feed.
            if (_state.value.intentFilter != intent || _state.value.showEveryone != showEveryone) return@coroutineScope
            _state.update { current ->
                val withFeed = if (feedResult is AppResult.Success) current.withPage(feedResult.value) else current
                withFeed.copy(currentSession = (sessionResult as? AppResult.Success)?.value ?: current.currentSession)
            }
        }
    }

    /** Quietly refetch only the viewer's own session (the Grid's Tonight entry shows Start vs View). */
    suspend fun refreshCurrentSession() {
        val result = repository.loadCurrentSession()
        if (result is AppResult.Success) _state.update { it.copy(currentSession = result.value) }
    }

    suspend fun refreshIfOnScreen() {
        if (isOnScreen) refreshSilently()
    }

    /** End the viewer's live session; clears the floater on success. Never gated (spec). */
    suspend fun endCurrentSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        when (val result = repository.endSession(sessionId)) {
            is AppResult.Success ->
                _state.update { it.copy(currentSession = null) }

            is AppResult.Failure ->
                _state.update { it.copy(errorMessage = result.error.message) }
        }
    }

    /**
     * Quick exit (TRUST_AND_SAFETY_SPEC "Safety check-in"): for an uncomfortable moment. No
     * confirmation: the floater clears at once and the server ends whatever session the viewer is in,
     * which takes them off the feed and the map. A shared night (safety check-in) keeps running.
     */
    suspend fun quickExit() {
        val sessionId = _state.value.currentSession?.id
        _state.update { it.copy(currentSession = null, errorMessage = null) }
        val result = repository.quickExit()
        val failed =
            result is AppResult.Failure &&
                (sessionId == null || repository.endSession(sessionId) is AppResult.Failure)
        if (failed) {
            // Put the truth back rather than pretend: they are still visible.
            refreshCurrentSession()
            _state.update { it.copy(errorMessage = "Couldn't leave Playing Tonight. Check your connection and try again.") }
        } else {
            _state.update { it.copy(notice = "You're off Playing Tonight.") }
            refreshSilently()
        }
    }

    /**
     * Propose a session. Solo goes live immediately; linked-together starts `proposed` and waits
     * for the partner. Either way the result becomes the viewer's current session (drives the floater).
     */
    suspend fun propose(request: ProposeTonightSessionRequestDto) {
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.propose(request)) {
            is AppResult.Success ->
                _state.update { it.copy(isMutating = false, currentSession = result.value) }

            is AppResult.Failure -> {
                // Surface the free-tier weekly cap as a clear upgrade prompt (server is the
                // entitlement authority; ending/declining are never gated — PLAYING_TONIGHT_SPEC).
                val message =
                    if (result.error.code == "TONIGHT_WEEKLY_LIMIT_REACHED") {
                        "You've used your free Playing Tonight sessions this week. Upgrade for unlimited sessions."
                    } else {
                        result.error.message
                    }
                _state.update { it.copy(isMutating = false, errorMessage = message) }
            }
        }
    }

    /** The pending partner approves the proposed session; on success it becomes the live session. */
    suspend fun approveSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.approve(sessionId)) {
            is AppResult.Success ->
                _state.update { it.copy(isMutating = false, currentSession = result.value) }

            is AppResult.Failure ->
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    /** The pending partner declines; no public signal. Clears the floater. */
    suspend fun declineSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.decline(sessionId)) {
            is AppResult.Success ->
                _state.update { it.copy(isMutating = false, currentSession = null) }

            is AppResult.Failure ->
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    /** T1: the list/map toggle. Kept on this holder, so it is remembered while the app runs. */
    fun setViewMode(mode: TonightViewMode) {
        _state.update { it.copy(viewMode = mode) }
    }

    /** T1: a bubble (or a merged marker's bubbles) was tapped: the list shows only their sessions. */
    fun selectBubbles(keys: Set<String>) {
        val known = _state.value.bubbles.mapTo(mutableSetOf()) { it.key }
        _state.update { it.copy(selectedBubbleKeys = keys intersect known) }
    }

    fun clearBubbleSelection() {
        _state.update { it.copy(selectedBubbleKeys = emptySet()) }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    /** A safety check-in push was opened: show the safety sheet when the screen is up. */
    fun requestSafetySheet() {
        _state.update { it.copy(safetySheetRequested = true) }
    }

    fun consumeSafetySheetRequest() {
        _state.update { it.copy(safetySheetRequested = false) }
    }

    /**
     * Re-read only the viewer's own session, quietly. Playing Tonight has no realtime channel, so
     * while a together session is waiting on the partner or live with them, the screen calls this
     * on a timer to notice an approval, a decline or the partner ending it.
     */
    suspend fun refreshSession() {
        val before = _state.value.currentSession ?: return
        val result = repository.loadCurrentSession()
        if (result !is AppResult.Success) return
        val after = result.value
        val notice =
            when {
                after != null && before.isProposed && after.status == "active" -> "Your partner joined. You're live together."
                // T2: approved before the planned start.
                after != null && before.isProposed && after.isScheduled -> "Your partner joined. You're set for later tonight."
                after != null && before.isScheduled && after.status == "active" -> "You're live on Playing Tonight."
                after == null && before.isProposed -> "Your partner can't join tonight."
                after == null && before.status == "active" && before.mode == "together" -> "Tonight's session has ended."
                else -> null
            }
        _state.update { it.copy(currentSession = after, notice = notice ?: it.notice) }
    }

    /** A together session where the next move may be the partner's: worth re-checking. */
    fun shouldWatchPartner(viewerUserId: String?): Boolean {
        val session = _state.value.currentSession ?: return false
        if (session.mode != "together") return false
        return (session.isProposed && !session.pendingApprovalFor(viewerUserId)) || session.status == "active" || session.isScheduled
    }

    companion object {
        const val DEFAULT_RADIUS_METERS = 50_000
    }
}

/**
 * A fresh feed page in place: rows and bubbles swap together, and a tapped bubble that is gone (its
 * sessions ended, or a filter dropped them) stops narrowing the list.
 */
private fun PlayingTonightUiState.withPage(page: TonightFeedPageUi): PlayingTonightUiState {
    val keys = page.bubbles.mapTo(mutableSetOf()) { it.key }
    return copy(
        feedItems = page.items,
        bubbles = page.bubbles,
        selectedBubbleKeys = selectedBubbleKeys intersect keys,
        viewerPhotoVerified = page.viewerPhotoVerified,
        everyoneWouldShowMore = page.everyoneWouldShowMore,
    )
}

/** Repository seam so tests can use a fake without the Ktor client. */
interface TonightRepository {
    suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>>

    /** Filtered feed; defaults to the unfiltered call so simple fakes need not implement it. */
    suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<List<TonightFeedItemUi>> = loadFeed(radiusMeters, intent)

    /** T1: the filtered feed with its map bubbles; defaults to the rows alone (no bubbles) for fakes. */
    suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<TonightFeedPageUi> =
        when (val result = loadFeed(radiusMeters, intent, filters)) {
            is AppResult.Success -> AppResult.Success(TonightFeedPageUi(items = result.value))
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    /** T2: "Matches you" ([showEveryone] false) or "Everyone"; defaults to the call above for fakes. */
    suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
        showEveryone: Boolean,
    ): AppResult<TonightFeedPageUi> = loadFeedPage(radiusMeters, intent, filters)

    suspend fun loadCurrentSession(): AppResult<TonightSessionUi?>

    /** The viewer's approved profile photos, offered as optional session photos. */
    suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>>

    suspend fun propose(request: ProposeTonightSessionRequestDto): AppResult<TonightSessionUi>

    suspend fun approve(sessionId: String): AppResult<TonightSessionUi>

    suspend fun decline(sessionId: String): AppResult<TonightSessionUi>

    suspend fun endSession(sessionId: String): AppResult<TonightSessionUi>

    /** Quick exit: ends whatever session the viewer is in. Defaults to unsupported for simple fakes. */
    suspend fun quickExit(): AppResult<Unit> = AppResult.Failure(AppError(code = "UNSUPPORTED", message = "Quick exit isn't available here."))
}

private val TONIGHT_GATED_FILTER_CODES = setOf("AGE_VERIFICATION_REQUIRED")

class ApiTonightRepository(
    private val apiClient: PynapliApiClient,
) : TonightRepository {
    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>> = loadFeed(radiusMeters, intent, TonightFeedFilters())

    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<List<TonightFeedItemUi>> =
        when (val result = apiClient.getTonightFeed(radiusMeters, intent, filters.toDto())) {
            is AppResult.Success -> AppResult.Success(result.value.items.map { it.toUi() })
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<TonightFeedPageUi> = loadFeedPage(radiusMeters, intent, filters, showEveryone = false)

    override suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
        showEveryone: Boolean,
    ): AppResult<TonightFeedPageUi> =
        when (val result = apiClient.getTonightFeed(radiusMeters, intent, filters.toDto(), showEveryone)) {
            is AppResult.Success ->
                AppResult.Success(
                    TonightFeedPageUi(
                        items = result.value.items.map { it.toUi() },
                        bubbles = result.value.bubbles.map { it.toUi() },
                        viewerPhotoVerified = result.value.viewerPhotoVerified,
                        everyoneWouldShowMore = result.value.everyoneWouldShowMore,
                    ),
                )
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun loadCurrentSession(): AppResult<TonightSessionUi?> =
        when (val result = apiClient.getCurrentTonightSession()) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>> =
        when (val result = apiClient.listMediaAlbum("profile")) {
            is AppResult.Success ->
                AppResult.Success(
                    result.value.items
                        .map { it.mediaAsset }
                        .filter { it.processingStatus == "ready" && it.moderationStatus == "approved" }
                        .map { asset ->
                            TonightPhotoOptionUi(
                                assetId = asset.mediaAssetId,
                                thumbnailUrl = asset.contentUrl ?: apiClient.mediaAssetContentUrl(asset.mediaAssetId),
                            )
                        },
                )
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun propose(request: ProposeTonightSessionRequestDto): AppResult<TonightSessionUi> =
        when (val result = apiClient.proposeTonightSession(request)) {
            is AppResult.Success -> AppResult.Success(result.value.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun approve(sessionId: String): AppResult<TonightSessionUi> =
        when (val result = apiClient.approveTonightSession(sessionId)) {
            is AppResult.Success -> AppResult.Success(result.value.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun decline(sessionId: String): AppResult<TonightSessionUi> =
        when (val result = apiClient.declineTonightSession(sessionId)) {
            is AppResult.Success -> AppResult.Success(result.value.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun endSession(sessionId: String): AppResult<TonightSessionUi> =
        when (val result = apiClient.endTonightSession(sessionId)) {
            is AppResult.Success -> AppResult.Success(result.value.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun quickExit(): AppResult<Unit> =
        when (val result = apiClient.quickExitTonight()) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> AppResult.Failure(result.error)
        }
}

internal fun TonightFeedItemDto.toUi(): TonightFeedItemUi =
    TonightFeedItemUi(
        sessionId = sessionId,
        userId = person.userId,
        displayName = person.displayName,
        thumbnailUrl = person.thumbnailUrl,
        online = person.online,
        intent = TonightIntent.fromServer(intent),
        intentRaw = intent,
        hostMode = hostMode,
        note = note,
        photoUrl = photoUrl,
        distanceLabel = person.distanceLabel,
        distanceMeters = person.distanceMeters,
        zoneKey = person.zoneKey,
        linkedPartner =
            linkedPartner?.let {
                TonightLinkedPartnerUi(
                    userId = it.userId,
                    displayName = it.displayName,
                    thumbnailUrl = it.thumbnailUrl,
                    online = it.online,
                )
            },
        bubbleKey = bubbleKey,
        startsAt = startsAt,
    )

internal fun TonightMapBubbleDto.toUi(): TonightBubbleUi =
    TonightBubbleUi(
        key = bubbleKey,
        latitude = latitude,
        longitude = longitude,
        count = count,
        thumbnailUrls = thumbnails.map { it.url },
        sessionIds = sessionIds,
        placeLabel = placeLabel,
    )

internal fun TonightSessionDto.toUi(): TonightSessionUi =
    TonightSessionUi(
        id = id,
        mode = mode,
        intent = TonightIntent.fromServer(intent),
        intentRaw = intent,
        hostMode = hostMode,
        status = status,
        expiresAt = expiresAt,
        participants =
            participants.map {
                TonightParticipantUi(
                    userId = it.userId,
                    displayName = it.displayName,
                    role = it.role,
                    approvalStatus = it.approvalStatus,
                )
            },
        locationPrecision = locationPrecision,
        startsAt = startsAt,
        lookingFor = lookingFor,
        verifiedOnly = verifiedOnly,
    )
