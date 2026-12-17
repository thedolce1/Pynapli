package com.pynapli.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.conversation.ConversationSheet
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.design.closeOnEscape
import com.pynapli.app.grid.GridLinkedPartnerUi
import com.pynapli.app.grid.profileLinkActionFor
import com.pynapli.app.match.MatchCelebrationScreen
import com.pynapli.app.match.MatchCelebrationStateHolder
import com.pynapli.app.match.MatchCelebrationUi
import com.pynapli.app.profile.LikeBackUi
import com.pynapli.app.profile.ProfileDetailSheet
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.app.profilelink.ProfileLinksStateHolder
import com.pynapli.app.psync.PsyncSessionScreen
import com.pynapli.app.psync.PsyncStateHolder
import com.pynapli.app.swipe.toProfileCardUi
import com.pynapli.app.tonight.PlayingTonightStateHolder
import com.pynapli.shared.network.PsyncStreamClient
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The full-screen overlays + bottom sheets that sit above [PynapliApp]'s main shell (extracted
 * from App.kt): the Playing Tonight surface, the Psync session surface (with its realtime stream
 * collection scoped to the open overlay), the Messages profile-peek sheet, and the standalone
 * conversation sheet. Behavior-preserving — moved verbatim, with the shell's `tonightVisible` /
 * `psyncVisible` writes replaced by dismiss callbacks. Per-surface UI state is collected from the
 * passed holders, so the shell no longer threads those values.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PynapliOverlays(
    tonightVisible: Boolean,
    onTonightDismiss: () -> Unit,
    psyncVisible: Boolean,
    onPsyncDismiss: () -> Unit,
    onPsyncOpenStore: () -> Unit = {},
    onPsyncOpenProfileHub: () -> Unit = {},
    psyncTravelCityName: String? = null,
    // P-4 L4: the viewer's own tags for the Psync cards' "In common", and the presence socket for their live
    // dots (null: no live dots) with the app's visibility.
    psyncViewerTags: com.pynapli.shared.profile.ProfileTagSet? = null,
    psyncPresenceClient: com.pynapli.shared.network.PresenceStreamClient? = null,
    psyncAppVisible: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true),
    lifestyleFiltersAllowed: Boolean = true,
    // T1: where the Tonight map opens (travel point, else the last sent cell); null lets it pick.
    tonightViewerCentre: com.pynapli.app.location.MapPoint? = null,
    // T2: opens the existing photo verification (null when this shell has none).
    onTonightOpenPhotoVerification: (() -> Unit)? = null,
    selectedTab: PynapliTab,
    playingTonightStateHolder: PlayingTonightStateHolder?,
    psyncStateHolder: PsyncStateHolder?,
    psyncStreamClient: PsyncStreamClient?,
    profileDetailStateHolder: ProfileDetailStateHolder,
    conversationStateHolder: ConversationStateHolder,
    profileLinksStateHolder: ProfileLinksStateHolder,
    authStateHolder: AuthStateHolder,
    appSettingsStateHolder: AppSettingsStateHolder,
    conversationActions: ConversationActions,
    onPickConversationPhoto: () -> Unit,
    scope: CoroutineScope,
    activityStateHolder: ActivityStateHolder? = null,
    matchCelebrationStateHolder: MatchCelebrationStateHolder? = null,
) {
    val authState by authStateHolder.state.collectAsState()
    val conversationState by conversationStateHolder.state.collectAsState()
    val profileDetailState by profileDetailStateHolder.state.collectAsState()
    val profileLinksState by profileLinksStateHolder.state.collectAsState()
    val appSettingsState by appSettingsStateHolder.state.collectAsState()
    val conversationShownInline = selectedTab == PynapliTab.Messages && conversationState.visible
    // True while the profile peek on screen was opened from a Psync deck card.
    var psyncProfileOpen by remember { mutableStateOf(false) }

    if (tonightVisible && playingTonightStateHolder != null) {
        // System back (gesture/hardware) closes the full-screen overlay instead of falling
        // through to the Activity — otherwise the only exit is the small top-left back button.
        //
        // BackHandler is @Deprecated in CMP 1.11 ("Use NavigationEvent instead") and we are
        // deliberately staying on it. Investigated 2026-07-27, do not "fix" the warning without
        // re-checking these three facts:
        //
        //  1. The deprecation is WARNING level (no DeprecationLevel argument), so this still
        //     compiles and works on all five targets we build.
        //  2. NavigationEventHandler is NOT in org.jetbrains.compose.ui:ui-backhandler. It lives in
        //     androidx.navigationevent:navigationevent-compose, which is not on our classpath, and
        //     whose non-Android source sets are commonStubs that throw NotImplementedError:
        //     "Implemented only in JetBrains fork. Please use
        //     org.jetbrains.navigationevent:navigationevent-compose instead." Adopting it would
        //     break back handling on iOS, wasm and desktop at RUNTIME, not compile time.
        //  3. That JetBrains fork returns zero results on Maven Central — it ships only from a
        //     JetBrains dev channel, which the stable-releases-only policy in
        //     docs/OFFICIAL_TECH_REFERENCE_GUIDE.md rules out.
        //
        // The warning is intentionally left un-suppressed: it is the reminder to revisit once the
        // JetBrains artifact reaches a stable Maven Central release.
        BackHandler(onBack = onTonightDismiss)
        // Playing Tonight map surface, opened from the Grid header moon button. Profile/
        // message taps close the overlay and reuse the existing profile-detail path
        // (PLAYING_TONIGHT_SPEC: "tapping opens the relevant individual profile/session").
        com.pynapli.app.tonight.PlayingTonightScreen(
            stateHolder = playingTonightStateHolder,
            viewerUserId = authState.session?.userId,
            lifestyleFiltersAllowed = lifestyleFiltersAllowed,
            viewerMapCentre = tonightViewerCentre,
            onOpenPhotoVerification = onTonightOpenPhotoVerification,
            distanceUnit = appSettingsState.settings.distanceUnit,
            onBack = onTonightDismiss,
            onOpenProfile = { userId ->
                onTonightDismiss()
                scope.launch {
                    profileDetailStateHolder.openFromTonight(userId)
                }
            },
            onMessage = { userId ->
                onTonightDismiss()
                scope.launch {
                    profileDetailStateHolder.openFromTonight(userId)
                }
            },
            modifier = Modifier.fillMaxSize().closeOnEscape(onTonightDismiss),
        )
    }

    if (psyncVisible && psyncStateHolder != null) {
        BackHandler(onBack = onPsyncDismiss)
        // Psync synchronized-swipe surface, opened from the Swipe header (PSYNC_SPEC: Psync
        // lives in the Swipe/partner flow, not its own tab).
        psyncStreamClient?.let { client ->
            // Convenience realtime: refetch canonical state when the partner's side changes.
            // Scoped to the open overlay — leaving composition cancels the socket.
            LaunchedEffect(psyncStateHolder, client) {
                client.connect().collect { delta -> psyncStateHolder.onRealtimeDelta(delta.sessionId, delta.type) }
            }
        }
        psyncPresenceClient?.let { client ->
            // P-4 L4: live online dots on the Psync deck (S2-7, as on the Swipe deck). Scoped to the open
            // overlay, and the socket is open only while the deck is live.
            LaunchedEffect(psyncStateHolder, client) {
                com.pynapli.app.psync
                    .PsyncPresenceStreamCoordinator(client, psyncStateHolder, psyncAppVisible)
                    .run()
            }
        }
        // Realtime is a convenience and the stream does not replay what it missed while the socket
        // was down. While the viewer is waiting on their partner, refetch on a slow timer so the
        // screen always catches up (CLAUDE.md: HTTP fetch is canonical).
        val psyncWaiting =
            psyncStateHolder.state
                .collectAsState()
                .value.waitingOnPartner
        LaunchedEffect(psyncStateHolder, psyncWaiting) {
            while (psyncWaiting) {
                delay(PSYNC_WAITING_REFETCH_MILLIS)
                psyncStateHolder.refresh()
            }
        }
        // A block or hide from the profile peek invalidates that card for both partners; the
        // server already drops it from the deck, so refetch and close the peek.
        LaunchedEffect(profileDetailState.blockedTargetUserId, profileDetailState.hiddenTargetUserId) {
            if (psyncProfileOpen && (profileDetailState.blockedTargetUserId != null || profileDetailState.hiddenTargetUserId != null)) {
                psyncProfileOpen = false
                profileDetailStateHolder.dismiss()
                psyncStateHolder.refresh()
            }
        }
        PsyncSessionScreen(
            stateHolder = psyncStateHolder,
            onBack = onPsyncDismiss,
            modifier = Modifier.fillMaxSize().closeOnEscape(onPsyncDismiss),
            distanceUnit = appSettingsState.settings.distanceUnit,
            // AC-3: Psync is a swipe deck, so opening a card (or its partner mini) is not a Viewed Me visit, as in
            // Swipe; the server believes it only for someone on the viewer's Psync deck (RecentlyDealtLookup).
            onOpenProfile = { card ->
                psyncProfileOpen = true
                scope.launch { profileDetailStateHolder.open(card.toProfileCardUi(), countsAsView = false) }
            },
            onOpenProfileById = { userId, displayName ->
                psyncProfileOpen = true
                scope.launch {
                    profileDetailStateHolder.openLinkedPartner(
                        GridLinkedPartnerUi(userId = userId, displayName = displayName),
                        countsAsView = false,
                    )
                }
            },
            onOpenConversationById = { conversationId, displayName ->
                scope.launch {
                    conversationStateHolder.openConversationById(
                        conversationId = conversationId,
                        viewerUserId = authState.session?.userId,
                        title = displayName ?: "Conversation",
                    )
                }
            },
            onOpenStore = onPsyncOpenStore,
            onOpenProfileHub = onPsyncOpenProfileHub,
            travelCityName = psyncTravelCityName,
            viewerTags = psyncViewerTags,
        )
    }

    // The Psync deck sits over whichever tab is underneath, and that tab only shows the peek for
    // profiles it opened itself, so the overlay hosts the peek for cards opened from the deck.
    val psyncOwnsProfilePeek = psyncVisible && psyncProfileOpen
    // Grid and Swipe host the peek themselves; Messages and Activity have no sheet of their own, so
    // without this a profile opened from an Activity tile, "View album" or a Messages avatar would
    // set the sheet state with nothing on screen (and pop up later on the Grid).
    val overlayOwnsProfilePeek = selectedTab == PynapliTab.Messages || selectedTab == PynapliTab.Activity
    // Likes You: a profile opened from a like offers "Like back", answered through Activity's own
    // like-back (same rules, pair likes, and the tile's done state).
    val activityState = activityStateHolder?.state?.collectAsState()?.value
    // P-3b R4: a like that lapsed or was already answered by a match offers nothing from the event; the
    // profile's own offer (R6) still applies.
    val likeBackEvent =
        profileDetailState.likeBackEventId
            ?.let { eventId -> activityState?.items?.firstOrNull { it.eventId == eventId } }
            ?.takeIf { event -> !event.matched && event.likeBackAvailable != false }
    // AC-7 (A20): a profile opened from an Activity row or tile offers "Remove from Activity" while that row is
    // still listed. It closes the sheet; Activity then shows the Undo.
    val removableActivityEvent =
        profileDetailState.removableActivityEventId
            ?.takeIf { selectedTab == PynapliTab.Activity && !psyncOwnsProfilePeek }
            ?.let { eventId -> activityState?.items?.firstOrNull { it.eventId == eventId } }
    if ((overlayOwnsProfilePeek || psyncOwnsProfilePeek) && profileDetailState.visible) {
        // Unified profile peek: the exact same ProfileDetailSheet as Grid/Swipe (one profile
        // experience app-wide), with block/report/hide and the shared sheet chrome.
        ProfileDetailSheet(
            state = profileDetailState,
            onDismiss = {
                psyncProfileOpen = false
                profileDetailStateHolder.dismiss()
            },
            onMessage = {
                val openedFromPsync = psyncProfileOpen
                psyncProfileOpen = false
                val card = profileDetailState.selectedCard
                profileDetailStateHolder.dismiss()
                // From Messages, "Message" just returns to the open thread; from Activity it starts
                // (or reopens) the conversation, as it does on the Grid.
                if (selectedTab == PynapliTab.Activity && !openedFromPsync && card != null) {
                    scope.launch { conversationStateHolder.openDirect(card = card, viewerUserId = authState.session?.userId) }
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
            onHide = {
                scope.launch { profileDetailStateHolder.hideProfile() }
            },
            onBlock = { choice ->
                scope.launch { profileDetailStateHolder.blockUser(choice.reason, choice.alsoBlockLinkedPartner) }
            },
            onReportAlbum = { albumId, category -> scope.launch { profileDetailStateHolder.submitAlbumReport(albumId, category) } },
            onReport = { category, note ->
                scope.launch { profileDetailStateHolder.submitReport(category, note) }
            },
            profileLinkAction =
                profileLinksState.profileLinkActionFor(
                    targetUserId = profileDetailState.profile?.userId ?: profileDetailState.selectedCard?.id,
                    viewerUserId = authState.session?.userId,
                ),
            onInviteProfileLink = {
                val targetUserId = profileDetailState.profile?.userId ?: profileDetailState.selectedCard?.id
                if (targetUserId != null) {
                    scope.launch { profileLinksStateHolder.createInvitation(targetUserId) }
                }
            },
            onOpenLinkedPartner = { partner ->
                scope.launch { profileDetailStateHolder.openLinkedPartner(partner) }
            },
            distanceUnit = appSettingsState.settings.distanceUnit,
            onToggleFavorite = { scope.launch { profileDetailStateHolder.toggleFavorite() } },
            likeBack =
                likeBackEvent?.let { event -> LikeBackUi(done = event.eventId in activityState?.likedBackEventIds.orEmpty()) }
                    ?: profileDetailState.profileLikeBackOffer,
            onLikeBack = {
                val event = likeBackEvent
                // From a Likes You card (a couple's card answers the couple, in one call); otherwise the
                // profile's own individual like-back.
                if (event != null && activityStateHolder != null) {
                    scope.launch { activityStateHolder.likeBack(event) }
                } else {
                    scope.launch { profileDetailStateHolder.likeBack() }
                }
            },
            onRemoveFromActivity =
                if (removableActivityEvent != null && activityStateHolder != null) {
                    {
                        profileDetailStateHolder.dismiss()
                        scope.launch { activityStateHolder.removeFromActivity(removableActivityEvent.eventId) }
                    }
                } else {
                    null
                },
        )
    }

    if (conversationState.visible && !conversationShownInline) {
        ConversationSheet(
            state = conversationState,
            onDismiss = conversationActions.dismiss,
            onDraftChanged = conversationActions.onDraftChanged,
            onSend = conversationActions.onSend,
            onLoadOlder = conversationActions.onLoadOlder,
            linkedPartnerUserId = profileLinksState.current?.otherUserId,
            onInvitePartner = conversationActions.onInvitePartner,
            onAcceptInvite = conversationActions.onAcceptInvite,
            onDeclineInvite = conversationActions.onDeclineInvite,
            onLeaveConversation = conversationActions.onLeave,
            onDeleteMessage = conversationActions.onDeleteMessage,
            onReportMessage = conversationActions.onReportMessage,
            onOpenStore = conversationActions.onOpenStore,
            viewOnceCallbacks = conversationActions.viewOnce,
            pendingMessageActions = conversationActions.pendingMessages,
            onRevealMedia = conversationActions.onRevealMedia,
            onPickPhoto = onPickConversationPhoto,
            metInPersonCallbacks = conversationActions.metInPerson,
            onUnmatch = conversationActions.onUnmatch,
            onUnmatchAndReport = conversationActions.onUnmatchAndReport,
            onBlockParticipant = conversationActions.onBlockParticipant,
            onReportParticipant = conversationActions.onReportParticipant,
            // A chat opened from Grid, Activity, Swipe or Psync is the place someone may need to
            // block or report. The tab underneath hosts the profile peek (Grid/Swipe) or this
            // overlay does (Activity), so close the chat and open their profile there; its
            // Message button brings the chat straight back.
            onOpenParticipantProfile = { participant ->
                conversationActions.dismiss()
                scope.launch { profileDetailStateHolder.open(participant.toConversationProfileCardUi()) }
            },
        )
    }

    // Last, so it sits over every tab and full-screen overlay: the "It's a match" moment for whichever
    // side of the match this person is on. Sheets render in their own window above it, so the moment
    // waits (unseen, no haptic) while the chat sheet or a profile peek is open.
    matchCelebrationStateHolder?.let { holder ->
        MatchCelebrationOverlay(
            holder = holder,
            deferred = (conversationState.visible && !conversationShownInline) || profileDetailState.visible,
            matchAlertsOn = appSettingsState.settings.matchNotifications,
            showNames = appSettingsState.settings.notificationDetail == AppSettings.NOTIFICATION_STANDARD,
            onSendMessage = { celebration ->
                scope.launch {
                    conversationStateHolder.openSwipeMatch(match = celebration.toMatchDto(), viewerUserId = authState.session?.userId)
                }
            },
            scope = scope,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MatchCelebrationOverlay(
    holder: MatchCelebrationStateHolder,
    deferred: Boolean,
    matchAlertsOn: Boolean,
    showNames: Boolean,
    onSendMessage: (MatchCelebrationUi) -> Unit,
    scope: CoroutineScope,
) {
    val celebration =
        holder.state
            .collectAsState()
            .value.current ?: return
    if (deferred) return
    // Shown (or deliberately not shown, with match alerts off): either way it is seen, once.
    // The mark runs in the app scope, so closing the moment quickly never cancels it.
    LaunchedEffect(celebration.primaryMatchId, matchAlertsOn) {
        scope.launch { holder.markShown(celebration) }
        if (!matchAlertsOn) holder.dismiss()
    }
    if (!matchAlertsOn) return
    BackHandler(onBack = holder::dismiss)
    MatchCelebrationScreen(
        celebration = celebration,
        showNames = showNames,
        onSendMessage = {
            holder.dismiss()
            onSendMessage(celebration)
        },
        onKeepSwiping = holder::dismiss,
    )
}

// How often a Psync screen that is waiting on the partner refetches, in case a realtime update was missed.
private const val PSYNC_WAITING_REFETCH_MILLIS = 15_000L
