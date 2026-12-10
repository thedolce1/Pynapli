package com.pynapli.app.activity

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import com.pynapli.shared.activity.ActivityBadgeRules
import com.pynapli.shared.network.dto.ActivityDeltaDto
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityStateHolderTest {
    @Test
    fun likingBackFromActivityNamesTheMatchAndCannotBeRepeated() =
        runTest {
            val like = activityEvent(eventId = "like-1", type = "swipe_like")
            val repository = FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(like))))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            stateHolder.likeBack(like)
            stateHolder.likeBack(like)

            assertEquals(listOf("actor-1"), repository.likedBack)
            assertEquals(setOf("like-1"), stateHolder.state.value.likedBackEventIds)
            assertEquals("It's a match with Maya. Say hi in Messages.", stateHolder.state.value.actionFeedback)
        }

    @Test
    fun aCoupleWhoLikedYouTogetherIsOneCardAndLikingBackAnswersBothInOneCall() =
        runTest {
            val like =
                activityEvent(eventId = "pair-1", type = "swipe_like")
                    .copy(pairUserId = "alex-1", pairDisplayName = "Alex", pairSessionId = "session-1")
            val repository = FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(like))))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            assertEquals("Maya & Alex", like.displayNames())
            assertEquals("liked you together", like.activityText())
            stateHolder.likeBack(like)

            // P-3b R1: ONE call answers the couple; no individual like-backs.
            assertEquals(listOf("actor-1" to "session-1"), repository.likedBackCouples)
            assertEquals(emptyList<String>(), repository.likedBack)
            assertEquals("It's a match with Maya & Alex. Say hi in Messages.", stateHolder.state.value.actionFeedback)
        }

    @Test
    fun aCoupleCardWhereOnlyOnePartnerMatchedSaysSoHonestly() =
        runTest {
            val like =
                activityEvent(eventId = "pair-1", type = "swipe_like")
                    .copy(pairUserId = "alex-1", pairDisplayName = "Alex", pairSessionId = "session-1")
            val repository =
                FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(like))))
            repository.coupleMatches = listOf("actor-1")
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            stateHolder.likeBack(like)

            assertEquals(1, repository.likedBackCouples.size)
            assertEquals("It's a match with Maya. Say hi in Messages.", stateHolder.state.value.actionFeedback)
        }

    @Test
    fun aCoupleCardWhereOnlyThePartnerMatchedNamesThePartner() =
        runTest {
            val like =
                activityEvent(eventId = "pair-1", type = "swipe_like")
                    .copy(pairUserId = "alex-1", pairDisplayName = "Alex", pairSessionId = "session-1")
            val repository = FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(like))))
            repository.coupleMatches = listOf("alex-1")
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            stateHolder.likeBack(like)

            assertEquals("It's a match with Alex. Say hi in Messages.", stateHolder.state.value.actionFeedback)
        }

    @Test
    fun aLapsedOrMatchedLikeIsNotOfferedLikeBack() {
        val like = activityEvent(eventId = "like-1", type = "swipe_like")

        assertEquals(true, like.likeBackOffered(), "an older server sends no state: offered")
        assertEquals(true, like.copy(likeBackAvailable = true).likeBackOffered())
        assertFalse(like.copy(likeBackAvailable = false).likeBackOffered(), "the like lapsed")
        assertFalse(like.copy(likeBackAvailable = false, matched = true).likeBackOffered(), "already matched")
    }

    @Test
    fun silentRefreshKeepsExistingFeedWhenRefreshFails() =
        runTest {
            val event = activityEvent(eventId = "event-1")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(event))),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()
            repository.result = AppResult.Failure(AppError(code = "network_error", message = "Offline"))
            stateHolder.refreshSilently()

            val state = stateHolder.state.value
            assertEquals(listOf(event), state.items)
            assertFalse(state.isLoading)
            assertNull(state.errorMessage)
        }

    @Test
    fun loadStoresEntitlementMetadata() =
        runTest {
            val event = activityEvent(eventId = "event-1")
            val repository =
                FakeActivityFeedRepository(
                    result =
                        AppResult.Success(
                            ActivityFeedUi(
                                items = listOf(event),
                                nextCursor = "cursor-2",
                                entitlementTier = "free",
                                revealLimit = 1,
                                gatedCount = 4,
                            ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()

            val state = stateHolder.state.value
            assertEquals(listOf(event), state.items)
            assertEquals("cursor-2", state.nextCursor)
            assertEquals("free", state.entitlementTier)
            assertEquals(1, state.revealLimit)
            assertEquals(4, state.gatedCount)
        }

    @Test
    fun loadStoresServerBackedActivitySummary() =
        runTest {
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = emptyList())),
                    summaryResult =
                        AppResult.Success(
                            ActivitySummaryUi(
                                badgeCount = 5,
                                profileViewCount = 12,
                                flirtCount = 1,
                                likeCount = 2,
                                matchCount = 1,
                                albumRequestCount = 1,
                                partnerInviteCount = 0,
                                latestBadgeOccurredAt = "2026-05-19T12:30:00Z",
                            ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()

            val state = stateHolder.state.value
            assertEquals(1, repository.summaryCalls)
            assertEquals(5, state.activityBadgeCount)
            assertEquals(12, state.summary.profileViewCount)
            assertEquals("2026-05-19T12:30:00Z", state.summary.latestBadgeOccurredAt)
        }

    @Test
    fun openingATabMarksItSeenThroughTheServersWatermarkBeforeRefreshingSummary() =
        runTest {
            val first = activityEvent(eventId = "event-1", type = "flirt")
            val second = activityEvent(eventId = "event-2", type = "swipe_like")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(first, second), seenThrough = "2026-05-01T17:30:00Z")),
                    summaryResult =
                        AppResult.Success(
                            ActivitySummaryUi(
                                badgeCount = 0,
                                profileViewCount = 0,
                                flirtCount = 0,
                                likeCount = 0,
                                matchCount = 0,
                                albumRequestCount = 0,
                                partnerInviteCount = 0,
                                latestBadgeOccurredAt = null,
                            ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()

            // AC-2 badges (A5): one tab watermark, never ids, so gated rows clear too.
            assertEquals(listOf(ActivityTabUi.Flirts to "2026-05-01T17:30:00Z"), repository.markSeenCalls)
            assertEquals(1, repository.summaryCalls)
            assertEquals(0, stateHolder.state.value.activityBadgeCount)
        }

    @Test
    fun silentFeedRefreshDoesNotMarkEventsSeen() =
        runTest {
            val first = activityEvent(eventId = "event-1", type = "flirt")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(first))),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.refreshSilently()

            assertEquals(emptyList(), repository.markSeenCalls)
            assertEquals(0, repository.summaryCalls)
            assertEquals(listOf(first), stateHolder.state.value.items)
        }

    @Test
    fun silentSummaryRefreshKeepsExistingBadgeWhenSummaryFails() =
        runTest {
            val repository =
                FakeActivityFeedRepository(
                    summaryResult =
                        AppResult.Success(
                            ActivitySummaryUi(
                                badgeCount = 3,
                                profileViewCount = 4,
                                flirtCount = 1,
                                likeCount = 1,
                                matchCount = 1,
                                albumRequestCount = 0,
                                partnerInviteCount = 0,
                                latestBadgeOccurredAt = null,
                            ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.refreshSummarySilently()
            repository.summaryResult = AppResult.Failure(AppError(code = "network_error", message = "Offline"))
            stateHolder.refreshSummarySilently()

            assertEquals(3, stateHolder.state.value.activityBadgeCount)
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun resetClearsServerBackedSummaryAndFeed() =
        runTest {
            val event = activityEvent(eventId = "event-1")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(event))),
                    summaryResult =
                        AppResult.Success(
                            ActivitySummaryUi(
                                badgeCount = 4,
                                profileViewCount = 1,
                                flirtCount = 1,
                                likeCount = 1,
                                matchCount = 1,
                                albumRequestCount = 1,
                                partnerInviteCount = 0,
                                latestBadgeOccurredAt = null,
                            ),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()
            stateHolder.reset()

            assertEquals(emptyList(), stateHolder.state.value.items)
            assertEquals(0, stateHolder.state.value.activityBadgeCount)
        }

    @Test
    fun selectingTabQueriesBackendTabAndReplacesFeed() =
        runTest {
            val viewEvent = activityEvent(eventId = "view-1", type = "profile_view")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(activityEvent(eventId = "event-1")))),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(viewEvent)))
            stateHolder.selectTab(ActivityTabUi.Views)

            assertEquals(listOf(ActivityTabUi.Flirts, ActivityTabUi.Views), repository.loadCalls.map { it.tab })
            assertEquals(null, repository.loadCalls.last().cursor)
            assertEquals(ActivityTabUi.Views, stateHolder.state.value.selectedTab)
            assertEquals(listOf(viewEvent), stateHolder.state.value.items)
        }

    @Test
    fun loadMoreUsesCursorAndAppendsUniqueItems() =
        runTest {
            val first = activityEvent(eventId = "event-1")
            val second = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    results =
                        mutableListOf(
                            AppResult.Success(ActivityFeedUi(items = listOf(first), nextCursor = "cursor-2")),
                            AppResult.Success(ActivityFeedUi(items = listOf(first, second), nextCursor = null)),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()
            stateHolder.loadMore()

            assertEquals(listOf(null, "cursor-2"), repository.loadCalls.map { it.cursor })
            assertEquals(emptyList(), repository.markSeenCalls, "page 1's watermark covers older pages")
            assertEquals(listOf(first, second), stateHolder.state.value.items)
            assertEquals(null, stateHolder.state.value.nextCursor)
            assertFalse(stateHolder.state.value.isLoadingMore)
        }

    @Test
    fun aCappedPlansRefreshReplacesTheListSoRevealsNeverAccumulate() {
        val old = activityEvent(eventId = "like-old", type = "swipe_like", occurredAt = "2026-05-01T17:00:00Z")
        val fresh = activityEvent(eventId = "like-new", type = "swipe_like", occurredAt = "2026-05-01T18:00:00Z")

        val merged = mergeRefreshedPage(listOf(old), "page-2", ActivityFeedUi(items = listOf(fresh), nextCursor = "next", revealLimit = 1))

        assertEquals(listOf(fresh), merged.items)
        assertEquals("next", merged.nextCursor)
        assertEquals(listOf(fresh), mergeRefreshedPage(listOf(old), null, ActivityFeedUi(items = listOf(fresh))).items, "page 1 is the whole tab")
    }

    @Test
    fun aTabLoadedBeforeShowsAtOnceAndRefreshesBehind() =
        runTest {
            val flirt = activityEvent(eventId = "flirt-1", type = "flirt")
            val view = activityEvent(eventId = "view-1", type = "profile_view")
            val repository = FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(flirt))))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(view)))
            stateHolder.selectTab(ActivityTabUi.Views)
            repository.result = AppResult.Failure(AppError(code = "network_error", message = "Offline"))

            stateHolder.selectTab(ActivityTabUi.Flirts)

            // A23: the cached Flirts page shows (no skeleton) even though its refresh failed.
            assertEquals(listOf(flirt), stateHolder.state.value.items)
            assertFalse(stateHolder.state.value.isLoading)
        }

    @Test
    fun theBannerFiresOnlyWhenTheNewestBadgeTimeRisesFromADelta() =
        runTest {
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z")))
            val stateHolder = ActivityStateHolder(repository)
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }

            // Cold start / sign-in: the first summary is the baseline, never a banner.
            stateHolder.refreshSummarySilently(announce = false)
            stateHolder.load()
            stateHolder.selectTab(ActivityTabUi.Views)
            stateHolder.loadMore()
            assertEquals(emptyList(), banners, "A6: no banner on cold start, a tab switch or loadMore")

            // A delta while Activity is not on screen, with a newer badge time: one banner, typed by the delta.
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))
            assertEquals(listOf(ActivityBannerSignal(type = "swipe_like", item = null)), banners)

            // The same time again (a repeat summary) or Activity on screen: no banner.
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))
            stateHolder.setScreenVisible(true)
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T19:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "flirt", tab = "flirts", occurredAt = "2026-05-01T19:00:00Z"))
            assertEquals(1, banners.size)
        }

    @Test
    fun aDeltaForTheShowingTabNamesTheNewRowInTheBanner() =
        runTest {
            val newLike = activityEvent(eventId = "like-new", type = "swipe_like", occurredAt = "2026-05-01T18:00:00Z")
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt(null)))
            val stateHolder = ActivityStateHolder(repository)
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }
            stateHolder.refreshSummarySilently(announce = false)

            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(newLike), seenThrough = "2026-05-01T18:00:00Z"))
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))

            assertEquals(listOf(ActivityBannerSignal(type = "swipe_like", item = newLike)), banners)
            assertEquals(emptyList(), repository.markSeenCalls, "Activity is not on screen: nothing is marked seen")
        }

    @Test
    fun aSilentRefreshMarksTheTabSeenWhileActivityIsOnScreen() =
        runTest {
            val repository =
                FakeActivityFeedRepository(
                    result =
                        AppResult.Success(
                            ActivityFeedUi(items = listOf(activityEvent(eventId = "like-1", type = "swipe_like")), seenThrough = "2026-05-01T17:30:00Z"),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.setScreenVisible(true)
            stateHolder.load()
            stateHolder.refreshSilently()
            assertEquals(1, repository.markSeenCalls.size, "the watermark did not move")

            repository.result =
                AppResult.Success(
                    ActivityFeedUi(
                        items = listOf(activityEvent(eventId = "like-2", type = "swipe_like", occurredAt = "2026-05-01T18:00:00Z")),
                        seenThrough = "2026-05-01T18:00:00Z",
                    ),
                )
            stateHolder.refreshSilently()

            // A11: a row that arrives while the member is looking at the tab clears straight away.
            assertEquals(ActivityTabUi.Flirts to "2026-05-01T18:00:00Z", repository.markSeenCalls.last())
            assertEquals(2, repository.markSeenCalls.size)
        }

    @Test
    fun aRowRendersAsNewExactlyWhenItBadges() {
        // AC-2 badges (A16): the client's unread marker reads the same list as the server's badge.
        for (type in ActivityBadgeRules.BADGE_EVENT_TYPES) {
            assertTrue(activityEvent(eventId = type, type = type).isUnreadBadgeActivity(), "$type badges")
        }
        assertFalse(activityEvent(eventId = "m", type = "match").isUnreadBadgeActivity(), "matches live in Messages")
        assertFalse(activityEvent(eventId = "v", type = "profile_view").isUnreadBadgeActivity(), "views never badge")
        assertFalse(activityEvent(eventId = "a", type = "album_request").copy(albumRequestStatus = "approved").isUnreadBadgeActivity())
        assertFalse(activityEvent(eventId = "s", type = "swipe_like").copy(seen = true).isUnreadBadgeActivity())
    }

    @Test
    fun dismissActivityEventRemovesItemFromFeed() =
        runTest {
            val kept = activityEvent(eventId = "event-1")
            val dismissed = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(kept, dismissed))),
                )
            val stateHolder = ActivityStateHolder(repository)

            stateHolder.load()
            stateHolder.dismissActivityEvent("event-2")

            assertEquals(listOf("event-2"), repository.dismissCalls)
            assertEquals(listOf(kept), stateHolder.state.value.items)
            assertEquals("Activity dismissed", stateHolder.state.value.actionFeedback)
            assertNull(stateHolder.state.value.pendingDismissEventId)
        }
}

private class FakeActivityFeedRepository(
    var result: AppResult<ActivityFeedUi> = AppResult.Success(ActivityFeedUi(items = emptyList())),
    var summaryResult: AppResult<ActivitySummaryUi> = AppResult.Success(ActivitySummaryUi.Empty),
    var markSeenResult: AppResult<MarkActivitySeenResponseDto> =
        AppResult.Success(
            MarkActivitySeenResponseDto(markedCount = 0),
        ),
    private val results: MutableList<AppResult<ActivityFeedUi>> = mutableListOf(),
) : ActivityFeedRepository {
    val likedBack = mutableListOf<String>()
    val likedBackCouples = mutableListOf<Pair<String, String>>()

    // Who a couple's card matches (P-3b); null: both people on the card.
    var coupleMatches: List<String>? = null

    override suspend fun likeBackCouple(
        userId: String,
        pairSessionId: String,
    ): com.pynapli.shared.core.result.AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto> {
        likedBackCouples += userId to pairSessionId
        val matched = coupleMatches ?: listOf(userId, "alex-1")

        fun matchFor(id: String) =
            com.pynapli.shared.network.dto.MatchDto(
                matchId = "m-$id",
                matchedUserId = id,
                createdAt = "2026-11-11T00:00:00Z",
            )
        return com.pynapli.shared.core.result.AppResult.Success(
            com.pynapli.shared.network.dto.SwipeActionResponseDto(
                recorded = true,
                match = matched.getOrNull(0)?.let { id -> matchFor(id) },
                pairMatch = matched.getOrNull(1)?.let { id -> matchFor(id) },
            ),
        )
    }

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

    val loadCalls = mutableListOf<ActivityLoadCall>()
    val dismissCalls = mutableListOf<String>()
    val markSeenCalls = mutableListOf<Pair<ActivityTabUi, String>>()
    var summaryCalls = 0

    override suspend fun loadActivity(
        tab: ActivityTabUi,
        cursor: String?,
        limit: Int,
    ): AppResult<ActivityFeedUi> {
        loadCalls += ActivityLoadCall(tab = tab, cursor = cursor, limit = limit)
        return if (results.isNotEmpty()) {
            results.removeAt(0)
        } else {
            result
        }
    }

    override suspend fun loadSummary(): AppResult<ActivitySummaryUi> {
        summaryCalls += 1
        return summaryResult
    }

    override suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto> {
        markSeenCalls += tab to through
        return markSeenResult
    }

    override suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto> {
        dismissCalls += eventId
        return AppResult.Success(
            DismissActivityEventResponseDto(
                eventId = eventId,
                dismissed = true,
            ),
        )
    }

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> =
        AppResult.Success(
            RespondAlbumAccessResponseDto(
                eventId = eventId,
                status = if (approve) "approved" else "denied",
            ),
        )
}

private data class ActivityLoadCall(
    val tab: ActivityTabUi,
    val cursor: String?,
    val limit: Int,
)

private fun activityEvent(
    eventId: String,
    type: String = "profile_view",
    occurredAt: String = "2026-05-01T17:30:00Z",
): ActivityEventDto =
    ActivityEventDto(
        eventId = eventId,
        type = type,
        actorUserId = "actor-1",
        actorDisplayName = "Maya",
        occurredAt = occurredAt,
    )

private fun summaryAt(latestBadgeOccurredAt: String?): ActivitySummaryUi =
    ActivitySummaryUi.Empty.copy(badgeCount = if (latestBadgeOccurredAt == null) 0 else 1, latestBadgeOccurredAt = latestBadgeOccurredAt)
