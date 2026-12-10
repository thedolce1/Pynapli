package com.pynapli.app.activity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityDeltaDto
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ActivityScreenInteractionTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun flirtsGridLoadMoreDismissAndTabSwitch() =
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

            onAllNodesWithContentDescription("Dismiss activity")[0].performClick()
            waitUntil(timeoutMillis = 5_000) { repository.dismissCalls == listOf("flirt-1") }
            waitUntil(timeoutMillis = 5_000) {
                stateHolder.state.value.items
                    .none { it.eventId == "flirt-1" }
            }
            onNodeWithText("Alex").assertDoesNotExist()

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
            onNodeWithText("Review").performClick()
            onNodeWithText("Grant").performClick()

            waitUntil(timeoutMillis = 5_000) { repository.respondCalls == listOf("album-1" to true) }
            assertEquals(listOf("conversation-1"), openedInvites)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun flirtsGridShowsLockedTilesAndUnlockBanner() =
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
                                    gatedCount = 4,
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
            // Unseen real tile shows a New pill; gatedCount = 4 frosted locked tiles drive FOMO.
            onNodeWithText("New").assertExists()
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE).assertCountEquals(4)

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
                                    gatedCount = 4,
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
            // gatedCount = 4 frosted teaser tiles
            onAllNodesWithTag(ActivityFomoTags.LOCKED_TILE).assertCountEquals(4)

            onNodeWithTag(ActivityFomoTags.tile("view-1")).performClick()
            waitUntil(timeoutMillis = 5_000) { openedProfiles == listOf("view-1-actor") }
        }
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

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> {
        respondCalls += eventId to approve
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
