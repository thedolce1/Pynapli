package com.pynapli.app.tonight

import com.pynapli.app.conversation.newMessageIdempotencyKey
import com.pynapli.app.safetycheckin.SafetyCheckInStateHolder
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.TonightCheckInDto
import com.pynapli.shared.network.dto.TonightCheckInRequestDto
import com.pynapli.shared.network.dto.TonightFeedItemDto
import com.pynapli.shared.network.dto.TonightMapBubbleDto
import com.pynapli.shared.network.dto.TonightSessionDto
import com.pynapli.shared.network.dto.TonightVenueDto
import com.pynapli.shared.network.dto.UpdateTonightCheckInRequestDto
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
    /**
     * T4c location heartbeat switch ([com.pynapli.app.location.LocationStateHolder.setCheckInHeartbeat]):
     * told `true` while the viewer's session holds a venue check-in (pending or live), `false` otherwise.
     */
    private val locationHeartbeat: (Boolean) -> Unit = {},
    /** Whether Travel mode is on, so a stale-location refusal can say that check-in needs it off. */
    private val isTravelling: () -> Boolean = { false },
    /** A fresh place-search session token for "Suggest a venue" (random, never stored). */
    private val placeSessionToken: () -> String = { newMessageIdempotencyKey() },
) {
    private val _state = MutableStateFlow(PlayingTonightUiState())
    val state: StateFlow<PlayingTonightUiState> = _state.asStateFlow()

    private var placeSession: String? = null

    /**
     * Every state write goes through here, so the location heartbeat follows the check-in from one
     * place (checking in, a partner's approval, check-out, quick exit, session end, a refetch that no
     * longer has it) and the "Here now" roster never outlives the check-in it was read for.
     */
    private inline fun updateState(transform: (PlayingTonightUiState) -> PlayingTonightUiState) {
        _state.update { current ->
            val next = transform(current)
            if (next.currentSession?.checkIn == null && (next.venue.roster.isNotEmpty() || next.venue.rosterLoaded)) {
                next.copy(venue = next.venue.copy(roster = emptyList(), rosterLoaded = false, rosterMessage = null))
            } else {
                next
            }
        }
        locationHeartbeat(heartbeatWanted())
    }

    // The venue picker or the check-in confirmation is on screen (set by the screen).
    private var venueFlowOpen = false

    private fun heartbeatWanted(): Boolean = venueFlowOpen || _state.value.currentSession?.checkIn != null

    /**
     * The screen opened or closed the venue picker / check-in confirmation. While either is open the
     * location heartbeat runs too: checking in needs a location reported in the last 10 minutes, and a
     * member sitting still in the venue would otherwise never send one (the usual 250 m gate).
     */
    fun setVenueFlowOpen(open: Boolean) {
        venueFlowOpen = open
        locationHeartbeat(heartbeatWanted())
    }

    /** Signed out: forget the previous account's session, check-in, venues and roster. */
    fun clearForSignOut() {
        placeSession = null
        venueFlowOpen = false
        _state.value = PlayingTonightUiState()
        locationHeartbeat(false)
    }

    /** Parallel first load: the public feed and the viewer's own session at once. */
    suspend fun load() {
        updateState { it.copy(isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter
        coroutineScope {
            val feedDeferred = async { repository.loadFeedPage(radiusMeters, intent?.serverValue, _state.value.feedFilters, _state.value.showEveryone) }
            val sessionDeferred = async { repository.loadCurrentSession() }
            val photosDeferred = async { repository.loadProfilePhotos() }
            val feedResult = feedDeferred.await()
            val sessionResult = sessionDeferred.await()
            val photosResult = photosDeferred.await()

            updateState { current ->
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
        updateState { it.copy(intentFilter = intent, isLoading = true, errorMessage = null) }
        when (val result = repository.loadFeedPage(radiusMeters, intent?.serverValue, _state.value.feedFilters, _state.value.showEveryone)) {
            is AppResult.Success ->
                updateState { it.withPage(result.value).copy(isLoading = false, errorMessage = null) }

            is AppResult.Failure ->
                updateState { it.copy(isLoading = false, errorMessage = result.error.message) }
        }
    }

    /** Re-query the feed with new orientation/lifestyle/boundary filters. */
    suspend fun setFeedFilters(filters: TonightFeedFilters) {
        val previous = _state.value.feedFilters
        if (previous == filters) return
        updateState { it.copy(feedFilters = filters, isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter?.serverValue
        when (val result = repository.loadFeedPage(radiusMeters, intent, filters, _state.value.showEveryone)) {
            is AppResult.Success ->
                updateState { it.withPage(result.value).copy(isLoading = false) }
            is AppResult.Failure -> {
                // Lifestyle filters are age-gated like the Grid's (every filter is free since founder
                // decision 2, so there is no plan gate). Keep the rest of the filters but drop the gated part, so later
                // refreshes don't keep failing, and say why.
                val gated = result.error.code in TONIGHT_GATED_FILTER_CODES
                updateState {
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
        updateState { it.copy(showEveryone = showEveryone, isLoading = true, errorMessage = null) }
        val intent = _state.value.intentFilter?.serverValue
        when (val result = repository.loadFeedPage(radiusMeters, intent, _state.value.feedFilters, showEveryone)) {
            is AppResult.Success ->
                updateState { it.withPage(result.value).copy(isLoading = false) }
            is AppResult.Failure ->
                updateState { it.copy(isLoading = false, errorMessage = result.error.message) }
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
            updateState { current ->
                val withFeed = if (feedResult is AppResult.Success) current.withPage(feedResult.value) else current
                withFeed.copy(currentSession = (sessionResult as? AppResult.Success)?.value ?: current.currentSession)
            }
        }
    }

    /**
     * Quietly refetch only the viewer's own session (the Grid's Tonight entry shows Start vs View).
     * True when the server answered, so a caller knows whether the state now reflects the server.
     */
    suspend fun refreshCurrentSession(): Boolean {
        val result = repository.loadCurrentSession()
        if (result is AppResult.Success) updateState { it.copy(currentSession = result.value) }
        return result is AppResult.Success
    }

    suspend fun refreshIfOnScreen() {
        if (isOnScreen) refreshSilently()
    }

    /** End the viewer's live session; clears the floater on success. Never gated (spec). */
    suspend fun endCurrentSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        when (val result = repository.endSession(sessionId)) {
            is AppResult.Success ->
                updateState { it.copy(currentSession = null, venue = TonightVenueState()) }

            is AppResult.Failure ->
                updateState { it.copy(errorMessage = result.error.message) }
        }
    }

    /**
     * Quick exit (TRUST_AND_SAFETY_SPEC "Safety check-in"): for an uncomfortable moment. No
     * confirmation: the floater clears at once and the server ends whatever session the viewer is in,
     * which takes them off the feed and the map. A shared night (safety check-in) keeps running.
     */
    suspend fun quickExit() {
        val sessionId = _state.value.currentSession?.id
        // The check-in, the roster and the venue list go with it (the server deletes the check-in).
        updateState { it.copy(currentSession = null, errorMessage = null, venue = TonightVenueState()) }
        val result = repository.quickExit()
        val failed =
            result is AppResult.Failure &&
                (sessionId == null || repository.endSession(sessionId) is AppResult.Failure)
        if (failed) {
            // Put the truth back rather than pretend: they are still visible.
            refreshCurrentSession()
            updateState { it.copy(errorMessage = "Couldn't leave Playing Tonight. Check your connection and try again.") }
        } else {
            updateState { it.copy(notice = "You're off Playing Tonight.") }
            refreshSilently()
        }
    }

    /**
     * Propose a session. Solo goes live immediately; linked-together starts `proposed` and waits
     * for the partner. Either way the result becomes the viewer's current session (drives the floater).
     */
    suspend fun propose(request: ProposeTonightSessionRequestDto) {
        updateState { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.propose(request)) {
            is AppResult.Success ->
                updateState { it.copy(isMutating = false, currentSession = result.value) }

            is AppResult.Failure -> {
                // Surface the free-tier weekly cap as a clear upgrade prompt (server is the
                // entitlement authority; ending/declining are never gated — PLAYING_TONIGHT_SPEC).
                val message =
                    if (result.error.code == "TONIGHT_WEEKLY_LIMIT_REACHED") {
                        "You've used your free Playing Tonight sessions this week. Upgrade for unlimited sessions."
                    } else {
                        result.error.message
                    }
                updateState { it.copy(isMutating = false, errorMessage = message) }
            }
        }
    }

    /** The pending partner approves the proposed session; on success it becomes the live session. */
    suspend fun approveSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        updateState { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.approve(sessionId)) {
            is AppResult.Success ->
                updateState { it.copy(isMutating = false, currentSession = result.value) }

            is AppResult.Failure ->
                updateState { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    /** The pending partner declines; no public signal. Clears the floater. */
    suspend fun declineSession() {
        val sessionId = _state.value.currentSession?.id ?: return
        updateState { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.decline(sessionId)) {
            is AppResult.Success ->
                updateState { it.copy(isMutating = false, currentSession = null) }

            is AppResult.Failure ->
                updateState { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    /** T1: the list/map toggle. Kept on this holder, so it is remembered while the app runs. */
    fun setViewMode(mode: TonightViewMode) {
        updateState { it.copy(viewMode = mode) }
    }

    /** T1: a bubble (or a merged marker's bubbles) was tapped: the list shows only their sessions. */
    fun selectBubbles(keys: Set<String>) {
        val known = _state.value.bubbles.mapTo(mutableSetOf()) { it.key }
        updateState { it.copy(selectedBubbleKeys = keys intersect known) }
    }

    fun clearBubbleSelection() {
        updateState { it.copy(selectedBubbleKeys = emptySet()) }
    }

    fun clearError() {
        updateState { it.copy(errorMessage = null) }
    }

    fun clearNotice() {
        updateState { it.copy(notice = null) }
    }

    /** A safety check-in push was opened: show the safety sheet when the screen is up. */
    fun requestSafetySheet() {
        updateState { it.copy(safetySheetRequested = true) }
    }

    fun consumeSafetySheetRequest() {
        updateState { it.copy(safetySheetRequested = false) }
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
                // T4c: the partner answered a check-in this viewer proposed. Never names the venue.
                before.checkIn?.isPendingPartner == true && before.checkIn?.needsYourApproval == false && after?.checkIn?.status == "live" ->
                    "Your partner approved. You're checked in."
                before.checkIn?.isPendingPartner == true && after != null && after.checkIn == null ->
                    "Tonight's session is staying as it was."
                else -> null
            }
        updateState { it.copy(currentSession = after, notice = notice ?: it.notice) }
    }

    /** A together session where the next move may be the partner's: worth re-checking. */
    fun shouldWatchPartner(viewerUserId: String?): Boolean {
        val session = _state.value.currentSession ?: return false
        if (session.mode != "together") return false
        return (session.isProposed && !session.pendingApprovalFor(viewerUserId)) || session.status == "active" || session.isScheduled
    }

    // ── T4c venue check-in ───────────────────────────────────────────────────

    /** The venue picker opened: the active venues near the viewer's own cell, with the licence line. */
    suspend fun loadVenues() {
        updateState { it.copy(venue = it.venue.copy(venuesLoading = true, message = null, verificationRequired = false, reportedClosed = emptySet())) }
        when (val result = repository.nearbyVenues()) {
            is AppResult.Success ->
                updateState {
                    it.copy(
                        venue =
                            it.venue.copy(
                                venues = result.value.items,
                                attribution = result.value.attribution,
                                venuesLoading = false,
                                venuesLoaded = true,
                            ),
                    )
                }
            is AppResult.Failure ->
                updateState {
                    it.copy(
                        venue =
                            it.venue.copy(
                                venuesLoading = false,
                                venuesLoaded = true,
                                message = "Couldn't load venues near you. Check your connection and try again.",
                            ),
                    )
                }
        }
    }

    /**
     * Checks the viewer's live session in at [venueId], seen by others there only after [delay]
     * (`TonightCheckInDelays`). True when the server accepted it (a together session then waits for the
     * partner). A refusal becomes honest copy in the sheet; the server decides every rule.
     */
    suspend fun checkIn(
        venueId: String,
        delay: String,
    ): Boolean {
        // A synchronous guard: a second tap in the same frame never sends a second request.
        if (_state.value.venue.isSubmitting) return false
        updateState { it.copy(venue = it.venue.copy(isSubmitting = true, message = null, verificationRequired = false)) }
        return when (val result = repository.checkIn(venueId, delay)) {
            is AppResult.Success -> {
                updateState { it.copy(currentSession = result.value, venue = it.venue.copy(isSubmitting = false)) }
                true
            }
            is AppResult.Failure -> {
                onCheckInRefused(result.error.code)
                false
            }
        }
    }

    /** The partner approves a check-in the other partner proposed (same gates, judged on them). */
    suspend fun approveCheckIn(): Boolean {
        if (_state.value.venue.isSubmitting) return false
        updateState { it.copy(venue = it.venue.copy(isSubmitting = true, message = null, verificationRequired = false)) }
        return when (val result = repository.approveCheckIn()) {
            is AppResult.Success -> {
                updateState { it.copy(currentSession = result.value, venue = it.venue.copy(isSubmitting = false)) }
                true
            }
            is AppResult.Failure -> {
                onCheckInRefused(result.error.code)
                // Approve is tapped on the floater, so the refusal is said there too (no venue in it).
                updateState { it.copy(errorMessage = it.venue.message) }
                false
            }
        }
    }

    /** The partner declines a proposed check-in; it is deleted and the session stays as it was. */
    suspend fun declineCheckIn() {
        if (_state.value.venue.isSubmitting) return
        updateState { it.copy(venue = it.venue.copy(isSubmitting = true, message = null)) }
        when (val result = repository.declineCheckIn()) {
            is AppResult.Success ->
                updateState { it.copy(currentSession = result.value, venue = it.venue.copy(isSubmitting = false)) }
            is AppResult.Failure -> {
                updateState { it.copy(venue = it.venue.copy(isSubmitting = false)) }
                refreshCurrentSession()
                if (_state.value.currentSession?.checkIn != null) {
                    updateState { it.copy(errorMessage = "Couldn't answer that. Check your connection and try again.") }
                }
            }
        }
    }

    /**
     * One tap, no confirmation: the check-in leaves the screen at once and the server deletes it.
     * Either partner may do it. If the server can't be reached, the truth is put back.
     */
    suspend fun checkOut() {
        val before = _state.value.currentSession ?: return
        if (before.checkIn == null) return
        updateState { state -> state.copy(currentSession = state.currentSession?.copy(checkIn = null)) }
        when (val result = repository.checkOut()) {
            is AppResult.Success -> updateState { it.copy(currentSession = result.value) }
            is AppResult.Failure -> {
                // Unreachable server: unless a refetch proves otherwise, they are still checked in, so put
                // the check-in back (with its Check out button) rather than pretend it ended.
                if (!refreshCurrentSession()) updateState { it.copy(currentSession = before) }
                if (_state.value.currentSession?.checkIn != null) {
                    updateState { it.copy(errorMessage = "Couldn't check out. Check your connection and try again.") }
                }
            }
        }
    }

    /** The safety sheet's "Share the venue with my partner" switch (off by default). */
    suspend fun setShareVenueWithPartner(share: Boolean) {
        val beforeSession = _state.value.currentSession ?: return
        val before = beforeSession.checkIn ?: return
        if (before.shareVenueWithPartner == share) return
        updateState { state ->
            val session = state.currentSession
            state.copy(currentSession = session?.copy(checkIn = session.checkIn?.copy(shareVenueWithPartner = share)))
        }
        when (val result = repository.updateCheckInShare(share)) {
            is AppResult.Success -> updateState { it.copy(currentSession = result.value) }
            is AppResult.Failure -> {
                // The switch must never show "off" while the server still shares the venue.
                if (!refreshCurrentSession()) updateState { it.copy(currentSession = beforeSession) }
                updateState { it.copy(errorMessage = "Couldn't change that. Check your connection and try again.") }
            }
        }
    }

    /**
     * "Here now": the other verified members checked in at the viewer's venue, past their delay. Read
     * when the sheet opens or the member refreshes it (the server allows 60 an hour; never polled).
     */
    suspend fun loadRoster() {
        val venueId =
            _state.value.currentSession
                ?.checkIn
                ?.venueId ?: return
        updateState { it.copy(venue = it.venue.copy(rosterLoading = true, rosterMessage = null)) }
        val result = repository.venueRoster(venueId)
        // Checked out (or moved on) while this was in flight: the answer is for a check-in that is gone.
        if (_state.value.currentSession
                ?.checkIn
                ?.venueId != venueId
        ) {
            updateState { it.copy(venue = it.venue.copy(rosterLoading = false)) }
            return
        }
        when (result) {
            is AppResult.Success ->
                updateState { it.copy(venue = it.venue.copy(roster = result.value, rosterLoading = false, rosterLoaded = true)) }
            is AppResult.Failure ->
                updateState {
                    it.copy(
                        venue =
                            it.venue.copy(
                                rosterLoading = false,
                                rosterLoaded = true,
                                rosterMessage =
                                    if (result.error.code == "RATE_LIMITED") {
                                        "You've looked a lot this hour. Try again later."
                                    } else {
                                        "Couldn't load who's here. Check your connection and try again."
                                    },
                            ),
                    )
                }
        }
    }

    /** "Report closed": no confirmation, the same neutral thanks for a first report and a repeat. */
    suspend fun reportVenueClosed(venueId: String) {
        val result = repository.reportVenueClosed(venueId)
        val code = (result as? AppResult.Failure)?.error?.code
        val received = code == null || code == "TONIGHT_VENUE_NOT_FOUND"
        updateState {
            it.copy(
                venue =
                    it.venue.copy(
                        reportedClosed = if (received) it.venue.reportedClosed + venueId else it.venue.reportedClosed,
                        message =
                            when {
                                received -> "Thanks. We'll take a look."
                                code == "RATE_LIMITED" -> "You've sent a lot of reports today. Try again tomorrow."
                                else -> "Couldn't send that. Check your connection and try again."
                            },
                    ),
            )
        }
    }

    /** "Suggest a venue": the city through the place search (no coordinates are kept or sent). */
    suspend fun searchSuggestCities(query: String) {
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            updateState { it.copy(venue = it.venue.copy(placeOptions = emptyList(), placeSearching = false)) }
            return
        }
        val session = placeSession ?: placeSessionToken().also { placeSession = it }
        updateState { it.copy(venue = it.venue.copy(placeSearching = true)) }
        when (val result = repository.searchPlaces(trimmed, session)) {
            is AppResult.Success ->
                updateState {
                    it.copy(venue = it.venue.copy(placeOptions = result.value.items, placeAttribution = result.value.attribution, placeSearching = false))
                }
            is AppResult.Failure ->
                updateState { it.copy(venue = it.venue.copy(placeOptions = emptyList(), placeSearching = false)) }
        }
    }

    /** Sends a suggestion for an admin to review; true when it was received. */
    suspend fun suggestVenue(
        name: String,
        cityPlaceId: String,
        kind: String,
        website: String?,
        note: String?,
    ): Boolean {
        updateState { it.copy(venue = it.venue.copy(isSubmitting = true, message = null)) }
        val request =
            SuggestTonightVenueRequestDto(
                name = name.trim(),
                cityPlaceId = cityPlaceId,
                kind = kind,
                website = website?.trim()?.ifEmpty { null },
                note = note?.trim()?.ifEmpty { null },
            )
        val result = repository.suggestVenue(request)
        val code = (result as? AppResult.Failure)?.error?.code
        if (code == null) placeSession = null
        updateState {
            it.copy(
                venue =
                    it.venue.copy(
                        isSubmitting = false,
                        placeOptions = if (code == null) emptyList() else it.venue.placeOptions,
                        message =
                            when (code) {
                                null -> "Thanks. We'll check it before it's listed."
                                "INVALID_TONIGHT_VENUE_SUGGESTION" ->
                                    "We couldn't add that. Check the name and website (no map links or coordinates)."
                                "RATE_LIMITED" -> "You've suggested a lot today. Try again tomorrow."
                                else -> "Couldn't send that. Check your connection and try again."
                            },
                    ),
            )
        }
        return code == null
    }

    fun clearVenueMessage() {
        updateState { it.copy(venue = it.venue.copy(message = null, verificationRequired = false)) }
    }

    /** A check-in or approval refused: honest copy, and a refetch where our view of the session is stale. */
    private suspend fun onCheckInRefused(code: String) {
        val travelling = isTravelling()
        updateState {
            it.copy(
                venue =
                    it.venue.copy(
                        isSubmitting = false,
                        message = tonightCheckInErrorCopy(code, travelling = travelling),
                        verificationRequired = code == "TONIGHT_CHECK_IN_VERIFICATION_REQUIRED",
                    ),
            )
        }
        if (code in TONIGHT_CHECK_IN_REFETCH_CODES) refreshCurrentSession()
    }

    companion object {
        const val DEFAULT_RADIUS_METERS = 50_000
    }
}

/**
 * Tonight T4c: the copy for a refused check-in or approval (API_CONTRACT_SPEC "Tonight venue
 * check-in"). Never the server's message, so nothing about a venue can reach the screen through it.
 */
internal fun tonightCheckInErrorCopy(
    code: String,
    travelling: Boolean,
): String =
    when (code) {
        "TONIGHT_CHECK_IN_LOCATION_STALE" ->
            "We're still updating your location. Try again in a few minutes." +
                if (travelling) " Check-in isn't available while Travel is on." else ""
        "TONIGHT_VENUE_TOO_FAR" -> "You need to be at the venue to check in."
        "TONIGHT_CHECK_IN_VERIFICATION_REQUIRED" -> "Verify your photo to check in at a venue."
        // The 30-minute gap between check-ins, then the daily limit (6): different codes, honest copy.
        "TONIGHT_CHECK_IN_COOLDOWN" -> "You checked in recently. Try again a little later."
        "RATE_LIMITED" -> "You've checked in a lot today. Try again tomorrow."
        "TONIGHT_CHECK_IN_UNAVAILABLE", "RISK_RESTRICTED" -> "Check-in isn't available right now (incognito or account limits)."
        "TONIGHT_CHECK_IN_NO_LIVE_SESSION" -> "You can check in while your session is live."
        "TONIGHT_CHECK_IN_ALREADY_ACTIVE" -> "You're already checked in tonight."
        "TONIGHT_VENUE_NOT_FOUND" -> "That venue isn't listed any more."
        "TONIGHT_CHECK_IN_NOT_FOUND" -> "There's nothing waiting for your answer any more."
        else -> "Couldn't check in. Check your connection and try again."
    }

private val TONIGHT_CHECK_IN_REFETCH_CODES =
    setOf("TONIGHT_CHECK_IN_NO_LIVE_SESSION", "TONIGHT_CHECK_IN_ALREADY_ACTIVE", "TONIGHT_CHECK_IN_NOT_FOUND", "TONIGHT_VENUE_NOT_FOUND")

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

    // T4c venue check-in. Each defaults to unsupported so simple fakes need not implement it.

    suspend fun nearbyVenues(): AppResult<TonightVenueListUi> = venuesUnsupported()

    /** The viewer's session after checking in (null when they have none any more). */
    suspend fun checkIn(
        venueId: String,
        delay: String,
    ): AppResult<TonightSessionUi?> = venuesUnsupported()

    suspend fun checkOut(): AppResult<TonightSessionUi?> = venuesUnsupported()

    suspend fun approveCheckIn(): AppResult<TonightSessionUi?> = venuesUnsupported()

    suspend fun declineCheckIn(): AppResult<TonightSessionUi?> = venuesUnsupported()

    suspend fun updateCheckInShare(shareVenueWithPartner: Boolean): AppResult<TonightSessionUi?> = venuesUnsupported()

    /** "Here now" rows: no distance, zone or bubble on any of them. */
    suspend fun venueRoster(venueId: String): AppResult<List<TonightFeedItemUi>> = venuesUnsupported()

    suspend fun reportVenueClosed(venueId: String): AppResult<Unit> = venuesUnsupported()

    suspend fun suggestVenue(request: SuggestTonightVenueRequestDto): AppResult<Unit> = venuesUnsupported()

    /** City suggestions for "Suggest a venue", with the place data's licence line. */
    suspend fun searchPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<TonightPlaceSearchUi> = venuesUnsupported()
}

/** One page of city suggestions for "Suggest a venue". */
data class TonightPlaceSearchUi(
    val items: List<TonightPlaceOptionUi>,
    val attribution: String?,
)

private fun venuesUnsupported(): AppResult.Failure = AppResult.Failure(AppError(code = "UNSUPPORTED", message = "Venues aren't available here."))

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

    override suspend fun nearbyVenues(): AppResult<TonightVenueListUi> =
        when (val result = apiClient.nearbyTonightVenues()) {
            is AppResult.Success -> AppResult.Success(TonightVenueListUi(items = result.value.items.map { it.toUi() }, attribution = result.value.attribution))
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun checkIn(
        venueId: String,
        delay: String,
    ): AppResult<TonightSessionUi?> =
        when (val result = apiClient.checkInTonightVenue(TonightCheckInRequestDto(venueId = venueId, delay = delay))) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun checkOut(): AppResult<TonightSessionUi?> =
        when (val result = apiClient.checkOutTonightVenue()) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun approveCheckIn(): AppResult<TonightSessionUi?> =
        when (val result = apiClient.approveTonightCheckIn()) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun declineCheckIn(): AppResult<TonightSessionUi?> =
        when (val result = apiClient.declineTonightCheckIn()) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun updateCheckInShare(shareVenueWithPartner: Boolean): AppResult<TonightSessionUi?> =
        when (val result = apiClient.updateTonightCheckIn(UpdateTonightCheckInRequestDto(shareVenueWithPartner = shareVenueWithPartner))) {
            is AppResult.Success -> AppResult.Success(result.value.session?.toUi())
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun venueRoster(venueId: String): AppResult<List<TonightFeedItemUi>> =
        when (val result = apiClient.tonightVenueRoster(venueId)) {
            is AppResult.Success -> AppResult.Success(result.value.items.map { it.toUi() })
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun reportVenueClosed(venueId: String): AppResult<Unit> =
        when (val result = apiClient.reportTonightVenueClosed(venueId)) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun suggestVenue(request: SuggestTonightVenueRequestDto): AppResult<Unit> =
        when (val result = apiClient.suggestTonightVenue(request)) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> AppResult.Failure(result.error)
        }

    override suspend fun searchPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<TonightPlaceSearchUi> =
        when (val result = apiClient.searchMapPlaces(query, sessionToken)) {
            is AppResult.Success ->
                AppResult.Success(
                    TonightPlaceSearchUi(
                        items = result.value.items.map { TonightPlaceOptionUi(placeId = it.placeId, primaryText = it.primaryText, secondaryText = it.secondaryText) },
                        attribution = result.value.attribution,
                    ),
                )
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
                    age = it.age,
                    gender = it.gender,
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
        checkIn = checkIn?.toUi(),
    )

internal fun TonightCheckInDto.toUi(): TonightCheckInUi =
    TonightCheckInUi(
        venueId = venueId,
        venueName = venueName,
        venueCityName = venueCityName,
        status = status,
        visibleFrom = visibleFrom,
        hardExpiresAt = hardExpiresAt,
        shareVenueWithPartner = shareVenueWithPartner,
        needsYourApproval = needsYourApproval,
    )

internal fun TonightVenueDto.toUi(): TonightVenueUi =
    TonightVenueUi(
        venueId = venueId,
        name = name,
        kind = kind,
        cityName = cityName,
        distanceLabel = distanceLabel,
        distanceBucketMeters = distanceBucketMeters,
        crowd = crowd,
    )
