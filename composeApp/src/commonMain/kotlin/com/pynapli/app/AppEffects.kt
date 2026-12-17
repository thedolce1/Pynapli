package com.pynapli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.auth.AuthStateHolder
import com.pynapli.app.conversation.ConversationStateHolder
import com.pynapli.app.media.MediaAlbumsStateHolder
import com.pynapli.app.messages.MessagesStateHolder
import com.pynapli.app.messages.bannerConversation
import com.pynapli.app.profilehub.ProfileHubStateHolder
import com.pynapli.app.profilelink.ProfileLinksStateHolder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * All of [PynapliApp]'s background side-effects in one place (extracted from the App.kt shell):
 * session restore, per-surface loads on auth, deep-link routing, the inbox/activity/open-conversation
 * refresh loops (each gated on app visibility, AC-2 badges A10), and the in-app notification derivation +
 * auto-dismiss. Renders no UI. The shell keeps ownership of navigation/notification state and passes setters; the
 * inbox "snapshot" used to diff unread counts lives here. Activity banners come from ActivityStateHolder.banners.
 */
@Composable
internal fun PynapliAppEffects(
    authStateHolder: AuthStateHolder,
    appSettingsStateHolder: AppSettingsStateHolder,
    messagesStateHolder: MessagesStateHolder,
    activityStateHolder: ActivityStateHolder,
    conversationStateHolder: ConversationStateHolder,
    mediaAlbumsStateHolder: MediaAlbumsStateHolder,
    profileHubStateHolder: ProfileHubStateHolder,
    profileLinksStateHolder: ProfileLinksStateHolder,
    deepLinkStateHolder: AppDeepLinkStateHolder?,
    activeNotification: InAppNotificationUi?,
    onNotification: (InAppNotificationUi?) -> Unit,
    onSelectTab: (PynapliTab) -> Unit,
    onClearOverlays: () -> Unit,
    onOpenProfileHub: () -> Unit,
    onOpenPartnerPanel: () -> Unit = onOpenProfileHub,
    onOpenTonight: () -> Unit,
    onOpenPsync: () -> Unit,
    // /store and any store deep link: the plans/store sheet (there is no Store tab).
    onOpenStore: () -> Unit,
    onOpenActivityProfile: (com.pynapli.shared.network.dto.ActivityEventDto) -> Unit = {},
    matchCelebrationStateHolder: com.pynapli.app.match.MatchCelebrationStateHolder? = null,
    // Safety check-in pushes open Playing Tonight's safety sheet; "I'm OK" also confirms.
    playingTonightStateHolder: com.pynapli.app.tonight.PlayingTonightStateHolder? = null,
    // AC-2 badges (A10): the app (web: the browser tab) is visible. Every poll here runs only while it is, so a
    // backgrounded member never keeps looking "Online" through a poll. Null: always visible.
    appVisible: kotlinx.coroutines.flow.StateFlow<Boolean>? = null,
) {
    val authState by authStateHolder.state.collectAsState()
    val appSettingsState by appSettingsStateHolder.state.collectAsState()
    val conversationState by conversationStateHolder.state.collectAsState()
    val messagesState by messagesStateHolder.state.collectAsState()
    val alwaysVisible = remember { kotlinx.coroutines.flow.MutableStateFlow(true) }
    val appVisibleFlow = appVisible ?: alwaysVisible
    val appIsVisible by appVisibleFlow.collectAsState()

    var messageUnreadSnapshot by remember { mutableStateOf<Map<String, Int>?>(null) }

    LaunchedEffect(authStateHolder) {
        authStateHolder.restoreSession()
    }

    // Returns to sign-in the moment the session dies mid-use (revoked / account no longer active),
    // instead of stranding the user in an authenticated shell where every request 401s.
    LaunchedEffect(authStateHolder) {
        authStateHolder.observeSessionInvalidations()
    }

    LaunchedEffect(authState.authenticated, appSettingsStateHolder) {
        if (authState.authenticated) {
            appSettingsStateHolder.load()
        }
    }

    LaunchedEffect(authState.authenticated) {
        if (!authState.authenticated) {
            onClearOverlays()
            onNotification(null)
            messageUnreadSnapshot = null
            activityStateHolder.reset()
            profileHubStateHolder.reset()
            profileLinksStateHolder.reset()
            matchCelebrationStateHolder?.reset()
            // MC-VO: a view-once photo never stays on screen past the session that opened it.
            conversationStateHolder.closeViewOnce()
        }
    }

    // MC-VO: a backstop only. Backgrounding closes an open view-once photo synchronously in the shells' visibility
    // path (PynapliCommonGraph.setAppVisible / onAppLostFocus), since a paused frame clock can skip this effect.
    LaunchedEffect(appIsVisible, conversationStateHolder) {
        if (!appIsVisible) conversationStateHolder.closeViewOnce()
    }

    // A match made while signed out or on another device shows its moment once, now.
    LaunchedEffect(authState.authenticated, matchCelebrationStateHolder) {
        if (authState.authenticated) {
            matchCelebrationStateHolder?.refresh()
        }
    }

    LaunchedEffect(authState.authenticated, messagesStateHolder) {
        if (authState.authenticated) {
            messagesStateHolder.load()
        }
    }

    LaunchedEffect(authState.authenticated, mediaAlbumsStateHolder) {
        if (authState.authenticated) {
            mediaAlbumsStateHolder.load()
        }
    }

    LaunchedEffect(authState.authenticated, profileHubStateHolder) {
        if (authState.authenticated) {
            profileHubStateHolder.load()
        }
    }

    LaunchedEffect(authState.authenticated, profileLinksStateHolder) {
        if (authState.authenticated) {
            profileLinksStateHolder.load()
        }
    }

    LaunchedEffect(authState.authenticated, deepLinkStateHolder) {
        val holder = deepLinkStateHolder ?: return@LaunchedEffect
        if (!authState.authenticated) return@LaunchedEffect
        holder.state.collect { command ->
            if (command == null) return@collect
            // Every target is a fresh destination, so close whatever overlay was showing. This is
            // also what makes browser back from /tonight or /psync close the overlay.
            onClearOverlays()
            when (command.target) {
                AppDeepLinkStateHolder.TARGET_ACTIVITY -> {
                    onSelectTab(PynapliTab.Activity)
                    val activityTab = command.activityTab
                    if (activityTab != null) {
                        // AC-2 badges (A11): a push or banner to the tab already showing still refetches it.
                        activityStateHolder.selectTab(activityTab, force = true)
                    } else {
                        activityStateHolder.load()
                    }
                    command.openActorUserId?.let { actorUserId ->
                        activityStateHolder.state.value.items
                            .firstOrNull { it.actorUserId == actorUserId && it.type == "album_granted" }
                            ?.let(onOpenActivityProfile)
                    }
                }

                AppDeepLinkStateHolder.TARGET_MESSAGES -> {
                    onSelectTab(PynapliTab.Messages)
                    messagesStateHolder.refreshSilently()
                    command.conversationId?.let { conversationId ->
                        conversationStateHolder.openConversationById(
                            conversationId = conversationId,
                            viewerUserId = authState.session?.userId,
                            title = "Conversation",
                        )
                    }
                }

                AppDeepLinkStateHolder.TARGET_GRID -> onSelectTab(PynapliTab.Grid)

                AppDeepLinkStateHolder.TARGET_SWIPE -> onSelectTab(PynapliTab.Swipe)

                AppDeepLinkStateHolder.TARGET_STORE -> onOpenStore()

                AppDeepLinkStateHolder.TARGET_PROFILE -> onOpenProfileHub()

                AppDeepLinkStateHolder.TARGET_PARTNER -> onOpenPartnerPanel()

                // Each overlay opens over the tab that owns its entry point, so closing it lands
                // where the in-app button would have.
                AppDeepLinkStateHolder.TARGET_TONIGHT -> {
                    onSelectTab(PynapliTab.Grid)
                    onOpenTonight()
                }

                AppDeepLinkStateHolder.TARGET_PSYNC -> {
                    onSelectTab(PynapliTab.Swipe)
                    onOpenPsync()
                }

                AppDeepLinkStateHolder.TARGET_SAFETY,
                AppDeepLinkStateHolder.TARGET_SAFETY_OK,
                -> {
                    onSelectTab(PynapliTab.Grid)
                    onOpenTonight()
                    playingTonightStateHolder?.requestSafetySheet()
                    if (command.target == AppDeepLinkStateHolder.TARGET_SAFETY_OK) {
                        playingTonightStateHolder?.safetyCheckIn?.confirmFromNotification()
                    }
                }
            }
            holder.markHandled(command.commandId)
        }
    }

    // MC-5 (P6): the message socket brings every change (and a reconnect refetches), so the inbox polls only while it
    // is down and the app visible, as Activity's summary does (A10).
    LaunchedEffect(authState.authenticated, messagesStateHolder, appVisibleFlow) {
        if (authState.authenticated) {
            runMessagesFallbackPoll(messagesStateHolder.realtimeConnected, appVisibleFlow, INBOX_REFRESH_INTERVAL_MS) {
                messagesStateHolder.refreshSilently()
            }
        }
    }

    // The badge's first summary after sign-in or cold start: the banner's baseline, never a banner (A6).
    LaunchedEffect(authState.authenticated, activityStateHolder) {
        if (authState.authenticated) {
            activityStateHolder.refreshSummarySilently(announce = false)
        }
    }

    // AC-2 badges (A10): the Activity socket brings every change (and a reconnect refetches), so there is no feed
    // poll. Only while the socket is down, and the app visible, a slow summary poll keeps the badge honest.
    LaunchedEffect(authState.authenticated, activityStateHolder, appVisibleFlow) {
        if (authState.authenticated) {
            runActivitySummaryFallbackPoll(activityStateHolder, appVisibleFlow)
        }
    }

    // AC-2 badges (A6): the in-app banner comes only from ActivityStateHolder.banners (a delta, a reconnect or the
    // socket-down poll raising the newest badge time); the setting decides whether it shows.
    LaunchedEffect(authState.authenticated, activityStateHolder) {
        if (!authState.authenticated) return@LaunchedEffect
        activityStateHolder.banners.collect { signal ->
            val settings = appSettingsStateHolder.state.value.settings
            if (settings.activityNotifications) {
                onNotification(signal.toActivityNotification(settings))
            }
        }
    }

    LaunchedEffect(
        conversationState.detail?.conversation?.conversationId,
        conversationState.visible,
        conversationStateHolder,
        appIsVisible,
    ) {
        if (conversationState.visible && conversationState.detail != null && appIsVisible) {
            // MC-5 (P6): only while the message socket is down; up, every delta refetches the open chat.
            runMessagesFallbackPoll(messagesStateHolder.realtimeConnected, flowOf(true), OPEN_CONVERSATION_REFRESH_INTERVAL_MS) {
                conversationStateHolder.refreshOpenConversation()
                messagesStateHolder.refreshSilently()
            }
        }
    }

    LaunchedEffect(
        messagesState.conversations,
        authState.authenticated,
        appSettingsState.settings.messageNotifications,
        appSettingsState.settings.notificationDetail,
        authState.session?.userId,
    ) {
        if (!authState.authenticated) return@LaunchedEffect
        val currentUnread =
            messagesState.conversations.associate { conversation ->
                conversation.conversationId to conversation.unreadCount
            }
        val previousUnread = messageUnreadSnapshot
        if (previousUnread == null) {
            messageUnreadSnapshot = currentUnread
            return@LaunchedEffect
        }

        // MC-4 (M10): a quiet page (resume, reconnect) only re-baselines, and the chat open on screen never banners.
        if (appSettingsState.settings.messageNotifications && messagesState.announceUnread) {
            val openConversationId =
                conversationState.detail
                    ?.conversation
                    ?.conversationId
                    ?.takeIf { conversationState.visible }
            val updatedConversation = messagesState.bannerConversation(previousUnread, openConversationId)
            if (updatedConversation != null) {
                onNotification(
                    updatedConversation.toMessageNotification(
                        viewerUserId = authState.session?.userId,
                        settings = appSettingsState.settings,
                    ),
                )
            }
        }
        messageUnreadSnapshot = currentUnread
    }

    if (activeNotification != null) {
        LaunchedEffect(activeNotification.id) {
            delay(IN_APP_NOTIFICATION_DURATION_MS)
            onNotification(null)
        }
    }
}

private const val INBOX_REFRESH_INTERVAL_MS = 15_000L
private const val OPEN_CONVERSATION_REFRESH_INTERVAL_MS = 7_500L
internal const val ACTIVITY_SUMMARY_FALLBACK_INTERVAL_MS = 60_000L

/**
 * AC-2 badges (A10): the Activity summary poll, only while the app is visible and the Activity socket is down (the
 * socket brings every change, and a reconnect refetches). Runs until cancelled.
 */
internal suspend fun runActivitySummaryFallbackPoll(
    activityStateHolder: ActivityStateHolder,
    appVisible: kotlinx.coroutines.flow.Flow<Boolean>,
) {
    val socketDown = activityStateHolder.realtimeConnected.map { connected -> !connected }
    pollWhile(listOf(appVisible, socketDown), ACTIVITY_SUMMARY_FALLBACK_INTERVAL_MS) {
        activityStateHolder.refreshSummarySilently()
    }
}

/**
 * MC-5 (P6): a Messages poll ([refresh] every [intervalMillis]) that runs only while the app is visible and the message
 * socket is down. Runs until cancelled.
 */
internal suspend fun runMessagesFallbackPoll(
    realtimeConnected: kotlinx.coroutines.flow.Flow<Boolean>,
    appVisible: kotlinx.coroutines.flow.Flow<Boolean>,
    intervalMillis: Long,
    refresh: suspend () -> Unit,
) = pollWhile(listOf(appVisible, realtimeConnected.map { connected -> !connected }), intervalMillis, refresh)

private const val IN_APP_NOTIFICATION_DURATION_MS = 4_000L
