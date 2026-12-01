package com.pynapli.app.tonight

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.OnlineDot
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonSize
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliEmptyState
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.PynapliWindowSizeClass
import com.pynapli.app.design.currentPynapliWindowSizeClass
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.automirrored.filled.ArrowBack
import com.pynapli.app.design.icons.automirrored.filled.Chat
import com.pynapli.app.design.icons.filled.Add
import com.pynapli.app.design.icons.filled.DarkMode
import com.pynapli.app.design.icons.filled.Place
import com.pynapli.app.design.icons.filled.Security
import com.pynapli.app.design.pynapliIconButtonSize
import com.pynapli.app.design.wideChipHeight
import com.pynapli.app.grid.PartnerMarkCaption
import com.pynapli.app.grid.partnerMiniCaption
import com.pynapli.app.grid.partnerMiniDescription
import com.pynapli.app.location.MapPoint
import com.pynapli.app.safetycheckin.SafetyCheckInPanel
import com.pynapli.app.safetycheckin.SafetyCheckInUiState
import com.pynapli.app.safetycheckin.SafetyStatusUi
import com.pynapli.app.safetycheckin.clockLabel
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Playing Tonight map-first surface (PT-4, T1, PLAYING_TONIGHT_SPEC + Claude handoff
 * `PlayingTonight.jsx`). The real map (T1: MapLibre through the shell's map seam) with one bubble per
 * ~2 km zone or city, never individual pins, under a draggable bottom sheet that lists live sessions,
 * with a top floater for the viewer's own session. A Map/List toggle tops the feed. Without a map
 * (no tiles URL, desktop dev shell) the abstract zone canvas stands in.
 * Screens never call the network — everything flows through [PlayingTonightStateHolder].
 */
@Composable
fun PlayingTonightScreen(
    stateHolder: PlayingTonightStateHolder,
    onBack: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
    viewerUserId: String? = null,
    // Lifestyle filters need age verification (server-enforced, mirrored here like the Grid sheet).
    lifestyleFiltersAllowed: Boolean = true,
    // T1: where the map opens: the travel point when travelling, else the cell the app last sent.
    viewerMapCentre: MapPoint? = null,
    // T2: the existing photo verification, for "Verify your photo to use this" in the start sheet.
    onOpenPhotoVerification: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    // T4c: the viewer's distance unit (Settings), for venue distances in the picker.
    distanceUnit: String = AppSettings.UNIT_METRIC,
) {
    val state by stateHolder.state.collectAsState()
    val scope = rememberCoroutineScope()
    var showStartSheet by remember { mutableStateOf(false) }
    var showFiltersSheet by remember { mutableStateOf(false) }
    var showSafetySheet by remember { mutableStateOf(false) }
    // T4c venue check-in sheets: the picker, the confirmation for the picked venue, and "Here now".
    var showVenuePicker by remember { mutableStateOf(false) }
    var confirmVenue by remember { mutableStateOf<TonightVenueUi?>(null) }
    var showVenueHere by remember { mutableStateOf(false) }
    val checkIn = state.currentSession?.checkIn
    // The check-in ended (checked out, declined, quick exit, session over): its sheet goes with it.
    if (checkIn == null && showVenueHere) showVenueHere = false
    val openPhotoVerification: (() -> Unit)? =
        onOpenPhotoVerification?.let { open ->
            {
                showVenuePicker = false
                confirmVenue = null
                open()
            }
        }
    val safetyHolder = stateHolder.safetyCheckIn
    val safetyState = safetyHolder?.state?.collectAsState()?.value

    LaunchedEffect(state.safetySheetRequested) {
        if (state.safetySheetRequested) {
            if (safetyHolder != null) showSafetySheet = true
            stateHolder.consumeSafetySheetRequest()
        }
    }
    LaunchedEffect(safetyHolder) { safetyHolder?.refreshSilently() }

    LaunchedEffect(Unit) { stateHolder.load() }
    // The feed is live (people start and end sessions all evening) and has no socket: refetch it
    // quietly while the screen is up, and let an app resume refetch it too (AppResumeRefresher).
    DisposableEffect(stateHolder) {
        stateHolder.isOnScreen = true
        onDispose { stateHolder.isOnScreen = false }
    }
    LaunchedEffect(stateHolder) {
        while (true) {
            delay(TONIGHT_FEED_REFETCH_MILLIS)
            stateHolder.refreshSilently()
        }
    }

    // No realtime channel for Playing Tonight: while a together session depends on the partner,
    // re-check it on a slow timer so an approval, decline or end shows up without leaving.
    // T4c: a held check-in is watched too (solo included), so a session that ended or expired on the
    // server, or a check-in the sweep removed, clears the floater and stops the location heartbeat.
    val watchPartner =
        (stateHolder.shouldWatchPartner(viewerUserId) || state.currentSession?.checkIn != null) && state.currentSession != null
    LaunchedEffect(watchPartner, state.currentSession?.id) {
        while (watchPartner) {
            delay(TONIGHT_PARTNER_REFETCH_MILLIS)
            stateHolder.refreshSession()
        }
    }
    state.notice?.let { notice ->
        LaunchedEffect(notice) {
            delay(TONIGHT_NOTICE_VISIBLE_MILLIS)
            stateHolder.clearNotice()
        }
    }

    val floater: @Composable (Modifier) -> Unit = { floaterModifier ->
        Column(modifier = floaterModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TonightTopFloater(
                session = state.currentSession,
                viewerUserId = viewerUserId,
                onBack = onBack,
                onStartSession = { showStartSheet = true },
                onApprove = { scope.launch { stateHolder.approveSession() } },
                onDecline = { scope.launch { stateHolder.declineSession() } },
                onEnd = { scope.launch { stateHolder.endCurrentSession() } },
                modifier = Modifier.fillMaxWidth(),
            )
            // T4c: the check-in entry while live, or the check-in's status. Never the venue's name.
            TonightCheckInBar(
                session = state.currentSession,
                onCheckIn = {
                    if (!state.viewerPhotoVerified && openPhotoVerification != null) {
                        openPhotoVerification()
                    } else {
                        stateHolder.clearVenueMessage()
                        showVenuePicker = true
                        scope.launch { stateHolder.loadVenues() }
                    }
                },
                onOpenCheckIn = { showVenueHere = true },
                onCheckOut = { scope.launch { stateHolder.checkOut() } },
                onApprove = { scope.launch { stateHolder.approveCheckIn() } },
                onDecline = { scope.launch { stateHolder.declineCheckIn() } },
            )
            TonightSafetyBar(
                safetyLabel = safetyBarLabel(safetyState),
                safetyAvailable = safetyHolder != null,
                showQuickExit = state.currentSession != null,
                onOpenSafety = { showSafetySheet = true },
                // No confirmation on purpose: this is for an uncomfortable moment.
                onQuickExit = { scope.launch { stateHolder.quickExit() } },
            )
        }
    }
    val feed: @Composable (Modifier) -> Unit = { feedModifier ->
        TonightFeed(
            state = state,
            onIntentSelected = { scope.launch { stateHolder.setIntentFilter(it) } },
            onOpenFilters = { showFiltersSheet = true },
            onOpenProfile = onOpenProfile,
            onMessage = onMessage,
            onViewModeSelected = stateHolder::setViewMode,
            onShowAll = stateHolder::clearBubbleSelection,
            onShowEveryone = { everyone -> scope.launch { stateHolder.setShowEveryone(everyone) } },
            modifier = feedModifier,
        )
    }
    val error: @Composable (Modifier) -> Unit = { errorModifier ->
        state.errorMessage?.let { message -> TonightError(message, stateHolder::clearError, errorModifier) }
        state.notice?.let { message -> TonightError(message, stateHolder::clearNotice, errorModifier, isError = false) }
    }
    // A sheet over the screen: the web map (a DOM layer above the canvas) must step aside for it.
    val sheetOpen = showStartSheet || showFiltersSheet || showSafetySheet || showVenuePicker || confirmVenue != null || showVenueHere
    // T4c: while the member is choosing a venue or confirming, keep their location fresh for the
    // check-in's 10-minute rule (the heartbeat; off again when both close or the screen goes).
    val venueFlowOpen = showVenuePicker || confirmVenue != null
    DisposableEffect(stateHolder, venueFlowOpen) {
        stateHolder.setVenueFlowOpen(venueFlowOpen)
        onDispose { stateHolder.setVenueFlowOpen(false) }
    }
    val map: @Composable (Dp, Dp, Modifier) -> Unit = { topInset, bottomInset, mapModifier ->
        TonightMapArea(
            bubbles = state.bubbles,
            selectedKeys = state.selectedBubbleKeys,
            viewerCentre = viewerMapCentre,
            topInset = topInset,
            bottomInset = bottomInset,
            hidden = sheetOpen,
            onBubblesTapped = stateHolder::selectBubbles,
            canvasFallback = { ZoneMap(items = state.feedItems, topInset = topInset, bottomInset = bottomInset, modifier = Modifier.fillMaxSize()) },
            modifier = mapModifier,
        )
    }

    when {
        state.viewMode == TonightViewMode.List -> ListTonightLayout(floater, feed, error, modifier)
        currentPynapliWindowSizeClass() == PynapliWindowSizeClass.Compact ->
            CompactTonightLayout(state.selectedBubbleKeys, map, floater, feed, error, modifier)
        else -> WideTonightLayout(map, floater, feed, error, modifier)
    }

    if (showFiltersSheet) {
        TonightFiltersSheet(
            initial = state.feedFilters,
            lifestyleFiltersAllowed = lifestyleFiltersAllowed,
            onDismiss = { showFiltersSheet = false },
            onApply = { filters ->
                showFiltersSheet = false
                scope.launch { stateHolder.setFeedFilters(filters) }
            },
        )
    }

    if (showSafetySheet && safetyHolder != null) {
        PynapliBottomSheet(
            onDismiss = { showSafetySheet = false },
            modifier = Modifier.testTag(PlayingTonightTags.SAFETY_SHEET),
            // The partner's night can name a venue here (T4c "share the venue with my partner").
            secure = true,
        ) {
            PynapliSheetColumn {
                PynapliSheetTitle(text = "Safety")
                SafetyCheckInPanel(
                    stateHolder = safetyHolder,
                    tonightSessionId = state.currentSession?.id,
                    // T4c: only while checked in; the partner's safety view then names the venue.
                    shareVenueWithPartner = checkIn?.takeIf { !it.isPendingPartner }?.shareVenueWithPartner,
                    onShareVenueWithPartnerChange = { share -> scope.launch { stateHolder.setShareVenueWithPartner(share) } },
                )
            }
        }
    }

    if (showStartSheet) {
        StartTonightSheet(
            isSubmitting = state.isMutating,
            photoOptions = state.photoOptions,
            onDismiss = { showStartSheet = false },
            onSubmit = { request ->
                scope.launch {
                    stateHolder.propose(request)
                    showStartSheet = false
                }
            },
            viewerPhotoVerified = state.viewerPhotoVerified,
            onOpenPhotoVerification =
                onOpenPhotoVerification?.let { open ->
                    {
                        showStartSheet = false
                        open()
                    }
                },
        )
    }

    if (showVenuePicker) {
        VenuePickerSheet(
            venueState = state.venue,
            distanceUnit = distanceUnit,
            onDismiss = { showVenuePicker = false },
            onPick = { venue ->
                stateHolder.clearVenueMessage()
                showVenuePicker = false
                confirmVenue = venue
            },
            onReportClosed = { venueId -> scope.launch { stateHolder.reportVenueClosed(venueId) } },
            onSearchCities = { query -> scope.launch { stateHolder.searchSuggestCities(query) } },
            onSuggest = { draft ->
                stateHolder.suggestVenue(
                    name = draft.name,
                    cityPlaceId = draft.cityPlaceId,
                    kind = draft.kind,
                    website = draft.website,
                    note = draft.note,
                )
            },
            onDismissMessage = stateHolder::clearVenueMessage,
        )
    }

    confirmVenue?.let { venue ->
        val session = state.currentSession
        CheckInConfirmSheet(
            venue = venue,
            together = session?.mode == "together",
            locationPrecision = session?.locationPrecision ?: "zone",
            isSubmitting = state.venue.isSubmitting,
            message = state.venue.message,
            verificationRequired = state.venue.verificationRequired,
            onDismiss = {
                confirmVenue = null
                stateHolder.clearVenueMessage()
            },
            onConfirm = { delay ->
                scope.launch {
                    if (stateHolder.checkIn(venue.venueId, delay)) confirmVenue = null
                }
            },
            onOpenPhotoVerification = openPhotoVerification,
            onDismissMessage = stateHolder::clearVenueMessage,
        )
    }

    if (showVenueHere && checkIn != null) {
        VenueHereSheet(
            checkIn = checkIn,
            venueState = state.venue,
            onDismiss = { showVenueHere = false },
            onDismissMessage = stateHolder::clearVenueMessage,
            onLoadRoster = { scope.launch { stateHolder.loadRoster() } },
            onOpenProfile = { userId ->
                showVenueHere = false
                onOpenProfile(userId)
            },
            onMessage = { userId ->
                showVenueHere = false
                onMessage(userId)
            },
            onCheckOut = {
                showVenueHere = false
                scope.launch { stateHolder.checkOut() }
            },
            onApprove = { scope.launch { stateHolder.approveCheckIn() } },
            onDecline = {
                showVenueHere = false
                scope.launch { stateHolder.declineCheckIn() }
            },
        )
    }
}

/**
 * T4c, under the session floater: "Check in at a venue" while the viewer's session is live and has no
 * check-in; otherwise the check-in's status. Shoulder-surfing rule: the venue's name never appears
 * here (only inside [VenueHereSheet]). Check out is one tap, no confirmation.
 */
@Composable
private fun TonightCheckInBar(
    session: TonightSessionUi?,
    onCheckIn: () -> Unit,
    onOpenCheckIn: () -> Unit,
    onCheckOut: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    if (session == null) return
    val checkIn = session.checkIn
    if (checkIn == null) {
        if (!session.isLive) return
        FloaterCard(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .handCursor()
                    .clickable(onClick = onCheckIn)
                    .testTag(VenueSheetTags.ENTRY),
            leadingDashed = true,
        ) {
            Icon(Icons.Filled.Place, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Check in at a venue", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text("Only verified members there too can see you", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
            }
        }
        return
    }
    val now by produceState(initialValue = tonightNowMillis(), checkIn.visibleFrom) {
        while (true) {
            delay(CHECK_IN_CLOCK_TICK_MILLIS)
            value = tonightNowMillis()
        }
    }
    FloaterCard(
        modifier =
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable(onClick = onOpenCheckIn)
                .testTag(VenueSheetTags.BAR),
    ) {
        Icon(Icons.Filled.Place, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
        Text(
            text =
                when {
                    checkIn.isPendingPartner && checkIn.needsYourApproval -> "Your partner suggested a check-in"
                    checkIn.isPendingPartner -> "Waiting for your partner"
                    else -> tonightCheckInStatusLabel(checkIn.visibleFrom, now)
                },
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (checkIn.isPendingPartner && checkIn.needsYourApproval) {
            PynapliButton("Decline", onDecline, Modifier.testTag(VenueSheetTags.BAR_DECLINE), style = PynapliButtonStyle.Secondary, size = PynapliButtonSize.Compact)
            PynapliButton("Approve", onApprove, Modifier.testTag(VenueSheetTags.BAR_APPROVE), style = PynapliButtonStyle.Primary, size = PynapliButtonSize.Compact)
        } else {
            PynapliButton(
                if (checkIn.isPendingPartner) "Cancel" else "Check out",
                onCheckOut,
                Modifier.testTag(VenueSheetTags.BAR_CHECK_OUT),
                style = PynapliButtonStyle.Secondary,
                size = PynapliButtonSize.Compact,
            )
        }
    }
}

@OptIn(kotlin.time.ExperimentalTime::class)
private fun tonightNowMillis(): Long =
    kotlin.time.Clock.System
        .now()
        .toEpochMilliseconds()

private const val CHECK_IN_CLOCK_TICK_MILLIS = 30_000L

/**
 * Phone layout: full-bleed map under a top floater and a draggable bottom sheet. The map projects
 * into the strip between them (measured floater height, live sheet height), so no dot and not the
 * "you" marker can land behind either.
 */
@Composable
private fun CompactTonightLayout(
    selectedBubbleKeys: Set<String>,
    map: @Composable (Dp, Dp, Modifier) -> Unit,
    floater: @Composable (Modifier) -> Unit,
    feed: @Composable (Modifier) -> Unit,
    error: @Composable (Modifier) -> Unit,
    modifier: Modifier,
) {
    var floaterHeightPx by remember { mutableStateOf(0) }
    var snapIndex by remember { mutableStateOf(1) }
    val sheetFraction by animateFloatAsState(TonightSheetSnaps[snapIndex], label = "tonight-sheet")
    val density = LocalDensity.current
    // A tapped bubble lists its sessions in the sheet: lift a collapsed sheet so they show.
    LaunchedEffect(selectedBubbleKeys) {
        if (selectedBubbleKeys.isNotEmpty() && snapIndex == 0) snapIndex = 1
    }

    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .background(PynapliColors.Black)
                .testTag(PlayingTonightTags.SCREEN),
    ) {
        val sheetHeight = maxHeight * sheetFraction
        val floaterHeight = with(density) { floaterHeightPx.toDp() }
        map(floaterHeight, sheetHeight, Modifier.fillMaxSize())

        floater(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .onSizeChanged { floaterHeightPx = it.height }
                // The map is deliberately full-bleed behind the status bar, but the floater's
                // controls are not: without this the back button collides with the system clock.
                // Every other surface inherits this inset from PynapliScreenHeader; the floater is
                // hand-rolled precisely because it is not a header, so it applies the inset itself.
                .statusBarsPadding()
                .padding(12.dp),
        )

        TonightSheet(
            height = sheetHeight,
            onDragUp = { if (snapIndex < TonightSheetSnaps.lastIndex) snapIndex++ },
            onDragDown = { if (snapIndex > 0) snapIndex-- },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            feed(Modifier.fillMaxWidth())
        }

        error(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = floaterHeight, start = 12.dp, end = 12.dp),
        )
    }
}

/**
 * Tablet and desktop layout: a side panel (back, the viewer's session card, the feed) beside the
 * map, the way desktop map apps do it. The phone sheet stretched across a wide window left rows
 * 1,400px long with the message button stranded at the far edge, and covered most of the map.
 */
@Composable
private fun WideTonightLayout(
    map: @Composable (Dp, Dp, Modifier) -> Unit,
    floater: @Composable (Modifier) -> Unit,
    feed: @Composable (Modifier) -> Unit,
    error: @Composable (Modifier) -> Unit,
    modifier: Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxSize()
                .background(PynapliColors.Black)
                .testTag(PlayingTonightTags.SCREEN),
    ) {
        Column(
            modifier =
                Modifier
                    .width(TonightPanelWidth)
                    .fillMaxHeight()
                    .background(PynapliColors.Surface)
                    .statusBarsPadding(),
        ) {
            floater(Modifier.fillMaxWidth().padding(12.dp))
            feed(Modifier.fillMaxWidth().weight(1f))
        }
        VerticalDivider(thickness = 1.dp, color = PynapliColors.BorderSoft)
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            map(0.dp, 0.dp, Modifier.fillMaxSize())
            error(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp))
        }
    }
}

/**
 * T1 list view (the toggle's "List"): the floater and the full feed, no map. On wide windows the
 * column keeps a readable width instead of stretching rows across the screen.
 */
@Composable
private fun ListTonightLayout(
    floater: @Composable (Modifier) -> Unit,
    feed: @Composable (Modifier) -> Unit,
    error: @Composable (Modifier) -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(PynapliColors.Black)
                .testTag(PlayingTonightTags.SCREEN),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .widthIn(max = TonightListMaxWidth)
                    .fillMaxWidth()
                    .statusBarsPadding(),
        ) {
            floater(Modifier.fillMaxWidth().padding(12.dp))
            feed(Modifier.fillMaxWidth().weight(1f))
        }
        error(Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }
}

private val TonightListMaxWidth = 640.dp

@Composable
private fun TonightError(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier,
    // False for a passing notice: same chip, quieter border, its own test tag.
    isError: Boolean = true,
) {
    Text(
        text = message,
        color = PynapliColors.TextPrimary,
        style = MaterialTheme.typography.bodySmall,
        modifier =
            modifier
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.TonightMapScrim)
                .border(1.dp, if (isError) PynapliColors.Warning.copy(alpha = 0.5f) else PynapliColors.Border, PynapliShape.CardShape)
                .handCursor()
                .clickable(onClick = onDismiss)
                .testTag(if (isError) PlayingTonightTags.ERROR else PlayingTonightTags.NOTICE)
                .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

/** Wide enough for a row's name, badges and note without wrapping; the map gets the rest. */
private val TonightPanelWidth = 380.dp

private val TonightSheetSnaps = listOf(0.22f, 0.56f, 0.9f)

// ── Zone map ────────────────────────────────────────────────────────────────
// Abstract, privacy-first map: zone halos sized by session count, dots jittered within
// their coarse zone bucket. No real geocoding, no precise coordinates, no street level.
@Composable
private fun ZoneMap(
    items: List<TonightFeedItemUi>,
    topInset: Dp,
    bottomInset: Dp,
    modifier: Modifier = Modifier,
) {
    val accent = PynapliColors.Accent
    val online = PynapliColors.Success
    Canvas(modifier = modifier.background(PynapliColors.Black)) {
        val w = size.width
        val h = size.height
        // The street grid stays full-bleed for texture; everything meaningful is placed in the
        // visible band between [topInset] and [bottomInset]. When the sheet is dragged nearly to
        // the top that band collapses, so it never shrinks below a minimum strip.
        val areaTop = topInset.toPx().coerceIn(0f, h)
        val areaBottom = (h - bottomInset.toPx()).coerceAtLeast((areaTop + MIN_MAP_BAND_PX).coerceAtMost(h))
        val areaHeight = areaBottom - areaTop
        val areaCenter = Offset(w / 2f, areaTop + areaHeight / 2f)

        // Faint street grid for texture.
        val gridColor = PynapliColors.BorderSoft
        val step = 48f
        var x = 0f
        while (x < w) {
            drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
            x += step
        }
        var y = 0f
        while (y < h) {
            drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            y += step
        }

        // Normalize coarse zone buckets into the canvas. When there's no spread we still
        // scatter deterministically so the map never collapses to a single point.
        val placed = items.mapNotNull { it.zoneKey?.let { _ -> it } }
        val coords = placed.map { parseZone(it.zoneKey!!) }
        val lons = coords.map { it.first }
        val lats = coords.map { it.second }
        val minLon = lons.minOrNull() ?: 0
        val maxLon = lons.maxOrNull() ?: 0
        val minLat = lats.minOrNull() ?: 0
        val maxLat = lats.maxOrNull() ?: 0
        val lonSpan = (maxLon - minLon).coerceAtLeast(1)
        val latSpan = (maxLat - minLat).coerceAtLeast(1)
        val pad = 0.16f

        fun project(
            zoneKey: String,
            seed: Int,
        ): Offset {
            val (lon, lat) = parseZone(zoneKey)
            val nx = if (placed.size <= 1) 0.5f else (lon - minLon).toFloat() / lonSpan
            val ny = if (placed.size <= 1) 0.5f else (lat - minLat).toFloat() / latSpan
            // Deterministic jitter within the zone so dots never imply a precise spot.
            val jx = (hash(seed) % 1000 / 1000f - 0.5f) * 0.08f
            val jy = (hash(seed * 7 + 13) % 1000 / 1000f - 0.5f) * 0.08f
            val fx = (pad + (1 - 2 * pad) * nx + jx).coerceIn(0.04f, 0.96f)
            val fy = (pad + (1 - 2 * pad) * (1 - ny) + jy).coerceIn(0.04f, 0.96f)
            return Offset(fx * w, areaTop + fy * areaHeight)
        }

        // Zone halos: one soft glow per distinct bucket, larger where more sessions cluster.
        placed
            .groupBy { it.zoneKey }
            .forEach { (zoneKey, group) ->
                val center = project(zoneKey!!, zoneKey.hashCode())
                val radius = (28f + group.size * 10f)
                drawCircle(
                    brush =
                        Brush.radialGradient(
                            colors = listOf(accent.copy(alpha = 0.30f), Color.Transparent),
                            center = center,
                            radius = radius,
                        ),
                    radius = radius,
                    center = center,
                )
            }

        // Session dots — approximate, with a faint "not precise" ring.
        placed.forEach { item ->
            val p = project(item.zoneKey!!, item.sessionId.hashCode())
            drawCircle(
                color = (if (item.online) accent else PynapliColors.Offline).copy(alpha = 0.4f),
                radius = 11f,
                center = p,
            )
            drawCircle(color = if (item.online) accent else PynapliColors.Offline, radius = 5.5f, center = p)
            if (item.online) {
                drawCircle(color = online, radius = 2.2f, center = Offset(p.x + 4.5f, p.y - 4.5f))
            }
        }

        // "You" reference marker at the center of the visible band.
        drawCircle(color = PynapliColors.TextPrimary, radius = 5f, center = areaCenter)
        drawCircle(
            color = PynapliColors.TextPrimary.copy(alpha = 0.35f),
            radius = 12f,
            center = areaCenter,
            style =
                androidx.compose.ui.graphics.drawscope
                    .Stroke(width = 1.5f),
        )
    }

    // Legend — the visual contract that this is approximate. Bottom-left of the visible band:
    // the top-left corner it used to sit in is under the status bar on phones and under the back
    // button once the floater is laid out over it.
    Box(modifier = modifier.padding(bottom = bottomInset)) {
        Text(
            text = "Approximate · never street-level",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
            modifier =
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
                    .clip(PynapliShape.CardShape)
                    .background(PynapliColors.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private const val MIN_MAP_BAND_PX = 96f

private fun parseZone(zoneKey: String): Pair<Int, Int> {
    val parts = zoneKey.split("_")
    val lon = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val lat = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return lon to lat
}

private fun hash(seed: Int): Int {
    var x = seed xor 0x9E3779B9.toInt()
    x = (x xor (x ushr 16)) * 0x45D9F3B
    x = (x xor (x ushr 16)) * 0x45D9F3B
    x = x xor (x ushr 16)
    return abs(x)
}

// ── Top floater ─────────────────────────────────────────────────────────────
// Four states: no session (Start CTA), live (End), proposed + viewer is the pending
// partner (Approve/Decline), proposed + viewer is the owner (waiting + Cancel).
@Composable
private fun TonightTopFloater(
    session: TonightSessionUi?,
    viewerUserId: String?,
    onBack: () -> Unit,
    onStartSession: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier =
                Modifier
                    // Keeps the compact 40dp disc (it floats over the map, so it stays visually
                    // light) while reserving the >=48dp touch target PynapliLayout.MinTouchTarget
                    // requires — the guarantee PynapliHeaderActionButton encodes and that this
                    // map-specific button lost by being hand-rolled. Translucent on purpose, so it
                    // cannot simply reuse that primitive.
                    .minimumInteractiveComponentSize()
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(PynapliColors.SurfaceRaised.copy(alpha = 0.8f))
                    .border(1.dp, PynapliColors.Border, CircleShape)
                    .handCursor()
                    .clickable(onClick = onBack)
                    .testTag(PlayingTonightTags.BACK),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = PynapliColors.TextPrimary, modifier = Modifier.size(20.dp))
        }

        when {
            session == null ->
                FloaterCard(
                    modifier =
                        Modifier
                            .weight(1f)
                            .handCursor()
                            .clickable(onClick = onStartSession)
                            .testTag(PlayingTonightTags.START),
                    leadingDashed = true,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Start a session", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text("Solo or propose together · 2-hour window", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                }

            session.pendingApprovalFor(viewerUserId) ->
                FloaterCard(modifier = Modifier.weight(1f).testTag(PlayingTonightTags.APPROVAL)) {
                    Icon(Icons.Filled.DarkMode, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${session.ownerDisplayName() ?: "Your partner"} invited you",
                            color = PynapliColors.TextPrimary,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text("Together · ${humanizeHostMode(session.hostMode)}", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                    PynapliButton("Decline", onDecline, Modifier.testTag(PlayingTonightTags.DECLINE), style = PynapliButtonStyle.Secondary, size = PynapliButtonSize.Compact)
                    PynapliButton("Approve", onApprove, Modifier.testTag(PlayingTonightTags.APPROVE), style = PynapliButtonStyle.Primary, size = PynapliButtonSize.Compact)
                }

            session.isProposed ->
                FloaterCard(modifier = Modifier.weight(1f).testTag(PlayingTonightTags.WAITING)) {
                    Icon(Icons.Filled.DarkMode, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Waiting for your partner", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text("They need to approve before you go live", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                    PynapliButton("Cancel", onEnd, Modifier.testTag(PlayingTonightTags.END), style = PynapliButtonStyle.Secondary, size = PynapliButtonSize.Compact)
                }

            // T2: approved and planned for later tonight; "Cancel" ends it before it starts.
            session.isScheduled ->
                FloaterCard(modifier = Modifier.weight(1f).testTag(PlayingTonightTags.SCHEDULED_FLOATER)) {
                    Icon(Icons.Filled.DarkMode, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.startsAt?.let { tonightClockLabel(it) }?.let { "You're on at $it" } ?: "Planned for later tonight",
                            color = PynapliColors.TextPrimary,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text("In the Tonight list as \"Later\" until then", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                    PynapliButton("Cancel", onEnd, Modifier.testTag(PlayingTonightTags.END), style = PynapliButtonStyle.Secondary, size = PynapliButtonSize.Compact)
                }

            else ->
                FloaterCard(modifier = Modifier.weight(1f).testTag(PlayingTonightTags.LIVE_FLOATER)) {
                    Icon(Icons.Filled.DarkMode, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("You're live · ${intentLabel(session.intent, session.intentRaw)}", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${humanizeHostMode(session.hostMode)} · ${precisionLabel(session.locationPrecision)}",
                            color = PynapliColors.TextTertiary,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    PynapliButton("End", onEnd, Modifier.testTag(PlayingTonightTags.END), style = PynapliButtonStyle.Secondary, size = PynapliButtonSize.Compact)
                }
        }
    }
}

/**
 * Under the floater: the safety check-in entry (its status when a night is shared) and, while the
 * viewer is on Playing Tonight, Quick exit, which ends the session at once with no confirmation.
 */
@Composable
private fun TonightSafetyBar(
    safetyLabel: String,
    safetyAvailable: Boolean,
    showQuickExit: Boolean,
    onOpenSafety: () -> Unit,
    onQuickExit: () -> Unit,
) {
    if (!safetyAvailable && !showQuickExit) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (safetyAvailable) {
            PynapliPill(
                text = safetyLabel,
                selected = safetyLabel != SAFETY_ENTRY_LABEL,
                onClick = onOpenSafety,
                modifier = Modifier.testTag(PlayingTonightTags.SAFETY),
                leading = { Icon(Icons.Filled.Security, contentDescription = null, tint = PynapliColors.Accent, modifier = Modifier.size(14.dp)) },
            )
        }
        if (showQuickExit) {
            PynapliPill(
                text = "Quick exit",
                accent = PynapliColors.Danger,
                selected = true,
                onClick = onQuickExit,
                modifier = Modifier.testTag(PlayingTonightTags.QUICK_EXIT),
            )
        }
    }
}

private const val SAFETY_ENTRY_LABEL = "Share my night"

private fun safetyBarLabel(state: SafetyCheckInUiState?): String {
    val share = state?.share ?: return SAFETY_ENTRY_LABEL
    val due = share.checkInDueAtMillis?.let { " · due ${clockLabel(it)}" }.orEmpty()
    return when (share.status) {
        SafetyStatusUi.Ok -> "Sharing$due"
        SafetyStatusUi.Due -> "Check in now"
        SafetyStatusUi.Overdue -> "Check-in overdue"
    }
}

@Composable
private fun FloaterCard(
    modifier: Modifier = Modifier,
    leadingDashed: Boolean = false,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(
        modifier =
            modifier
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised.copy(alpha = 0.92f))
                .border(
                    1.dp,
                    if (leadingDashed) PynapliColors.Border else PynapliColors.Accent.copy(alpha = 0.35f),
                    PynapliShape.CardShape,
                ).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

// ── Draggable sheet (phone) and the feed it carries ───────────────────────────
@Composable
private fun TonightSheet(
    height: Dp,
    onDragUp: () -> Unit,
    onDragDown: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .height(height)
                .clip(PynapliShape.SheetShape)
                .background(PynapliColors.Surface)
                .border(
                    width = 1.dp,
                    color = PynapliColors.Border,
                    shape = PynapliShape.SheetShape,
                ),
    ) {
        // Drag handle: drag up/down cycles snap points.
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { _, dragAmount ->
                            if (dragAmount < -6f) onDragUp()
                            if (dragAmount > 6f) onDragDown()
                        }
                    }.padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(PynapliShape.PillShape)
                        .background(PynapliColors.Border),
            )
        }
        content()
    }
}

/** Header, intent filters and the session list; carried by the phone sheet and the wide panel. */
@Composable
private fun TonightFeed(
    state: PlayingTonightUiState,
    onIntentSelected: (TonightIntent?) -> Unit,
    onOpenFilters: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
    onViewModeSelected: (TonightViewMode) -> Unit,
    onShowAll: () -> Unit,
    onShowEveryone: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val listed = state.listedItems
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Playing Tonight", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                text = "${listed.size}",
                color = PynapliColors.TextSecondary,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .clip(PynapliShape.PillShape)
                        .background(PynapliColors.SurfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Spacer(Modifier.weight(1f))
            // T1: Grindr's Right Now list/map toggle, remembered while the app runs.
            PynapliPill(
                text = "Map",
                selected = state.viewMode == TonightViewMode.Map,
                onClick = { onViewModeSelected(TonightViewMode.Map) },
                modifier = Modifier.wideChipHeight().testTag(PlayingTonightTags.VIEW_MAP),
            )
            PynapliPill(
                text = "List",
                selected = state.viewMode == TonightViewMode.List,
                onClick = { onViewModeSelected(TonightViewMode.List) },
                modifier = Modifier.wideChipHeight().testTag(PlayingTonightTags.VIEW_LIST),
            )
        }

        // T2: "Matches you" (sessions looking for someone like you, and, if your own session is looking
        // for someone, only them) or "Everyone". The server decides who matches.
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PynapliPill(
                text = "Matches you",
                selected = !state.showEveryone,
                onClick = { onShowEveryone(false) },
                modifier = Modifier.wideChipHeight().testTag(PlayingTonightTags.MATCHES_YOU),
            )
            PynapliPill(
                text = "Everyone",
                selected = state.showEveryone,
                onClick = { onShowEveryone(true) },
                modifier = Modifier.wideChipHeight().testTag(PlayingTonightTags.EVERYONE),
            )
        }

        if (state.selectedBubbleKeys.isNotEmpty()) {
            // A tapped bubble narrows the list to its sessions until "Show all".
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = state.selectedPlaceLabel?.let { "${bubbleLabel(listed.size)} in $it" } ?: "${bubbleLabel(listed.size)} in this area",
                    color = PynapliColors.Accent,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).testTag(PlayingTonightTags.BUBBLE_SELECTION),
                )
                PynapliPill(
                    text = "Show all",
                    onClick = onShowAll,
                    modifier = Modifier.wideChipHeight().testTag(PlayingTonightTags.SHOW_ALL),
                )
            }
        }

        IntentFilterRow(
            selected = state.intentFilter,
            onSelected = onIntentSelected,
            filtersActiveCount = state.feedFilters.activeCount,
            onOpenFilters = onOpenFilters,
        )

        if (listed.isEmpty() && state.isLoading) {
            Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
            }
        } else if (listed.isEmpty() && !state.showEveryone && state.everyoneWouldShowMore) {
            // T2 honest empty state: people are out tonight, just not looking for someone like you.
            PynapliEmptyState(
                icon = Icons.Filled.DarkMode,
                title = "Nobody tonight is looking for someone like you yet",
                subtitle = "Others are out tonight. See everyone instead.",
                actionLabel = "Show everyone",
                onAction = { onShowEveryone(true) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag(PlayingTonightTags.NO_MATCHES),
            )
        } else if (listed.isEmpty()) {
            PynapliEmptyState(
                icon = Icons.Filled.DarkMode,
                title = "Nobody here yet",
                subtitle = "When someone nearby starts a night out, they'll show up here.",
                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().testTag(PlayingTonightTags.LIST)) {
                items(listed, key = { it.sessionId }) { item ->
                    TonightSessionRow(item = item, onOpenProfile = onOpenProfile, onMessage = onMessage)
                }
            }
        }
    }
}

@Composable
private fun IntentFilterRow(
    selected: TonightIntent?,
    onSelected: (TonightIntent?) -> Unit,
    filtersActiveCount: Int,
    onOpenFilters: () -> Unit,
) {
    // Scrolls rather than squeezing: five pills overflow the wide-window side panel (and a phone)
    // once text is enlarged.
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PynapliPill(
            text = "All",
            selected = selected == null,
            onClick = { onSelected(null) },
            modifier = Modifier.testTag(PlayingTonightTags.intentPill("All")),
        )
        TonightIntent.entries.forEach { intent ->
            PynapliPill(
                text = intent.label,
                selected = selected == intent,
                onClick = { onSelected(intent) },
                modifier = Modifier.testTag(PlayingTonightTags.intentPill(intent.label)),
            )
        }
        PynapliPill(
            text = if (filtersActiveCount == 0) "Filters" else "Filters · $filtersActiveCount",
            selected = filtersActiveCount > 0,
            onClick = onOpenFilters,
            modifier = Modifier.testTag(PlayingTonightTags.FILTERS),
        )
    }
}

/** One session row: the feed's, and the T4c "Here now" roster's (whose rows carry no distance). */
@Composable
internal fun TonightSessionRow(
    item: TonightFeedItemUi,
    onOpenProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable { onOpenProfile(item.userId) }
                .testTag(PlayingTonightTags.row(item.sessionId))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box {
            Box(
                modifier =
                    Modifier
                        .size(44.dp)
                        .clip(PynapliShape.CardShape)
                        .background(PynapliColors.SurfaceRaised),
            ) {
                // Prefer the (approved) session photo when attached; fall back to the profile thumbnail.
                (item.photoUrl ?: item.thumbnailUrl)?.let {
                    AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            if (item.online) {
                OnlineDot(size = 9.dp, modifier = Modifier.align(Alignment.TopStart))
            }
            item.linkedPartner?.let { partner ->
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(20.dp)
                            .clip(PynapliShape.SmallShape)
                            .background(PynapliColors.Surface)
                            .border(1.5.dp, PynapliColors.Accent, PynapliShape.SmallShape)
                            // The mark beside the name is hidden from screen readers; the mini says it.
                            .semantics { contentDescription = partnerMiniDescription(age = partner.age, gender = partner.gender) },
                ) {
                    partner.thumbnailUrl?.let {
                        AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(item.displayName, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                item.distanceLabel?.let {
                    Text("· $it", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                }
                // The partner's own "34 · W" mark, the Grid tile's look; the 20 dp mini has no room under it.
                item.linkedPartner
                    ?.let { partnerMiniCaption(age = it.age, gender = it.gender) }
                    ?.let { PartnerMarkCaption(caption = it, tag = PlayingTonightTags.partnerCaption(item.sessionId)) }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                // T2: a session planned for later tonight, at the viewer's local time.
                item.startsAt?.let { startsAt ->
                    Text(
                        text = tonightLaterLabel(startsAt),
                        color = PynapliColors.Accent,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag(PlayingTonightTags.later(item.sessionId)),
                    )
                }
                IntentBadge(item.intent, item.intentRaw)
                HostModePill(item.hostMode)
            }
            item.note?.let {
                Spacer(Modifier.height(6.dp))
                Text("\"$it\"", color = PynapliColors.TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }

        Box(
            modifier =
                Modifier
                    .size(pynapliIconButtonSize(32.dp))
                    .clip(PynapliShape.CardShape)
                    .background(PynapliColors.SurfaceRaised)
                    .border(1.dp, PynapliColors.Border, PynapliShape.CardShape)
                    .handCursor()
                    .clickable { onMessage(item.userId) }
                    .testTag(PlayingTonightTags.message(item.sessionId)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Message ${item.displayName}", tint = PynapliColors.TextSecondary, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun IntentBadge(
    intent: TonightIntent?,
    raw: String,
) {
    val color =
        when (intent) {
            TonightIntent.Solo -> PynapliColors.Info
            TonightIntent.Together -> PynapliColors.Accent
            TonightIntent.Social -> PynapliColors.Success
            TonightIntent.Event -> PynapliColors.Warning
            null -> PynapliColors.TextSecondary
        }
    Text(
        text = intentLabel(intent, raw),
        color = color,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier =
            Modifier
                .clip(PynapliShape.PillShape)
                .background(color.copy(alpha = 0.12f))
                .border(1.dp, color.copy(alpha = 0.30f), PynapliShape.PillShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun HostModePill(hostMode: String) {
    Text(
        text = humanizeHostMode(hostMode),
        color = PynapliColors.TextSecondary,
        style = MaterialTheme.typography.labelSmall,
        modifier =
            Modifier
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.Surface)
                .border(1.dp, PynapliColors.Border, PynapliShape.PillShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

private fun intentLabel(
    intent: TonightIntent?,
    raw: String,
): String = intent?.label ?: raw.replaceFirstChar { it.uppercase() }

private fun humanizeHostMode(hostMode: String): String =
    when (hostMode) {
        "hosting" -> "Hosting"
        "traveling" -> "Traveling"
        "public_meet_first" -> "Public meet first"
        else -> hostMode.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

internal object PlayingTonightTags {
    const val SCREEN = "tonight-screen"
    const val SAFETY = "tonight-safety"
    const val SAFETY_SHEET = "tonight-safety-sheet"
    const val QUICK_EXIT = "tonight-quick-exit"
    const val BACK = "tonight-back"
    const val LIST = "tonight-list"
    const val FILTERS = "tonight-filters"
    const val FILTERS_SHEET = "tonight-filters-sheet"
    const val FILTERS_APPLY = "tonight-filters-apply"
    const val LIVE_FLOATER = "tonight-live-floater"
    const val START = "tonight-start"
    const val END = "tonight-end"
    const val APPROVAL = "tonight-approval"
    const val APPROVE = "tonight-approve"
    const val DECLINE = "tonight-decline"
    const val WAITING = "tonight-waiting"
    const val NOTICE = "tonight-notice"
    const val ERROR = "tonight-error"
    const val MAP = "tonight-map"
    const val MAP_RECENTRE = "tonight-map-recentre"
    const val VIEW_MAP = "tonight-view-map"
    const val VIEW_LIST = "tonight-view-list"
    const val SHOW_ALL = "tonight-show-all"
    const val BUBBLE_SELECTION = "tonight-bubble-selection"
    const val MATCHES_YOU = "tonight-matches-you"
    const val EVERYONE = "tonight-everyone"
    const val NO_MATCHES = "tonight-no-matches"
    const val SCHEDULED_FLOATER = "tonight-scheduled-floater"

    fun later(sessionId: String): String = "tonight-later-$sessionId"

    fun partnerCaption(sessionId: String): String = "tonight-partner-caption-$sessionId"

    fun bubble(key: String): String = "tonight-bubble-$key"

    fun row(sessionId: String): String = "tonight-row-$sessionId"

    fun message(sessionId: String): String = "tonight-message-$sessionId"

    fun intentPill(label: String): String = "tonight-pill-$label"
}

private const val TONIGHT_PARTNER_REFETCH_MILLIS = 15_000L
private const val TONIGHT_NOTICE_VISIBLE_MILLIS = 5_000L

private const val TONIGHT_FEED_REFETCH_MILLIS = 60_000L
