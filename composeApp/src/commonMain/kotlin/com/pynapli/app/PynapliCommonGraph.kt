package com.pynapli.app

import com.pynapli.app.activity.ActivityRealtimeCoordinator
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.activity.ApiActivityFeedRepository
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.auth.SocialSignInProvider
import com.pynapli.app.conversation.ApiConversationRepository
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.design.PynapliToastBus
import com.pynapli.app.grid.ApiFavoritesRepository
import com.pynapli.app.grid.ApiGridFeedRepository
import com.pynapli.app.grid.ApiSavedGridFilterRepository
import com.pynapli.app.grid.FavoritesStateHolder
import com.pynapli.app.grid.GridFilterStore
import com.pynapli.app.grid.GridPresenceStreamCoordinator
import com.pynapli.app.grid.GridSnapshotStore
import com.pynapli.app.grid.GridStateHolder
import com.pynapli.app.grid.NoOpGridFilterStore
import com.pynapli.app.grid.NoOpGridSnapshotStore
import com.pynapli.app.grid.SavedGridFilterStateHolder
import com.pynapli.app.location.ApiLocationUpdateRepository
import com.pynapli.app.location.ApiTravelLocationRepository
import com.pynapli.app.location.LocationStateHolder
import com.pynapli.app.location.TravelLocationStateHolder
import com.pynapli.app.match.ApiMatchCelebrationRepository
import com.pynapli.app.match.MatchCelebrationStateHolder
import com.pynapli.app.media.ApiMediaAlbumsRepository
import com.pynapli.app.media.MediaAlbumsStateHolder
import com.pynapli.app.messages.ApiMessagesRepository
import com.pynapli.app.messages.MessagesRealtimeCoordinator
import com.pynapli.app.messages.MessagesStateHolder
import com.pynapli.app.notifications.MessageNotificationTray
import com.pynapli.app.notifications.NoOpMessageNotificationTray
import com.pynapli.app.onboarding.ApiOnboardingProfileRepository
import com.pynapli.app.onboarding.GenderGateStateHolder
import com.pynapli.app.onboarding.OnboardingStateHolder
import com.pynapli.app.presence.PresenceHeartbeat
import com.pynapli.app.profile.ApiPublicProfileRepository
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.app.profile.toProfileTagSet
import com.pynapli.app.profilehub.ApiProfileHubRepository
import com.pynapli.app.profilehub.ProfileHubStateHolder
import com.pynapli.app.profilelink.ApiProfileLinksRepository
import com.pynapli.app.profilelink.ProfileLinksStateHolder
import com.pynapli.app.psync.ApiPsyncRepository
import com.pynapli.app.store.ApiStoreRepository
import com.pynapli.app.store.StorePurchaseGateway
import com.pynapli.app.store.StoreStateHolder
import com.pynapli.app.swipe.ApiSavedSwipeFilterRepository
import com.pynapli.app.swipe.NoOpSwipeActionQueueStore
import com.pynapli.app.swipe.SavedSwipeFilterStateHolder
import com.pynapli.app.swipe.SwipeActionQueueStore
import com.pynapli.app.swipe.SwipeRepository
import com.pynapli.app.swipe.SwipeStateHolder
import com.pynapli.app.tonight.ApiTonightRepository
import com.pynapli.app.tonight.PlayingTonightStateHolder
import com.pynapli.app.verification.ApiPhotoVerificationRepository
import com.pynapli.app.verification.PhotoVerificationStateHolder
import com.pynapli.shared.core.result.runCatchingCancellable
import com.pynapli.shared.network.ActivityStreamClient
import com.pynapli.shared.network.KtorMediaByteUploader
import com.pynapli.shared.network.MessageStreamClient
import com.pynapli.shared.network.PresenceStreamClient
import com.pynapli.shared.network.PsyncStreamClient
import com.pynapli.shared.network.PynapliApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Every state holder that is built from the API client and nothing platform-specific.
 *
 * `AndroidAppGraph` and `WebAppGraph` used to construct these independently — 30 of ~35 dependencies
 * were written twice, identically. That is not a theoretical cost: the two drifted, and the git
 * history carries the correction ("realtime coordinators ARE wired on web"). Playing Tonight and
 * Psync were Android-only for the same reason — the web shell simply had not been updated, not
 * because a browser cannot do them.
 *
 * The seam is the constructor: anything a platform genuinely owns is passed in (its storage, its
 * purchase gateway, its WebSocket clients), and everything downstream of the API client is built
 * here once. A shell that forgets a platform piece now fails to compile instead of quietly shipping
 * a surface the other platform has.
 *
 * Deliberately NOT here: the session/auth chain (`sessionStore` -> `apiClient` ->
 * `StoredSessionRefresher` -> `AuthStateHolder`). Its inputs differ per platform in ways that are
 * real — App Check provider, device id, and Android's logout hook that unregisters the push device —
 * so it stays in each shell. Consolidating that is a separate change with a genuine design decision
 * in it, not mechanical de-duplication.
 */
class PynapliCommonGraph(
    apiClient: PynapliApiClient,
    /** Platform storage: SQLDelight on Android, absent on web until a localStorage snapshot earns it. */
    gridSnapshotStore: GridSnapshotStore = NoOpGridSnapshotStore,
    /** The Grid's filters across cold starts: SQLDelight app_meta on mobile, localStorage on web. */
    gridFilterStore: GridFilterStore = NoOpGridFilterStore,
    swipeQueueStore: SwipeActionQueueStore = NoOpSwipeActionQueueStore,
    /** The solo Swipe deck's filters across cold starts (S2-6b): app_meta on mobile, localStorage on web, a file on desktop. */
    swipeFilterStore: com.pynapli.app.swipe.SwipeFilterStore = com.pynapli.app.swipe.NoOpSwipeFilterStore,
    /**
     * Android wraps the API repository with a debug fault injector for the connected swipe QA, so the
     * repository itself is a platform input rather than something built here.
     */
    swipeRepository: SwipeRepository =
        com.pynapli.app.swipe
            .ApiSwipeRepository(apiClient),
    /** Play Billing on Android; web passes an unavailable gateway (Store is read-only there). */
    storePurchaseGateway: StorePurchaseGateway,
    /**
     * Realtime convenience channels. Browsers cannot set WebSocket headers, so the clients are built
     * per platform (`buildAndroid*` / `buildWeb*`) and injected. Required rather than nullable: both
     * shells wire all three today, and making them optional would re-open the exact gap this class
     * exists to close — a platform silently missing a stream and nobody noticing.
     */
    presenceStreamClient: PresenceStreamClient,
    activityStreamClient: ActivityStreamClient,
    messageStreamClient: MessageStreamClient,
    /**
     * "Continue with Google / Apple" for this platform (Settings > Sign-in methods links with it).
     * Required for the same reason as the streams: a shell that forgot it would silently drop the
     * feature. Shells without an integration pass `UnavailableSocialSignInProvider`, and must hand
     * the same instance to their `AuthStateHolder`.
     */
    socialSignInProvider: SocialSignInProvider,
    /**
     * MC-5 (M22): the OS tray's per-chat message notifications, cleared once a chat is read or ends. Android clears
     * its drawn notifications; the other shells draw none of their own (iOS clearing by its collapse id is a shell
     * follow-up), so they keep the no-op.
     */
    messageNotificationTray: MessageNotificationTray = NoOpMessageNotificationTray,
) {
    /**
     * UI-4: the app-wide toast channel (design/PynapliToast.kt), a SharedFlow of one-off messages. One instance: a
     * state holder that wants to toast takes it in its constructor here, and the shell's one host shows it.
     */
    val toastBus: PynapliToastBus = PynapliToastBus()

    val gridStateHolder: GridStateHolder =
        GridStateHolder(
            // G3-C "Browse a city": the browse token rides on every Grid request while browsing.
            repository = ApiGridFeedRepository(apiClient, browseToken = { travelLocationStateHolder.browseToken }),
            snapshotStore = gridSnapshotStore,
            filterStore = gridFilterStore,
            isBrowsing = { travelLocationStateHolder.browseToken != null },
            onBrowseTokenRejected = { travelLocationStateHolder.onBrowseTokenRejected() },
        )

    val savedGridFilterStateHolder = SavedGridFilterStateHolder(ApiSavedGridFilterRepository(apiClient))

    val favoritesStateHolder = FavoritesStateHolder(ApiFavoritesRepository(apiClient))

    val savedSwipeFilterStateHolder = SavedSwipeFilterStateHolder(ApiSavedSwipeFilterRepository(apiClient))

    // Travel mode covers both surfaces: a change from either screen leaves the other's cards stale.
    val travelLocationStateHolder: TravelLocationStateHolder =
        TravelLocationStateHolder(
            repository = ApiTravelLocationRepository(apiClient),
            onTravelChanged = {
                swipeStateHolder.markStale()
                gridStateHolder.invalidate()
            },
        )

    /** "Share my night" safety check-in: the Tonight safety sheet and the Safety center share it. */
    val safetyCheckInStateHolder =
        com.pynapli.app.safetycheckin.SafetyCheckInStateHolder(
            com.pynapli.app.safetycheckin
                .ApiSafetyCheckInRepository(apiClient),
        )

    val playingTonightStateHolder =
        PlayingTonightStateHolder(
            ApiTonightRepository(apiClient),
            safetyCheckIn = safetyCheckInStateHolder,
            // T4c: while a venue check-in is held, the location is reported at least every 5 minutes.
            // A lambda: locationStateHolder is declared further down.
            locationHeartbeat = { held -> locationStateHolder.setCheckInHeartbeat(held) },
            isTravelling = { travelLocationStateHolder.state.value.current != null },
        )

    /** The per-viewer `PsyncStateHolder` is built in `PynapliApp` from this. */
    val psyncRepository = ApiPsyncRepository(apiClient)

    val profileHubStateHolder = ProfileHubStateHolder(ApiProfileHubRepository(apiClient))

    /** S2-4c: members without one of the five genders pick one before the main app (every shell). */
    val genderGateStateHolder = GenderGateStateHolder(ApiOnboardingProfileRepository(apiClient))

    // The peek's "in common" tags read the viewer's own profile from the Hub's loaded state.
    val profileDetailStateHolder =
        ProfileDetailStateHolder(
            repository = ApiPublicProfileRepository(apiClient),
            viewerTags = {
                profileHubStateHolder.state.value.me
                    ?.profile
                    ?.toProfileTagSet()
            },
        )

    val messagesStateHolder = MessagesStateHolder(ApiMessagesRepository(apiClient))

    // MC-4: a hidden app (web: a hidden tab, whose socket stays open) never marks the open chat read (M9); the inbox
    // row follows the open chat's read mark (M10) and leaves when the chat ends (M11, M20). MC-5 (M22): so does the
    // chat's tray notification.
    val conversationStateHolder =
        ConversationStateHolder(
            repository = ApiConversationRepository(apiClient, KtorMediaByteUploader()),
            onParticipantBlocked = profileDetailStateHolder::notifyBlocked,
            appVisible = { gridStateHolder.appVisible.value },
            onConversationRead = { conversationId ->
                messagesStateHolder.markConversationReadLocal(conversationId)
                // MC-5 (M22): the chat was read, so its tray notification goes.
                messageNotificationTray.clear(conversationId)
            },
            onConversationEnded = { conversationId ->
                messagesStateHolder.removeConversationLocal(conversationId)
                messageNotificationTray.clear(conversationId)
            },
        )

    val activityStateHolder = ActivityStateHolder(ApiActivityFeedRepository(apiClient))

    val locationStateHolder = LocationStateHolder(ApiLocationUpdateRepository(apiClient))

    val mediaAlbumsStateHolder =
        MediaAlbumsStateHolder(
            repository =
                ApiMediaAlbumsRepository(
                    apiClient = apiClient,
                    mediaByteUploader = KtorMediaByteUploader(),
                ),
        )

    /** "Hide from people you know" (Profile > Privacy). */
    val contactBlocksStateHolder =
        com.pynapli.app.contactblocks.ContactBlocksStateHolder(
            com.pynapli.app.contactblocks
                .ApiContactBlocksRepository(apiClient),
        )

    /** Settings > Sign-in methods: linking Google / Apple to the signed-in account. */
    val signInMethodsStateHolder =
        com.pynapli.app.profilehub.SignInMethodsStateHolder(
            repository =
                com.pynapli.shared.auth
                    .SocialIdentityRepository(apiClient),
            socialSignInProvider = socialSignInProvider,
        )

    val photoVerificationStateHolder =
        PhotoVerificationStateHolder(ApiPhotoVerificationRepository(apiClient, KtorMediaByteUploader()))

    // RT-5 D1: the joint couple selfie (Profile Hub > Partner > "Verify as a couple").
    val coupleVerificationStateHolder =
        PhotoVerificationStateHolder(ApiPhotoVerificationRepository(apiClient, KtorMediaByteUploader(), couple = true))

    val profileLinksStateHolder = ProfileLinksStateHolder(ApiProfileLinksRepository(apiClient))

    /** The app-wide "It's a match" moment, for both people in a match. */
    val matchCelebrationStateHolder = MatchCelebrationStateHolder(ApiMatchCelebrationRepository(apiClient))

    val swipeStateHolder: SwipeStateHolder =
        SwipeStateHolder(
            repository = swipeRepository,
            queueStore = swipeQueueStore,
            filterStore = swipeFilterStore,
            onMatch = matchCelebrationStateHolder::celebrate,
            browseToken = { travelLocationStateHolder.browseToken },
            onBrowseTokenRejected = { travelLocationStateHolder.onBrowseTokenRejected() },
            browsePlaceLabel = {
                travelLocationStateHolder.state.value.browse
                    ?.city
            },
            // LOC-1: a deck refused for lack of a location heals silently, as the Grid's refusal does.
            onLocationRequired = gridStateHolder::markServerLocationMissing,
        )

    val storeStateHolder =
        StoreStateHolder(
            repository = ApiStoreRepository(apiClient),
            purchaseGateway = storePurchaseGateway,
        )

    /** The Grid header's Boost control (G3-B): balance, countdown and activation, all server-decided. */
    val boostStateHolder =
        com.pynapli.app.boost.BoostStateHolder(
            com.pynapli.app.boost
                .ApiBoostRepository(apiClient),
        )

    /** Refetches canonical state when the app returns to the foreground; each shell calls [onAppForegrounded]. */
    val appResumeRefresher =
        AppResumeRefresher(
            refreshAll = {
                // Every refetch is silent: nothing flashes a spinner or an error over what the user
                // is reading, and a failure keeps the content on screen.
                // AC-2 badges (A6): a reconnect racing this resume (web: a wake) must not banner either.
                activityStateHolder.onAppResumed()
                coroutineScope {
                    // MC-4 (M10): quiet, so messages that came in while away (the push told them) don't banner now.
                    launch { messagesStateHolder.refreshSilently(announce = false) }
                    launch { conversationStateHolder.refreshOpenConversation() }
                    launch {
                        // AC-2 badges (A6): no banner for what came in while away (the push told them).
                        activityStateHolder.refreshSilently()
                        activityStateHolder.refreshSummarySilently(announce = false)
                    }
                    launch { profileLinksStateHolder.refreshSilently() }
                    // Plan, age verification and export status can all change while away.
                    launch { profileHubStateHolder.refreshSilently() }
                    launch { playingTonightStateHolder.refreshIfOnScreen() }
                    // A match made while away shows its moment now (once, across devices).
                    launch { matchCelebrationStateHolder.refresh() }
                    // A Boost that ended while away: its balance, countdown and report (G3-B).
                    launch { boostStateHolder.load() }
                    // The Grid on screen refreshes presence in place after a minute away and
                    // reorders only once its results expired (15 min), so a quick app switch never
                    // reshuffles the cards (composeApp/CLAUDE.md). Off screen, the tab return does it.
                    launch { gridStateHolder.refreshOnResume() }
                    // A Swipe deck older than 25 minutes is re-dealt (its session ends at 30); queued
                    // swipes are kept and replayed (S2-1). Only marks it stale: the screen reloads.
                    swipeStateHolder.markStaleIfDeckExpired()
                }
            },
            // MC-4 (M9): a quick tab switch inside the throttle still refetches (and marks read) the open chat whose
            // refetch was skipped while hidden, and the inbox, quietly. A full refresh above covers it otherwise.
            catchUp = {
                if (conversationStateHolder.catchUpAfterHidden()) messagesStateHolder.refreshSilently(announce = false)
            },
        )

    /** The app is visible again (Android onStart, iOS foreground, browser tab shown). */
    suspend fun onAppForegrounded(signedIn: Boolean) = appResumeRefresher.onForeground(signedIn)

    /**
     * The app went to the background or came back (Android onStop/onStart, iOS background/foreground, the browser
     * tab hidden/shown). AC-2: gates the in-app polls. MC-VO: going to the background closes an open view-once
     * photo HERE, synchronously, not from a Compose effect: a paused frame clock (Android) or a hidden tab (no
     * frames) could see visible go false and back to true without ever recomposing, leaving the photo up.
     */
    fun setAppVisible(visible: Boolean) {
        gridStateHolder.setAppVisible(visible)
        if (!visible) conversationStateHolder.closeViewOnce()
    }

    /**
     * MC-VO: focus left the app without it necessarily going to the background (Android onPause, iOS resigning
     * active, the browser window losing focus): an open view-once photo closes at once, its view already spent.
     */
    fun onAppLostFocus() = conversationStateHolder.closeViewOnce()

    val gridPresenceStreamCoordinator = GridPresenceStreamCoordinator(presenceStreamClient, gridStateHolder, favoritesStateHolder)

    // S2-7: live dots on the Swipe deck's top cards; its own socket, open only while Swipe is on screen.
    val swipePresenceStreamCoordinator =
        com.pynapli.app.swipe.SwipePresenceStreamCoordinator(
            client = presenceStreamClient,
            swipeStateHolder = swipeStateHolder,
            appVisible = gridStateHolder.appVisible,
        )

    // P-4 L4: the Psync deck's live dots use the same presence client (AppOverlays runs its coordinator).
    private val psyncPresenceStreamClient: PresenceStreamClient = presenceStreamClient

    val activityRealtimeCoordinator =
        ActivityRealtimeCoordinator(activityStreamClient, activityStateHolder, onMatch = matchCelebrationStateHolder::refresh)

    val messagesRealtimeCoordinator =
        MessagesRealtimeCoordinator(
            client = messageStreamClient,
            messagesStateHolder = messagesStateHolder,
            conversationStateHolder = conversationStateHolder,
        )

    /**
     * The [PynapliAppGraph] for this shell: every common holder plus the few pieces each shell owns
     * (auth, settings, deep links, onboarding, the Psync stream). Built here once so the Android, iOS,
     * web and desktop shells don't each repeat a 22-argument mapping.
     *
     * Every shell ships Playing Tonight and Psync, so [psyncStreamClient] is required: a shell that
     * forgot it used to hide Psync silently (web did, until 2026-11-10).
     */
    fun appGraph(
        authStateHolder: AuthStateHolder,
        appSettingsStateHolder: AppSettingsStateHolder,
        deepLinkStateHolder: AppDeepLinkStateHolder? = null,
        onboardingStateHolder: OnboardingStateHolder? = null,
        psyncStreamClient: PsyncStreamClient,
    ): PynapliAppGraph {
        // The heartbeat needs the shell's auth and onboarding state, which only arrive here.
        presenceHeartbeat =
            PresenceHeartbeat(
                send = heartbeatSender,
                signedIn = authStateHolder.state.map { it.authenticated },
                inSignupStepper = onboardingStateHolder?.state?.map { it.active } ?: flowOf(false),
                appVisible = gridStateHolder.appVisible,
            )
        // LOC-1: every fix is tied to the account signed in when it started (LocationStateHolder.beginFix).
        locationStateHolder.bindAccount {
            authStateHolder.state.value.session
                ?.userId
        }
        // MC-2: Block's "Also block {partner}" never names the viewer; the session is there before the Hub loads `me`.
        profileDetailStateHolder.bindViewer {
            authStateHolder.state.value.session
                ?.userId
        }
        return PynapliAppGraph(
            authStateHolder = authStateHolder,
            appSettingsStateHolder = appSettingsStateHolder,
            gridStateHolder = gridStateHolder,
            profileDetailStateHolder = profileDetailStateHolder,
            conversationStateHolder = conversationStateHolder,
            messagesStateHolder = messagesStateHolder,
            activityStateHolder = activityStateHolder,
            locationStateHolder = locationStateHolder,
            mediaAlbumsStateHolder = mediaAlbumsStateHolder,
            profileHubStateHolder = profileHubStateHolder,
            profileLinksStateHolder = profileLinksStateHolder,
            swipeStateHolder = swipeStateHolder,
            storeStateHolder = storeStateHolder,
            savedGridFilterStateHolder = savedGridFilterStateHolder,
            savedSwipeFilterStateHolder = savedSwipeFilterStateHolder,
            travelLocationStateHolder = travelLocationStateHolder,
            playingTonightStateHolder = playingTonightStateHolder,
            psyncRepository = psyncRepository,
            psyncStreamClient = psyncStreamClient,
            deepLinkStateHolder = deepLinkStateHolder,
            onboardingStateHolder = onboardingStateHolder,
            photoVerificationStateHolder = photoVerificationStateHolder,
            coupleVerificationStateHolder = coupleVerificationStateHolder,
            favoritesStateHolder = favoritesStateHolder,
            matchCelebrationStateHolder = matchCelebrationStateHolder,
            contactBlocksStateHolder = contactBlocksStateHolder,
            signInMethodsStateHolder = signInMethodsStateHolder,
            boostStateHolder = boostStateHolder,
            genderGateStateHolder = genderGateStateHolder,
            presenceStreamClient = psyncPresenceStreamClient,
            toastBus = toastBus,
        )
    }

    private val heartbeatSender = PresenceHeartbeat.sender(apiClient)

    /** Built by [appGraph] (it needs the shell's auth and onboarding state); started with the realtime jobs. */
    private var presenceHeartbeat: PresenceHeartbeat? = null

    /**
     * Starts the realtime coordinators (grid and swipe presence, activity, messages) in [scope] and returns their
     * jobs so the shell can cancel them when it goes to the background. Each coordinator reconnects on
     * its own; a cancellation is never swallowed (runCatchingCancellable).
     *
     * The Grid's 60 s liveness refresh rides along: it is a foreground-only loop too, so the same
     * background cancel on Android and iOS stops it (web gates it on tab visibility instead). So does
     * the presence heartbeat (plan G2), for the same reason.
     */
    fun startRealtime(scope: CoroutineScope): List<Job> =
        listOfNotNull(
            scope.launch { runCatchingCancellable { gridPresenceStreamCoordinator.run() } },
            scope.launch { runCatchingCancellable { swipePresenceStreamCoordinator.run() } },
            scope.launch { runCatchingCancellable { activityRealtimeCoordinator.run() } },
            scope.launch { runCatchingCancellable { messagesRealtimeCoordinator.run() } },
            scope.launch { runCatchingCancellable { gridStateHolder.runLiveRefresh() } },
            presenceHeartbeat?.let { heartbeat -> scope.launch { runCatchingCancellable { heartbeat.run() } } },
        )
}
