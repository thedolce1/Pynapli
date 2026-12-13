package com.pynapli.app.swipe

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.grid.profileLinkActionFor
import com.pynapli.app.grid.toUi
import com.pynapli.app.match.MatchCelebrationScreen
import com.pynapli.app.match.MatchCelebrationUi
import com.pynapli.app.profile.ProfileDetailActionMode
import com.pynapli.app.profile.ProfileDetailSheet
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.app.store.StorePaywallFocus
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.profile.ProfileTagSet
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.launch

@Composable
fun SwipeScreen(
    stateHolder: SwipeStateHolder,
    profileDetailStateHolder: ProfileDetailStateHolder,
    conversationStateHolder: ConversationStateHolder,
    viewerUserId: String?,
    distanceUnit: String = AppSettings.UNIT_METRIC,
    matchNotificationsEnabled: Boolean = true,
    notificationDetail: String = AppSettings.NOTIFICATION_DISCREET,
    // Opens the plans/store sheet on the section this paywall sells.
    onOpenStore: (StorePaywallFocus) -> Unit = {},
    onOpenAgeVerification: () -> Unit = {},
    // Age verified: false hides the Lifestyle tags in the filter sheet.
    lifestyleFiltersAllowed: Boolean = true,
    onOpenPsync: (() -> Unit)? = null,
    savedSwipeFilterStateHolder: SavedSwipeFilterStateHolder? = null,
    travelLocationStateHolder: com.pynapli.app.location.TravelLocationStateHolder? = null,
    modifier: Modifier = Modifier,
    profileLinksStateHolder: com.pynapli.app.profilelink.ProfileLinksStateHolder? = null,
    // The app-wide match moment is over the deck.
    deckCovered: Boolean = false,
    // S2-4b: the viewer's own saved tags (the Profile Hub's loaded profile), for "In common" on cards.
    viewerTags: ProfileTagSet? = null,
    // S2-6b entry points: Likes You (unseen-like count), the shared Boost control, the Grid, and the
    // empty deck's Boost suggestion (non-null only while a Boost is ready to spend).
    likesYouCount: Int = 0,
    // AC-2 badges: a capped plan's heart shows a dot, never a number (no count of gated likers).
    likesYouDotOnly: Boolean = false,
    onOpenLikesYou: (() -> Unit)? = null,
    boostControl: (@Composable () -> Unit)? = null,
    onBrowseGrid: (() -> Unit)? = null,
    onUseBoost: (() -> Unit)? = null,
    // LOC-1: Swipe's location-required deck reuses the Grid's prompt and share button.
    locationState: com.pynapli.app.location.LocationUiState =
        com.pynapli.app.location
            .LocationUiState(),
    onUseCurrentLocation: (() -> Unit)? = null,
) {
    val state by stateHolder.state.collectAsState()
    val profileLinksState by profileLinksStateHolder?.state?.collectAsState()
        ?: remember { mutableStateOf(null) }
    val profileState by profileDetailStateHolder.state.collectAsState()
    val savedSwipeFiltersState by savedSwipeFilterStateHolder?.state?.collectAsState()
        ?: remember { mutableStateOf(SavedSwipeFiltersUiState()) }
    val travelLocationState by travelLocationStateHolder?.state?.collectAsState()
        ?: remember {
            mutableStateOf(
                com.pynapli.app.location
                    .TravelLocationUiState(),
            )
        }
    val scope = rememberCoroutineScope()
    var requestedAction by remember { mutableStateOf<String?>(null) }
    var selectedProfileCard by remember { mutableStateOf<SwipeCardDto?>(null) }
    var profileActionMode by remember { mutableStateOf(ProfileDetailActionMode.SwipeUnmatched) }
    // The Pineapple Like sheet (optional note) for the top card, and the note riding on the swipe-up
    // animation it starts, keyed to that card so a different card's swipe-up never picks it up.
    var pineappleSheetCard by remember { mutableStateOf<SwipeCardDto?>(null) }
    var pineappleNoteText by remember { mutableStateOf("") }
    var pendingPineappleNote by remember { mutableStateOf<Pair<String, String>?>(null) }
    var linkedPartnerPreviewCard by remember { mutableStateOf<SwipeCardDto?>(null) }
    var filtersSheetVisible by remember { mutableStateOf(false) }
    // S2-6b: the sheet was opened by the "Age" chip, so it opens on its Age section.
    var filtersSheetFocusAge by remember { mutableStateOf(false) }
    var travelSheetVisible by remember { mutableStateOf(false) }

    LaunchedEffect(stateHolder, viewerUserId) {
        stateHolder.load(ownerUserId = viewerUserId)
    }
    // LOC-1: a location went to the server (the member's share, a heal, a retry) while the deck was
    // refused for lack of one, or while a deal was still on the wire (read before the location was
    // stored, it would come back refused): deal again, once per send, whichever answer came first.
    // The newer deal supersedes the one in flight (SwipeStateHolder drops the older answer). A send
    // refreshes only the Grid on its own.
    // Seeded with the send already made when this screen opened: its own first deal covers that one.
    var redealtFor by remember { mutableStateOf(locationState.currentLocation?.updatedAt) }
    LaunchedEffect(locationState.currentLocation?.updatedAt, state.needsLocation) {
        val sentAt = locationState.currentLocation?.updatedAt
        if (sentAt != null && sentAt != redealtFor && (state.needsLocation || state.isLoading)) {
            redealtFor = sentAt
            // In the screen's scope, not this effect's: the deal flips needsLocation (a key), which
            // would cancel it mid-request.
            scope.launch { stateHolder.load() }
        }
    }
    // The prompt's own button must always do something. When this account already sent a location
    // this session, the refusal on screen is stale: deal again at once as well as sharing. A fix in the
    // cell already sent changes nothing (no new send to re-deal on); a new cell re-deals again above.
    val shareFromPrompt: (() -> Unit)? =
        onUseCurrentLocation?.let { share ->
            {
                share()
                if (locationState.currentLocation != null) scope.launch { stateHolder.load() }
            }
        }

    // S2-7: the deck's live online dots are watched only while this screen is composed.
    DisposableEffect(stateHolder) {
        stateHolder.setOnScreen(true)
        onDispose { stateHolder.setOnScreen(false) }
    }

    // S2-2 reach honesty (founder decision 2026-12-02, "try it, match if mutual"): a like on a card
    // marked beyond reach is sent; the server records it when there is a tie. Only a card the server
    // already refused for reach in this deck is stopped here: it stays, the upsell row says why, and the
    // Select plans open. True when the like was stopped.
    val upsellIfReachRefused: (SwipeCardDto, String) -> Boolean = { card, action ->
        val stopped = stateHolder.stopLikeAfterReachRefusal(card, action)
        if (stopped) onOpenStore(StorePaywallFocus.Select)
        stopped
    }

    // Travel switched on or off elsewhere (the Grid header) while this deck was built: reload it.
    // Reads the live value, so a load that already ran (entry, or this screen's own travel sheet)
    // is not repeated.
    val deckStale by stateHolder.deckStale.collectAsState()
    LaunchedEffect(stateHolder, deckStale) {
        if (stateHolder.deckStale.value) stateHolder.load(ownerUserId = viewerUserId)
    }

    LaunchedEffect(stateHolder, state.cards.size, state.nextCursor) {
        stateHolder.loadMoreIfNeeded()
    }

    LaunchedEffect(travelLocationStateHolder, viewerUserId) {
        travelLocationStateHolder?.load()
    }

    SwipeImagePrefetchEffect(cards = state.cards)

    LaunchedEffect(state.pendingMatch, matchNotificationsEnabled) {
        if (!matchNotificationsEnabled && state.pendingMatch != null) {
            stateHolder.dismissMatch()
        }
    }

    LaunchedEffect(profileState.blockedTargetUserId) {
        val blockedId = profileDetailStateHolder.consumeBlockedTargetUserId() ?: return@LaunchedEffect
        stateHolder.removeCardById(blockedId)
        selectedProfileCard = null
        profileActionMode = ProfileDetailActionMode.SwipeUnmatched
        profileDetailStateHolder.dismiss()
    }

    LaunchedEffect(profileState.hiddenTargetUserId) {
        val hiddenId = profileDetailStateHolder.consumeHiddenTargetUserId() ?: return@LaunchedEffect
        stateHolder.removeCardById(hiddenId)
        selectedProfileCard = null
        profileActionMode = ProfileDetailActionMode.SwipeUnmatched
        profileDetailStateHolder.dismiss()
    }

    SwipeScreenContent(
        state = state,
        viewerTags = viewerTags,
        travelCityName = travelLocationState.discoveryPlaceLabel,
        requestedAction = requestedAction,
        distanceUnit = distanceUnit,
        onOpenFilters = {
            filtersSheetFocusAge = false
            filtersSheetVisible = true
        },
        onOpenTravel = { travelSheetVisible = true },
        onOpenStore = {
            onOpenStore(
                when (state.errorCode) {
                    "PINEAPPLE_LIKE_INVENTORY_REQUIRED" -> StorePaywallFocus.PineappleLikes
                    // G3-C: liking people in a browsed city is Select.
                    DESTINATION_SELECT_REQUIRED -> StorePaywallFocus.Select
                    else -> StorePaywallFocus.Plans
                },
            )
        },
        onOpenPsync = onOpenPsync,
        onFilterSelected = { filter ->
            scope.launch {
                // "Age" with no range set has no range to guess: the sheet opens on Age instead.
                if (stateHolder.selectFilter(filter) == SwipeChipTap.OpenAgeFilter) {
                    filtersSheetFocusAge = true
                    filtersSheetVisible = true
                }
            }
        },
        likesYouCount = likesYouCount,
        likesYouDotOnly = likesYouDotOnly,
        onOpenLikesYou = onOpenLikesYou,
        boostControl = boostControl,
        onBrowseGrid = onBrowseGrid,
        onUseBoost = onUseBoost,
        locationState = locationState,
        onUseCurrentLocation = shareFromPrompt,
        onRetryDeck = { scope.launch { stateHolder.load() } },
        onShowEveryone = { scope.launch { stateHolder.setShowEveryone(true) } },
        onActionConsumed = { requestedAction = null },
        onOpenProfile = { card ->
            profileActionMode = ProfileDetailActionMode.SwipeUnmatched
            selectedProfileCard = card
            scope.launch {
                // Viewed Me (S2-1): an open from Swipe is not a visit.
                profileDetailStateHolder.open(card.toProfileCardUi(), countsAsView = false)
            }
        },
        onLinkedPartnerTap = { card -> linkedPartnerPreviewCard = card },
        onSwiped = { card, action ->
            if (action == SwipeAction.PINEAPPLE_LIKE) {
                val note = pendingPineappleNote?.takeIf { it.first == card.userId }?.second
                pendingPineappleNote = null
                scope.launch { stateHolder.submitPineappleLike(card, note) }
            } else {
                scope.launch { stateHolder.submitAction(card, action) }
            }
        },
        onRetryPendingActions = { scope.launch { stateHolder.retryPendingActions() } },
        onRewind = { scope.launch { stateHolder.rewind() } },
        onPass = { requestedAction = SwipeAction.PASS },
        onPineappleLike = {
            state.topCard?.let { card ->
                if (!upsellIfReachRefused(card, SwipeAction.PINEAPPLE_LIKE)) {
                    pineappleSheetCard = card
                    pineappleNoteText = ""
                }
            }
        },
        onLike = {
            val top = state.topCard
            when {
                top == null -> requestedAction = SwipeAction.LIKE
                upsellIfReachRefused(top, SwipeAction.LIKE) -> Unit
                // S2-6a: out of likes as last known: the card stays, the sheet opens, and the like still
                // goes to the server as a check (it may have reset the window).
                stateHolder.state.value.plainLikeLocked ->
                    scope.launch { stateHolder.holdLikeWhenOutOfLikes(top, SwipeAction.LIKE) }
                else -> requestedAction = SwipeAction.LIKE
            }
        },
        onLockedLike = { card ->
            when {
                upsellIfReachRefused(card, SwipeAction.LIKE) -> Unit
                stateHolder.state.value.plainLikeLocked ->
                    scope.launch { stateHolder.holdLikeWhenOutOfLikes(card, SwipeAction.LIKE) }
                // S2-6a review: the lock lifted since the card drew it: the like goes, through the same
                // exit as the Like button.
                else -> requestedAction = SwipeAction.LIKE
            }
        },
        modifier = modifier,
        deckCovered =
            deckCovered ||
                (matchNotificationsEnabled && state.pendingMatch != null) ||
                profileState.visible ||
                pineappleSheetCard != null ||
                state.noteRefusedCard != null ||
                state.outOfLikesSheetVisible ||
                linkedPartnerPreviewCard != null ||
                filtersSheetVisible ||
                travelSheetVisible,
    )

    // Only when the app has no app-wide match moment wired (SwipeStateHolder without onMatch, e.g. a
    // standalone screen): the app-level MatchCelebrationScreen covers both people otherwise.
    if (matchNotificationsEnabled) {
        state.pendingMatch?.let { match ->
            MatchCelebrationScreen(
                celebration =
                    MatchCelebrationUi(
                        matchIds = listOf(match.matchId),
                        matchedUserId = match.matchedUserId,
                        matchedDisplayName = match.matchedDisplayName,
                        matchedPhotoUrl = match.matchedPhotoUrl,
                        viewerPhotoUrl = null,
                        createdAt = match.createdAt,
                    ),
                showNames = notificationDetail == AppSettings.NOTIFICATION_STANDARD,
                onKeepSwiping = stateHolder::dismissMatch,
                onSendMessage = {
                    stateHolder.dismissMatch()
                    scope.launch {
                        conversationStateHolder.openSwipeMatch(
                            match = match,
                            viewerUserId = viewerUserId,
                        )
                    }
                },
            )
        }
    }

    if (profileState.visible && (selectedProfileCard != null || profileActionMode == ProfileDetailActionMode.Grid)) {
        val dismissProfile = {
            selectedProfileCard = null
            profileActionMode = ProfileDetailActionMode.SwipeUnmatched
            profileDetailStateHolder.dismiss()
        }

        ProfileDetailSheet(
            state = profileState,
            onDismiss = dismissProfile,
            onMessage = {
                val card = profileState.selectedCard
                if (card != null) {
                    dismissProfile()
                    scope.launch {
                        conversationStateHolder.openDirect(
                            card = card,
                            viewerUserId = viewerUserId,
                        )
                    }
                }
            },
            onSpark = {
                scope.launch { profileDetailStateHolder.sendSpark() }
            },
            onRequestAlbum = {
                scope.launch { profileDetailStateHolder.requestAlbumAccess() }
            },
            onViewPrivateAlbum = {
                scope.launch { profileDetailStateHolder.loadPrivateAlbum() }
            },
            onBlock = { choice ->
                scope.launch { profileDetailStateHolder.blockUser(choice.reason, choice.alsoBlockLinkedPartner) }
            },
            onHide = {
                scope.launch { profileDetailStateHolder.hideProfile() }
            },
            onReportAlbum = { albumId, category -> scope.launch { profileDetailStateHolder.submitAlbumReport(albumId, category) } },
            onReport = { category, note ->
                scope.launch { profileDetailStateHolder.submitReport(category, note) }
            },
            actionMode = profileActionMode,
            isSwipeSubmitting = state.isSubmitting,
            // S2-3b: "Sent you a Pineapple Like", with the full note (the card shows three lines).
            pineappleLike = selectedProfileCard?.pineappleLike == true,
            pineappleNote = selectedProfileCard?.pineappleNote?.takeIf { selectedProfileCard?.pineappleLike == true },
            onSwipePass = {
                val card = selectedProfileCard
                if (card != null) {
                    dismissProfile()
                    scope.launch { stateHolder.submitAction(card, SwipeAction.PASS) }
                }
            },
            onSwipeLike = {
                val card = selectedProfileCard
                if (card != null) {
                    dismissProfile()
                    if (!upsellIfReachRefused(card, SwipeAction.LIKE)) {
                        scope.launch { stateHolder.submitAction(card, SwipeAction.LIKE) }
                    }
                }
            },
            onOpenLinkedPartner = { partner ->
                selectedProfileCard = null
                profileActionMode = ProfileDetailActionMode.Grid
                scope.launch { profileDetailStateHolder.openLinkedPartner(partner, countsAsView = false) }
            },
            // Someone may find their partner in the deck: offer the link invite here too.
            profileLinkAction =
                profileLinksState?.profileLinkActionFor(
                    targetUserId = profileState.profile?.userId ?: profileState.selectedCard?.id,
                    viewerUserId = viewerUserId,
                ),
            onInviteProfileLink = {
                val targetUserId = profileState.profile?.userId ?: profileState.selectedCard?.id
                if (targetUserId != null) {
                    scope.launch { profileLinksStateHolder?.createInvitation(targetUserId) }
                }
            },
            distanceUnit = distanceUnit,
        )
    }

    linkedPartnerPreviewCard?.let { card ->
        val partner = card.linkedPartner
        if (partner == null) {
            linkedPartnerPreviewCard = null
        } else {
            LinkedPartnerPreviewDialog(
                cardDisplayName = card.displayName,
                partnerDisplayName = partner.displayName,
                partnerThumbnailUrl = partner.thumbnailUrl,
                // Live (S2-7): the partner's dot as the deck has it now, not as it was when tapped.
                partnerOnline =
                    state.cards
                        .firstOrNull { it.userId == card.userId }
                        ?.linkedPartner
                        ?.takeIf { it.userId == partner.userId }
                        ?.online ?: partner.online,
                onDismiss = { linkedPartnerPreviewCard = null },
                onViewProfile = {
                    linkedPartnerPreviewCard = null
                    selectedProfileCard = null
                    profileActionMode = ProfileDetailActionMode.Grid
                    scope.launch { profileDetailStateHolder.openLinkedPartner(partner.toUi(), countsAsView = false) }
                },
            )
        }
    }

    if (filtersSheetVisible) {
        LaunchedEffect(savedSwipeFilterStateHolder) {
            savedSwipeFilterStateHolder?.load()
        }
        SwipeFiltersSheet(
            initial = state.swipeFilters,
            onDismiss = { filtersSheetVisible = false },
            onApply = { applied ->
                filtersSheetVisible = false
                scope.launch { stateHolder.applyFilters(applied) }
            },
            onClearAll = {
                filtersSheetVisible = false
                scope.launch { stateHolder.clearFilters() }
            },
            lifestyleFiltersAllowed = lifestyleFiltersAllowed,
            onOpenAgeVerification = onOpenAgeVerification,
            focusAge = filtersSheetFocusAge,
            savedState = savedSwipeFiltersState,
            onSavePreset = { name, filters ->
                scope.launch { savedSwipeFilterStateHolder?.save(name, filters) }
            },
            onApplySavedPreset = { dto ->
                filtersSheetVisible = false
                val filters = SwipeFilters.fromSwipeDeckRequest(dto.payload)
                scope.launch { stateHolder.applyFilters(filters) }
            },
            onDeleteSavedPreset = { id ->
                scope.launch { savedSwipeFilterStateHolder?.delete(id) }
            },
        )
    }

    if (travelSheetVisible) {
        LaunchedEffect(Unit) { travelLocationStateHolder?.loadTrips() }
        TravelModeSheet(
            state = travelLocationState,
            onDismiss = { travelSheetVisible = false },
            onSearchQueryChange = { query -> travelLocationStateHolder?.updateSearchQuery(query) },
            onRunSearch = {
                scope.launch { travelLocationStateHolder?.runSearch() }
            },
            onPickPlace = { place ->
                scope.launch {
                    // Close only once the trip is on: a refusal (plan, verification, region, switch
                    // limit) stays in the sheet with its reason instead of silently reloading home.
                    if (travelLocationStateHolder?.setActive(place) == true) {
                        travelSheetVisible = false
                        // Refresh the deck so the new travel location takes effect
                        // immediately rather than waiting for the next manual reload.
                        stateHolder.load(ownerUserId = viewerUserId)
                    }
                }
            },
            onClear = {
                scope.launch {
                    travelLocationStateHolder?.clear()
                    stateHolder.load(ownerUserId = viewerUserId)
                }
                travelSheetVisible = false
            },
            onOpenStore = {
                travelSheetVisible = false
                // Travel mode is a Select perk.
                onOpenStore(StorePaywallFocus.Select)
            },
            onSelectPlace = { place -> travelLocationStateHolder?.selectPlace(place) },
            onPlanTrip = { place, startsOn, endsOn, announce ->
                scope.launch {
                    val zone =
                        kotlinx.datetime.TimeZone
                            .currentSystemDefault()
                            .id
                    if (travelLocationStateHolder?.planTrip(place, startsOn, endsOn, zone, announce) == true) {
                        // A trip starting today is already on: refresh the deck for the new place.
                        stateHolder.load(ownerUserId = viewerUserId)
                    }
                }
            },
            onCancelTrip = { tripId ->
                scope.launch {
                    travelLocationStateHolder?.cancelTrip(tripId)
                    stateHolder.load(ownerUserId = viewerUserId)
                }
            },
            onOpenAgeVerification = {
                travelSheetVisible = false
                onOpenAgeVerification()
            },
            // G3-C: any plan browses a city's deck; nobody there sees the viewer.
            onBrowse = { place ->
                scope.launch {
                    if (travelLocationStateHolder?.startBrowse(place) == true) {
                        travelSheetVisible = false
                        stateHolder.load(ownerUserId = viewerUserId)
                    }
                }
            },
            onStopBrowsing = {
                travelSheetVisible = false
                scope.launch {
                    travelLocationStateHolder?.stopBrowsing()
                    stateHolder.load(ownerUserId = viewerUserId)
                }
            },
            // G3-F: place search results and the map pin.
            onSelectSuggestion = { suggestion -> scope.launch { travelLocationStateHolder?.selectSuggestion(suggestion) } },
            onMovePin = { latitude, longitude -> travelLocationStateHolder?.movePin(latitude, longitude) },
        )
    }

    pineappleSheetCard?.let { card ->
        PineappleLikeSheet(
            displayName = card.displayName,
            noteText = pineappleNoteText,
            notesRefused = false,
            isSubmitting = false,
            onNoteTextChanged = { text -> pineappleNoteText = text.take(PINEAPPLE_NOTE_INPUT_MAX_LENGTH) },
            onDismiss = {
                pineappleSheetCard = null
                pineappleNoteText = ""
            },
            onSend = {
                // Same swipe-up as the gesture; the note rides along to onSwiped for this card.
                pendingPineappleNote = card.userId to pineappleNoteText
                pineappleSheetCard = null
                pineappleNoteText = ""
                requestedAction = SwipeAction.PINEAPPLE_LIKE
            },
        )
    }

    // S2-6a: the Free like cap is used up. "Get unlimited likes" opens the plans (Social and Select both
    // include unlimited likes); "Keep browsing" closes it (Pass and the Pineapple Like stay free).
    if (state.outOfLikesSheetVisible) {
        OutOfLikesSheet(
            onGetUnlimitedLikes = {
                stateHolder.dismissOutOfLikes()
                onOpenStore(StorePaywallFocus.Plans)
            },
            onKeepBrowsing = stateHolder::dismissOutOfLikes,
        )
    }

    // The recipient doesn't take notes: the card is back on top, and the same sheet offers the
    // Pineapple Like on its own. Dismissing leaves the card to decide on again.
    state.noteRefusedCard?.let { card ->
        PineappleLikeSheet(
            displayName = card.displayName,
            noteText = "",
            notesRefused = true,
            isSubmitting = state.isSubmitting,
            onNoteTextChanged = {},
            onDismiss = stateHolder::dismissNoteRefusal,
            onSend = { scope.launch { stateHolder.sendPineappleLikeWithoutNote() } },
        )
    }
}
