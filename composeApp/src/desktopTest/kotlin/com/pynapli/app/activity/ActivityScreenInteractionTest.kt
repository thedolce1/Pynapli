package com.pynapli.app.activity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityDeltaDto
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.minutes

class ActivityScreenInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun flirtsGridLoadMoreAndTabSwitch() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(
                                    items = listOf(activityEvent("flirt-1", "flirt", "Alex")),
                                    nextCursor = "flirts-page-2",
                                ),
                            ActivityRequest(ActivityTabUi.Flirts, "flirts-page-2") to
                                ActivityFeedUi(items = listOf(activityEvent("flirt-2", "flirt", "Sam"))),
                            ActivityRequest(ActivityTabUi.Views, null) to
                                ActivityFeedUi(items = listOf(activityEvent("view-1", "profile_view", "Maya"))),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            // Flirts is the default tab (and a FOMO grid).
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Alex").assertExists()

            onNodeWithText("Load more").performClick()
            waitUntil(timeoutMillis = 5_000) {
                repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, "flirts-page-2")) &&
                    stateHolder.state.value.items
                        .any { it.eventId == "flirt-2" }
            }
            onNodeWithText("Sam").assertExists()
            // AC-7 (A20): a tile carries no dismiss control (removal lives in the profile sheet).
            onAllNodesWithContentDescription(REMOVE_FROM_ACTIVITY_LABEL).assertCountEquals(0)
            onAllNodesWithContentDescription("Dismiss activity").assertCountEquals(0)

            onNodeWithText("Views").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Views, null)) }
            onNodeWithText("Maya").assertExists()

            assertEquals(
                listOf(
                    ActivityRequest(ActivityTabUi.Flirts, null),
                    ActivityRequest(ActivityTabUi.Flirts, "flirts-page-2"),
                    ActivityRequest(ActivityTabUi.Views, null),
                ),
                repository.loadCalls,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun switchingTabsShowsNoBanner() =
        runComposeUiTest {
            // AC-2 badges (A6): the banner used to diff the visible list, so every tab switch "found" old rows.
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(items = listOf(activityEvent("flirt-1", "flirt", "Alex")), seenThrough = "2026-05-19T17:30:00Z"),
                            ActivityRequest(ActivityTabUi.Views, null) to
                                ActivityFeedUi(items = listOf(activityEvent("view-1", "profile_view", "Maya")), seenThrough = "2026-05-19T17:30:00Z"),
                            ActivityRequest(ActivityTabUi.Requests, null) to
                                ActivityFeedUi(items = listOf(activityEvent("album-1", "album_request", "Sam", albumRequestStatus = "pending"))),
                        ),
                )
            // Worst case: every summary reports a newer badge time.
            var minute = 0
            repository.summary = {
                minute += 1
                ActivitySummaryUi.Empty.copy(badgeCount = 1, latestBadgeOccurredAt = "2026-05-19T18:${minute.toString().padStart(2, '0')}:00Z")
            }
            val stateHolder = ActivityStateHolder(repository)
            val banners = mutableListOf<ActivityBannerSignal>()
            val collector = CoroutineScope(Dispatchers.Unconfined).launch { stateHolder.banners.collect { banners += it } }

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Views").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Views, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Requests, null)) }
            onNodeWithText("Flirts").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.count { it == ActivityRequest(ActivityTabUi.Flirts, null) } == 2 }
            waitForIdle()

            assertEquals(emptyList(), banners)
            // A23: back on Flirts the cached tile shows straight away.
            onNodeWithText("Alex").assertExists()
            // A5: opening each tab sent its watermark (Requests had none to send).
            assertEquals(
                listOf(ActivityTabUi.Flirts, ActivityTabUi.Views, ActivityTabUi.Flirts),
                repository.markSeenCalls.map { it.first },
            )
            collector.cancel()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDeltaWithPageTwoLoadedKeepsItsDepth() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(
                                    items = listOf(activityEvent("flirt-1", "flirt", "Alex", occurredAt = "2026-05-19T17:30:00Z")),
                                    nextCursor = "flirts-page-2",
                                ),
                            ActivityRequest(ActivityTabUi.Flirts, "flirts-page-2") to
                                ActivityFeedUi(
                                    items = listOf(activityEvent("flirt-2", "flirt", "Sam", occurredAt = "2026-05-19T17:00:00Z")),
                                    nextCursor = "flirts-page-3",
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Load more").performClick()
            waitUntil(timeoutMillis = 5_000) {
                stateHolder.state.value.items
                    .any { it.eventId == "flirt-2" }
            }

            // A new like arrives. The refresh refetches as deep as the rows loaded (the server answers all three,
            // with a cursor past them).
            repository.responses[ActivityRequest(ActivityTabUi.Flirts, null)] =
                ActivityFeedUi(
                    items =
                        listOf(
                            activityEvent("flirt-new", "flirt", "Kai", occurredAt = "2026-05-19T18:00:00Z"),
                            activityEvent("flirt-1", "flirt", "Alex", occurredAt = "2026-05-19T17:30:00Z"),
                            activityEvent("flirt-2", "flirt", "Sam", occurredAt = "2026-05-19T17:00:00Z"),
                        ),
                    nextCursor = "flirts-page-2b",
                )
            runBlocking { stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "flirt", tab = "flirts", occurredAt = "2026-05-19T18:00:00Z")) }
            waitForIdle()

            // A9: the refresh replaces the list (HTTP is canonical) and both loaded pages' rows are still there.
            assertEquals(
                listOf("flirt-new", "flirt-1", "flirt-2"),
                stateHolder.state.value.items
                    .map { it.eventId },
            )
            assertEquals("flirts-page-2b", stateHolder.state.value.nextCursor)
            onNodeWithText("Kai").assertExists()
            onNodeWithText("Sam").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aForcedSelectTabRefetchesTheTabAlreadyShowing() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to ActivityFeedUi(items = listOf(activityEvent("flirt-1", "flirt", "Alex"))),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            waitForIdle()
            val before = repository.loadCalls.size

            runBlocking { stateHolder.selectTab(ActivityTabUi.Flirts) }
            assertEquals(before, repository.loadCalls.size, "tapping the showing tab is a no-op")

            // A11: a push or banner deep link to the tab already showing refetches it.
            repository.responses[ActivityRequest(ActivityTabUi.Flirts, null)] =
                ActivityFeedUi(items = listOf(activityEvent("flirt-new", "flirt", "Kai"), activityEvent("flirt-1", "flirt", "Alex")))
            runBlocking { stateHolder.selectTab(ActivityTabUi.Flirts, force = true) }
            waitForIdle()

            assertEquals(before + 1, repository.loadCalls.size)
            onNodeWithText("Kai").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun requestsTabCtasOpenInviteAndAlbumActions() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to ActivityFeedUi(items = emptyList()),
                            ActivityRequest(ActivityTabUi.Requests, null) to
                                ActivityFeedUi(
                                    items =
                                        listOf(
                                            activityEvent(
                                                eventId = "invite-1",
                                                type = "partner_chat_invite",
                                                displayName = "Noa",
                                                conversationId = "conversation-1",
                                            ),
                                            activityEvent(
                                                eventId = "album-1",
                                                type = "album_request",
                                                displayName = "Sam",
                                                albumRequestStatus = "pending",
                                            ),
                                        ),
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)
            val openedInvites = mutableListOf<String>()

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenPartnerChatInvite = { openedInvites += it },
                        )
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Requests, null)) }

            onNodeWithText("Open invite").performClick()
            // AC-8 (A14): Deny and Grant sit on the row; there is no "Review" step any more.
            onNodeWithText("Review").assertDoesNotExist()
            onNodeWithText("Deny").assertExists()
            onNodeWithText("Grant").performClick()

            waitUntil(timeoutMillis = 5_000) { repository.respondCalls == listOf("album-1" to true) }
            assertEquals(listOf("conversation-1"), openedInvites)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tappingARequestsRowOpensTheActorsProfileButItsButtonsDoNot() =
        runComposeUiTest {
            // AC-8 (A14): an album request, a partner invite and a Psync invite all open the actor's profile.
            val album = activityEvent(eventId = "album-1", type = "album_request", displayName = "Sam", albumRequestStatus = "pending")
            val invite = activityEvent(eventId = "invite-1", type = "partner_chat_invite", displayName = "Noa", conversationId = "conversation-1")
            val psync = activityEvent(eventId = "psync-1", type = "psync_invite", displayName = "Rae")
            // AC-6 (plan AC-9): a partner's Tonight proposal too.
            val tonight = activityEvent(eventId = "tonight-1", type = "tonight_invite", displayName = "Jo")
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Requests, null) to ActivityFeedUi(items = listOf(album, invite, psync, tonight)),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)
            val opened = mutableListOf<String>()
            val openedInvites = mutableListOf<String>()
            var tonightOpens = 0

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenProfile = { opened += it.eventId },
                            onOpenPartnerChatInvite = { openedInvites += it },
                            onOpenTonight = { tonightOpens += 1 },
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.items.size == 4 }

            onNodeWithTag(ActivityRowTags.openProfile("album-1")).performClick()
            onNodeWithTag(ActivityRowTags.openProfile("invite-1")).performClick()
            onNodeWithTag(ActivityRowTags.openProfile("psync-1")).performClick()
            onNodeWithTag(ActivityRowTags.openProfile("tonight-1")).performClick()
            assertEquals(listOf("album-1", "invite-1", "psync-1", "tonight-1"), opened)

            // The row's own buttons take their own taps: Deny answers the request and opens no profile.
            onNodeWithText("Deny").performClick()
            onNodeWithText("Open invite").performClick()
            onNodeWithText("Open Tonight").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.respondCalls == listOf("album-1" to false) }
            assertEquals(listOf("album-1", "invite-1", "psync-1", "tonight-1"), opened)
            assertEquals(listOf("conversation-1"), openedInvites)
            assertEquals(1, tonightOpens)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tonightInviteRowOpensTonightNotTheProfile() =
        runComposeUiTest {
            // AC-6 (plan AC-9, founder Q2): a partner's Playing Tonight proposal is one Requests row, answered on Tonight.
            val tonight = activityEvent(eventId = "tonight-1", type = "tonight_invite", displayName = "Jo")
            val repository =
                StaticActivityScreenRepository(
                    responses = mutableMapOf(ActivityRequest(ActivityTabUi.Requests, null) to ActivityFeedUi(items = listOf(tonight))),
                )
            val stateHolder = ActivityStateHolder(repository)
            val opened = mutableListOf<String>()
            var tonightOpens = 0

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenProfile = { opened += it.eventId },
                            onOpenTonight = { tonightOpens += 1 },
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.items.size == 1 }

            onNodeWithText("asked you to play tonight together", substring = true).assertExists()
            onNodeWithText("New").assertExists()
            onNodeWithText("Open Tonight").performClick()

            assertEquals(1, tonightOpens)
            assertEquals(emptyList(), opened, "the CTA never opens the profile")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aRowSaysHowLongAgoInsteadOfAClockTime() =
        runComposeUiTest {
            // AC-8 (A13): a request from a week ago read "09:15" (UTC, no date).
            val weekOld = "2026-05-12T09:15:00Z"
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Requests, null) to
                                ActivityFeedUi(
                                    items =
                                        listOf(
                                            activityEvent(
                                                eventId = "album-1",
                                                type = "album_request",
                                                displayName = "Sam",
                                                albumRequestStatus = "pending",
                                                occurredAt = weekOld,
                                            ),
                                        ),
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) {
                stateHolder.state.value.items
                    .isNotEmpty()
            }

            onNodeWithText("09:15").assertDoesNotExist()
            onNodeWithText(
                com.pynapli.app.time
                    .relativeTimeLabel(weekOld),
            ).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun pillsCarryAnUnreadDotFromTheSummaryAndNeverANumber() =
        runComposeUiTest {
            // AC-8 (A15): a pending album request lights the Requests pill; Views never gets a dot.
            val repository = StaticActivityScreenRepository(responses = mutableMapOf())
            repository.summary = { ActivitySummaryUi.Empty.copy(badgeCount = 1, albumRequestCount = 1, latestBadgeTab = ActivityTabUi.Requests) }
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.summaryCalls > 0 && stateHolder.state.value.summary.albumRequestCount == 1 }

            onNodeWithTag(ActivityTabTags.dot(ActivityTabUi.Requests), useUnmergedTree = true).assertExists()
            onNodeWithTag(ActivityTabTags.dot(ActivityTabUi.Views), useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(ActivityTabTags.dot(ActivityTabUi.Flirts), useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("1").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun pullingDownReloadsTheTabAndMarksItSeen() =
        runComposeUiTest {
            // AC-8 (A22): the shared Grid pull-to-refresh; a pull is an explicit reload (deep refetch + mark seen).
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Requests, null) to
                                ActivityFeedUi(
                                    items = listOf(activityEvent(eventId = "invite-1", type = "partner_chat_invite", displayName = "Noa")),
                                    seenThrough = "2026-05-19T17:31:00Z",
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) {
                stateHolder.state.value.items
                    .isNotEmpty() && !stateHolder.state.value.isLoading
            }
            val loadsBefore = repository.loadCalls.count { it == ActivityRequest(ActivityTabUi.Requests, null) }
            val seenBefore = repository.markSeenCalls.size

            onNodeWithTag(com.pynapli.app.grid.GridTestTags.PULL_TO_REFRESH).performTouchInput { swipeDown() }

            waitUntil(timeoutMillis = 5_000) {
                repository.loadCalls.count { it == ActivityRequest(ActivityTabUi.Requests, null) } > loadsBefore &&
                    repository.markSeenCalls.size > seenBefore &&
                    !stateHolder.state.value.isPullRefreshing
            }
            assertEquals(ActivityTabUi.Requests to "2026-05-19T17:31:00Z", repository.markSeenCalls.last())
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aProfileTheServerWontShowReadsAsAnErrorAndCanStillBeRemoved() =
        runComposeUiTest {
            // AC-8 (A14): tapping a Requests row opens the profile only through the server's gated fetch
            // (openFromActivity, the path every shell uses). A refusal (blocked, hidden, gone) shows the server's message
            // in the sheet, and the row can still be removed from Activity.
            val album = activityEvent(eventId = "album-1", type = "album_request", displayName = "Sam", albumRequestStatus = "pending")
            val repository =
                StaticActivityScreenRepository(
                    responses = mutableMapOf(ActivityRequest(ActivityTabUi.Requests, null) to ActivityFeedUi(items = listOf(album))),
                )
            val stateHolder = ActivityStateHolder(repository)
            val refusedLoads = mutableListOf<String>()
            val profiles =
                com.pynapli.app.profile.ProfileDetailStateHolder(
                    object : com.pynapli.app.profile.PublicProfileRepository by com.pynapli.app.profile
                        .SamplePublicProfileRepository() {
                        override suspend fun loadProfile(userId: String): AppResult<com.pynapli.shared.network.dto.PublicProfileDto> {
                            refusedLoads += userId
                            return AppResult.Failure(
                                com.pynapli.shared.core.result
                                    .AppError(code = "PROFILE_NOT_FOUND", message = "This profile isn't available."),
                            )
                        }
                    },
                )
            val removed = mutableListOf<String>()

            setContent {
                val scope = rememberCoroutineScope()
                val profileState by profiles.state.collectAsState()
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenProfile = { event -> scope.launch { profiles.openFromActivity(event) } },
                        )
                        com.pynapli.app.profile.ProfileDetailSheet(
                            state = profileState,
                            onDismiss = {},
                            onMessage = {},
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            onRemoveFromActivity =
                                profileState.removableActivityEventId?.let { eventId ->
                                    { removed += eventId }
                                },
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.items.size == 1 }

            onNodeWithTag(ActivityRowTags.openProfile("album-1")).performClick()
            waitUntil(timeoutMillis = 5_000) { profiles.state.value.errorMessage != null }

            assertEquals(listOf("album-1-actor"), refusedLoads)
            assertEquals("album-1", profiles.state.value.removableActivityEventId)
            onNodeWithText("This profile isn't available.").assertExists()
            onNodeWithContentDescription("More options").performClick()
            onNodeWithText(REMOVE_FROM_ACTIVITY_LABEL).performClick()
            assertEquals(listOf("album-1"), removed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aTapOnADisabledRowButtonNeverOpensTheProfile() =
        runComposeUiTest {
            // AC-8 review: while a Deny/Grant is in flight both buttons read "..." and are disabled; tapping one does
            // nothing (it used to fall through to the row and open the requester's profile over the list).
            val album = activityEvent(eventId = "album-1", type = "album_request", displayName = "Sam", albumRequestStatus = "pending")
            val repository =
                StaticActivityScreenRepository(
                    responses = mutableMapOf(ActivityRequest(ActivityTabUi.Requests, null) to ActivityFeedUi(items = listOf(album))),
                )
            val gate = CompletableDeferred<Unit>()
            repository.respondGate = gate
            val stateHolder = ActivityStateHolder(repository)
            val opened = mutableListOf<String>()

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder, onOpenProfile = { opened += it.eventId })
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Requests").performClick()
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.items.size == 1 }

            onNodeWithText("Grant").performClick()
            waitUntil(timeoutMillis = 5_000) { "album-1" in stateHolder.state.value.pendingAlbumActionEventIds }
            onAllNodesWithText("...").assertCountEquals(2)

            onAllNodesWithText("...")[0].performClick()
            onAllNodesWithText("...")[1].performClick()
            waitForIdle()
            assertEquals(emptyList(), opened)
            assertEquals(listOf("album-1" to true), repository.respondCalls)

            gate.complete(Unit)
            waitUntil(timeoutMillis = 5_000) {
                stateHolder.state.value.pendingAlbumActionEventIds
                    .isEmpty()
            }
            assertEquals(emptyList(), opened)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aGatedFreeFlirtsTabShowsAFixedWallWithCountFreeCopy() =
        runComposeUiTest {
            var openedStore = false
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(
                                    items = listOf(activityEvent("flirt-new", "flirt", "Alex", seen = false)),
                                    entitlementTier = "free",
                                    revealLimit = 1,
                                    hasGated = true,
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenStore = { openedStore = true },
                        )
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            // AC-7 (A12): the unseen real tile shows a New pill; the gate is a flag, so the wall is always 6 tiles.
            onNodeWithText("New").assertExists()
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE).assertCountEquals(GATED_WALL_TILES)
            assertEquals(6, GATED_WALL_TILES)
            // A19: Free hears Social or Select; no number anywhere in the upsell.
            onNodeWithText("See who liked you").assertExists()
            onNodeWithText("With Social or Select").assertExists()
            assertNoDigits(onNodeWithTag(ActivityFomoTags.UNLOCK_BANNER).fetchSemanticsNode())
            onAllNodesWithText("more waiting", substring = true).assertCountEquals(0)

            // Tapping a locked teaser tile routes to the Store (the upgrade path).
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE)[0].performClick()
            assertEquals(true, openedStore)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun viaPlayingTonightChipOnlyForTaggedFlirts() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(
                                    items =
                                        listOf(
                                            activityEvent("flirt-tonight", "flirt", "Alex", source = "playing_tonight"),
                                            activityEvent("flirt-plain", "flirt", "Sam"),
                                        ),
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Alex").assertExists()
            onNodeWithText("Sam").assertExists()
            // The caption tag lives on a child of the clickable tile, so look in the unmerged tree.
            onAllNodesWithTag(VIA_PLAYING_TONIGHT_TEST_TAG, useUnmergedTree = true).assertCountEquals(1)
            onNodeWithText("via Playing Tonight").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun viewsTabRendersFomoGridWithLockedTilesAndTapOpensProfile() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to ActivityFeedUi(items = emptyList()),
                            ActivityRequest(ActivityTabUi.Views, null) to
                                ActivityFeedUi(
                                    items = listOf(activityEvent("view-1", "profile_view", "Maya")),
                                    entitlementTier = "social",
                                    hasGated = true,
                                ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)
            val openedProfiles = mutableListOf<String>()

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(
                            stateHolder = stateHolder,
                            onOpenProfile = { event -> openedProfiles += event.actorUserId },
                        )
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Views").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Views, null)) }

            onNodeWithTag(ActivityFomoTags.GRID).assertExists()
            onNodeWithText("Maya").assertExists()
            // AC-7: the same fixed wall; Social hears Select.
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE).assertCountEquals(GATED_WALL_TILES)
            onNodeWithText("More people viewed you").assertExists()
            onNodeWithText("See everyone with Select").assertExists()
            assertNoDigits(onNodeWithTag(ActivityFomoTags.UNLOCK_BANNER).fetchSemanticsNode())

            onNodeWithTag(ActivityFomoTags.tile("view-1")).performClick()
            waitUntil(timeoutMillis = 5_000) { openedProfiles == listOf("view-1-actor") }
        }
}

class ActivityRemoveUndoInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aGatedTabWithNoRevealedRowStillShowsTheWall() =
        runComposeUiTest {
            // AC-7 (A12): a Free member who removed their one revealed tile still has people waiting.
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(items = emptyList(), entitlementTier = "free", revealLimit = 1, hasGated = true),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            waitForIdle()
            onNodeWithText("No flirts yet.").assertDoesNotExist()
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE).assertCountEquals(GATED_WALL_TILES)
            onNodeWithText("See who liked you").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun removeThenUndoRestoresTheTileAndSendsNothing() =
        runComposeUiTest {
            val repository =
                StaticActivityScreenRepository(
                    responses =
                        mutableMapOf(
                            ActivityRequest(ActivityTabUi.Flirts, null) to
                                ActivityFeedUi(items = listOf(activityEvent("flirt-1", "flirt", "Alex"), activityEvent("flirt-2", "flirt", "Sam"))),
                        ),
                )
            // A window no test frame can run out, so only Undo ends it here (commonTest covers the commit after it).
            val stateHolder = ActivityStateHolder(repository, undoWindow = 10.minutes)
            val removal = CoroutineScope(Dispatchers.Default)

            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        ActivityScreen(stateHolder = stateHolder)
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) { repository.loadCalls.contains(ActivityRequest(ActivityTabUi.Flirts, null)) }
            onNodeWithText("Alex").assertExists()

            // What the profile sheet's "Remove from Activity" calls (the shell launches it on the app's scope).
            removal.launch { stateHolder.removeFromActivity("flirt-1") }
            waitUntil(timeoutMillis = 5_000) { stateHolder.state.value.undoableRemoval != null }
            waitForIdle()
            onNodeWithText("Alex").assertDoesNotExist()
            onNodeWithTag(ACTIVITY_UNDO_BAR_TAG).assertExists()
            onNodeWithText("Removed from Activity").assertExists()

            onNodeWithText("Undo").performClick()
            waitForIdle()

            onNodeWithText("Alex").assertExists()
            onNodeWithTag(ACTIVITY_UNDO_BAR_TAG).assertDoesNotExist()
            assertEquals(
                listOf("flirt-1", "flirt-2"),
                stateHolder.state.value.items
                    .map { it.eventId },
            )
            assertEquals(emptyList(), repository.dismissCalls)
            removal.cancel()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theProfileSheetOffersRemoveFromActivityOnlyWhenOpenedFromActivity() =
        runComposeUiTest {
            var removed = 0
            var offerRemove by mutableStateOf(true)
            val card =
                com.pynapli.app.grid.GridProfileCardUi(
                    id = "user-1",
                    displayName = "Alex",
                    thumbnailUrl = null,
                    online = false,
                    distanceLabel = null,
                )
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                        com.pynapli.app.profile.ProfileDetailSheet(
                            state =
                                com.pynapli.app.profile
                                    .ProfileDetailUiState(selectedCard = card),
                            onDismiss = {},
                            onMessage = {},
                            onSpark = {},
                            onRequestAlbum = {},
                            onViewPrivateAlbum = {},
                            onHide = {},
                            onBlock = {},
                            onReport = { _, _ -> },
                            onRemoveFromActivity = if (offerRemove) ({ removed += 1 }) else null,
                        )
                    }
                }
            }

            onNodeWithContentDescription("More options").performClick()
            onNodeWithText(REMOVE_FROM_ACTIVITY_LABEL).performClick()
            assertEquals(1, removed)

            offerRemove = false
            waitForIdle()
            onNodeWithContentDescription("More options").performClick()
            onNodeWithText("Hide").assertExists()
            onNodeWithText(REMOVE_FROM_ACTIVITY_LABEL).assertDoesNotExist()
        }
}

private fun assertNoDigits(node: SemanticsNode) {
    // The banner is one clickable, so its merged node carries every line of its copy.
    val text =
        node.config
            .getOrNull(SemanticsProperties.Text)
            .orEmpty()
            .joinToString(" ") { it.text }
    assertFalse(text.any { it.isDigit() }, "the upsell names no number: $text")
    assertFalse(text.isBlank(), "the upsell has copy")
}

private class StaticActivityScreenRepository(
    val responses: MutableMap<ActivityRequest, ActivityFeedUi>,
) : ActivityFeedRepository {
    // AC-2 badges: each summary call answers with a newer badge time unless set (worst case for a stray banner).
    var summaryCalls = 0
    var summary: (() -> ActivitySummaryUi)? = null
    val markSeenCalls = mutableListOf<Pair<ActivityTabUi, String>>()

    val likedBack = mutableListOf<String>()

    override suspend fun likeBack(userId: String): com.pynapli.shared.core.result.AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto> {
        likedBack += userId
        return com.pynapli.shared.core.result.AppResult.Success(
            com.pynapli.shared.network.dto.SwipeActionResponseDto(
                recorded = true,
                match =
                    com.pynapli.shared.network.dto.MatchDto(
                        matchId = "m-$userId",
                        matchedUserId = userId,
                        createdAt = "2026-11-11T00:00:00Z",
                    ),
            ),
        )
    }

    val loadCalls = mutableListOf<ActivityRequest>()
    val dismissCalls = mutableListOf<String>()
    val respondCalls = mutableListOf<Pair<String, Boolean>>()

    override suspend fun loadActivity(
        tab: ActivityTabUi,
        cursor: String?,
        limit: Int,
    ): AppResult<ActivityFeedUi> {
        val request = ActivityRequest(tab, cursor)
        loadCalls += request
        return AppResult.Success(responses[request] ?: ActivityFeedUi(items = emptyList()))
    }

    override suspend fun loadSummary(): AppResult<ActivitySummaryUi> {
        summaryCalls += 1
        return AppResult.Success(summary?.invoke() ?: ActivitySummaryUi.Empty)
    }

    override suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto> {
        markSeenCalls += tab to through
        return AppResult.Success(MarkActivitySeenResponseDto(markedCount = 0))
    }

    override suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto> {
        dismissCalls += eventId
        return AppResult.Success(DismissActivityEventResponseDto(eventId = eventId, dismissed = true))
    }

    // When set, a decision waits for it (still in flight).
    var respondGate: CompletableDeferred<Unit>? = null

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> {
        respondCalls += eventId to approve
        respondGate?.await()
        return AppResult.Success(
            RespondAlbumAccessResponseDto(
                eventId = eventId,
                status = if (approve) "approved" else "denied",
            ),
        )
    }
}

private data class ActivityRequest(
    val tab: ActivityTabUi,
    val cursor: String?,
)

private fun activityEvent(
    eventId: String,
    type: String,
    displayName: String,
    albumRequestStatus: String? = null,
    matchId: String? = null,
    conversationId: String? = null,
    seen: Boolean = false,
    source: String? = null,
    occurredAt: String = "2026-05-19T17:30:00Z",
): ActivityEventDto =
    ActivityEventDto(
        eventId = eventId,
        type = type,
        actorUserId = "$eventId-actor",
        actorDisplayName = displayName,
        occurredAt = occurredAt,
        seen = seen,
        albumRequestStatus = albumRequestStatus,
        matchId = matchId,
        conversationId = conversationId,
        source = source,
    )
