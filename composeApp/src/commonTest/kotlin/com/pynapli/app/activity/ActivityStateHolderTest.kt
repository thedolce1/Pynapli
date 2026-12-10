package com.pynapli.app.activity

import com.pynapli.shared.activity.ActivityBadgeRules
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ActivityDeltaDto
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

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
                                hasGated = true,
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
            assertEquals(true, state.hasGated)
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
                                flirtCount = 1,
                                likeCount = 2,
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
                                flirtCount = 0,
                                likeCount = 0,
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
                                flirtCount = 1,
                                likeCount = 1,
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
                                flirtCount = 1,
                                likeCount = 1,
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
    fun aReloadRefetchesAsDeepAsTheRowsLoadedAndADeltaRefetchesPageOne() =
        runTest {
            // A9: a refresh is canonical. 35 rows loaded over two pages: an explicit reload asks for 35, and what it
            // serves replaces the list, so a row gone on the server (blocked, dismissed elsewhere) leaves too.
            val page1 = (1..30).map { activityEvent(eventId = "like-$it", type = "swipe_like") }
            val page2 = (31..35).map { activityEvent(eventId = "like-$it", type = "swipe_like") }
            val repository =
                FakeActivityFeedRepository(
                    results =
                        mutableListOf(
                            AppResult.Success(ActivityFeedUi(items = page1, nextCursor = "page-2")),
                            AppResult.Success(ActivityFeedUi(items = page2, nextCursor = "page-3")),
                        ),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()
            stateHolder.loadMore()
            assertEquals(35, stateHolder.state.value.items.size)

            val newLike = activityEvent(eventId = "like-new", type = "swipe_like", occurredAt = "2026-05-01T18:00:00Z")
            // like-20 was blocked meanwhile; the server answers 35 rows with a cursor past them.
            val fresh = listOf(newLike) + (page1 + page2).filterNot { it.eventId == "like-20" }
            repository.result = AppResult.Success(ActivityFeedUi(items = fresh, nextCursor = "page-after-35"))
            stateHolder.load()

            assertEquals(35, repository.loadCalls.last().limit)
            assertNull(repository.loadCalls.last().cursor)
            assertEquals(fresh, stateHolder.state.value.items)
            assertEquals("page-after-35", stateHolder.state.value.nextCursor)

            // A realtime delta refetches page 1 only; it replaces the list and resets the cursor (still canonical).
            val newerLike = activityEvent(eventId = "like-newer", type = "swipe_like", occurredAt = "2026-05-01T19:00:00Z")
            val freshPage1 = (listOf(newerLike) + fresh).take(ActivityFeedUi.DEFAULT_PAGE_SIZE)
            repository.result = AppResult.Success(ActivityFeedUi(items = freshPage1, nextCursor = "page-2-again"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T19:00:00Z"))

            assertEquals(ActivityFeedUi.DEFAULT_PAGE_SIZE, repository.loadCalls.last().limit)
            assertNull(repository.loadCalls.last().cursor)
            assertEquals(freshPage1, stateHolder.state.value.items)
            assertEquals("page-2-again", stateHolder.state.value.nextCursor)

            // A resume refetch is page 1 too, and a short list on reload still asks for a full page.
            stateHolder.refreshSilently()
            assertEquals(ActivityFeedUi.DEFAULT_PAGE_SIZE, repository.loadCalls.last().limit)
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(newLike)))
            stateHolder.load()
            stateHolder.load()
            assertEquals(ActivityFeedUi.DEFAULT_PAGE_SIZE, repository.loadCalls.last().limit)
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
            // Each step below sees a NEWER badge time, so any of them announcing would banner.
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T17:10:00Z"))
            stateHolder.load()
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(activityEvent(eventId = "view-1")), nextCursor = "views-2"))
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T17:20:00Z"))
            stateHolder.selectTab(ActivityTabUi.Views)
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T17:30:00Z"))
            stateHolder.loadMore()
            assertEquals("views-2", repository.loadCalls.last().cursor, "loadMore ran")
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T17:40:00Z"))
            stateHolder.selectTab(ActivityTabUi.Flirts)
            // A resume re-baselines quietly.
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T17:50:00Z"))
            stateHolder.refreshSummarySilently(announce = false)
            assertEquals(emptyList(), banners, "A6: no banner on cold start, a load, a tab switch, loadMore or a resume")

            // A delta while Activity is not on screen, with a newer badge time: one banner, typed by the delta.
            stateHolder.selectTab(ActivityTabUi.Views)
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
            assertEquals(1, repository.markSeenCalls.size, "nothing new arrived")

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
    fun theBannerNamesNobodyWhenTheServedRowIsNotTheNewBadge() =
        runTest {
            // A gated like arrives: the page serves only an older revealed (still unread) like, which must not be
            // named. An equal instant written differently still names the row.
            val olderLike = activityEvent(eventId = "like-old", type = "swipe_like", occurredAt = "2026-05-01T17:00:00Z")
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z")))
            val stateHolder = ActivityStateHolder(repository)
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }
            stateHolder.refreshSummarySilently(announce = false)

            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(olderLike)))
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))
            assertEquals(listOf(ActivityBannerSignal(type = "swipe_like", item = null)), banners, "anonymous, never the older liker")

            val newLike = activityEvent(eventId = "like-new", type = "swipe_like", occurredAt = "2026-05-01T19:00:00.000Z")
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(newLike, olderLike)))
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T19:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T19:00:00Z"))
            assertEquals(ActivityBannerSignal(type = "swipe_like", item = newLike), banners.last())
        }

    @Test
    fun aGatedRowArrivingWhileActivityIsInFrontMarksTheTabSeen() =
        runTest {
            // No new row is served (the like is gated), but the badge time rose on the tab the member is looking at.
            val shown = activityEvent(eventId = "like-1", type = "swipe_like")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(shown), seenThrough = "2026-05-01T17:30:00Z")),
                    summaryResult = AppResult.Success(summaryAt("2026-05-01T17:30:00Z")),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.setScreenVisible(true)
            stateHolder.load()
            assertEquals(1, repository.markSeenCalls.size)

            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(shown), seenThrough = "2026-05-01T18:00:01Z"))
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))

            assertEquals(ActivityTabUi.Flirts to "2026-05-01T18:00:01Z", repository.markSeenCalls.last())
            assertEquals(2, repository.markSeenCalls.size)

            // Nothing new and the badge time did not rise: no seen call.
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))
            assertEquals(2, repository.markSeenCalls.size)
        }

    @Test
    fun aSeenDeltaRefetchesOnlyTheSummaryAndNeverBanners() =
        runTest {
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z")))
            val stateHolder = ActivityStateHolder(repository)
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }
            stateHolder.refreshSummarySilently(announce = false)
            val loadsBefore = repository.loadCalls.size
            val summariesBefore = repository.summaryCalls

            // Another device of theirs cleared the badge; meanwhile a like came in (the summary shows it).
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z").copy(badgeCount = 3))
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = ActivityBadgeRules.SEEN_DELTA_TYPE, tab = "all", occurredAt = "2026-05-01T18:00:00Z"))

            assertEquals(summariesBefore + 1, repository.summaryCalls)
            assertEquals(3, stateHolder.state.value.activityBadgeCount)
            assertEquals(loadsBefore, repository.loadCalls.size, "no feed refetch")
            assertEquals(emptyList(), repository.markSeenCalls, "no seen call (two devices never ping-pong)")
            assertEquals(emptyList(), banners)

            // The like's own delta still banners: the seen delta did not move the high-water.
            stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "views", occurredAt = "2026-05-01T18:00:00Z"))
            assertEquals(listOf(ActivityBannerSignal(type = "swipe_like", item = null)), banners)
        }

    @Test
    fun aSummaryInFlightAtSignOutNeverLandsInTheNextSession() =
        runTest {
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z").copy(badgeCount = 5)))
            val stateHolder = ActivityStateHolder(repository)
            val gate = CompletableDeferred<Unit>()
            repository.summaryGate = gate
            val inFlight = launch { stateHolder.refreshSummarySilently() }
            testScheduler.runCurrent()

            stateHolder.reset()
            gate.complete(Unit)
            inFlight.join()

            assertEquals(0, stateHolder.state.value.activityBadgeCount, "account A's badge never shows for account B")
            // B's first summary is still B's baseline (never a banner), not a rise over A's time.
            repository.summaryGate = null
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.refreshSummarySilently()
            assertEquals(emptyList(), banners)
        }

    @Test
    fun aSignOutDuringADeltasSummaryNeverMarksTheNextMembersTab() =
        runTest {
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z")))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.setScreenVisible(true)
            stateHolder.load()
            val seenBefore = repository.markSeenCalls.size

            // A's delta brings a new row with A's watermark; the summary after it is still in flight at sign-out.
            val newLike = activityEvent(eventId = "like-new", type = "swipe_like", occurredAt = "2026-05-01T18:00:00Z")
            repository.result = AppResult.Success(ActivityFeedUi(items = listOf(newLike), seenThrough = "2026-05-01T18:00:01Z"))
            val gate = CompletableDeferred<Unit>()
            repository.summaryGate = gate
            val inFlight =
                launch {
                    stateHolder.onRealtimeDelta(ActivityDeltaDto(type = "swipe_like", tab = "flirts", occurredAt = "2026-05-01T18:00:00Z"))
                }
            testScheduler.runCurrent()

            stateHolder.reset()
            stateHolder.setScreenVisible(true)
            gate.complete(Unit)
            inFlight.join()

            assertEquals(seenBefore, repository.markSeenCalls.size, "A's watermark never marks B's tab")
        }

    @Test
    fun aReconnectRacingAResumeNeverBanners() =
        runTest {
            val clock = TestTimeSource()
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(summaryAt("2026-05-01T17:00:00Z")))
            val stateHolder = ActivityStateHolder(repository, clock)
            val banners = mutableListOf<ActivityBannerSignal>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.banners.collect { banners += it } }
            stateHolder.refreshSummarySilently(announce = false)

            // Web: the laptop wakes; the reconnect summary lands before the resume one and sees what came in away.
            stateHolder.onAppResumed()
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T18:00:00Z"))
            stateHolder.onRealtimeReconnected()
            assertEquals(emptyList(), banners, "A6: never on resume")

            // Long after the resume, a reconnect that finds something new does banner.
            clock += ActivityStateHolder.RESUME_QUIET_WINDOW + 1.seconds
            repository.summaryResult = AppResult.Success(summaryAt("2026-05-01T19:00:00Z"))
            stateHolder.onRealtimeReconnected()
            assertEquals(listOf(ActivityBannerSignal(type = null, item = null)), banners)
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
    fun removeFromActivityHidesTheRowAndDismissesOnlyAfterTheUndoWindow() =
        runTest {
            val kept = activityEvent(eventId = "event-1")
            val removed = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(kept, removed))),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.runCurrent()

            // AC-7 (A20): gone at once, undoable, and nothing sent yet (the server has no undismiss).
            assertEquals(listOf(kept), stateHolder.state.value.items)
            assertEquals(removed, stateHolder.state.value.undoableRemoval)
            assertEquals(emptyList(), repository.dismissCalls)

            // A refresh inside the window never brings it back.
            stateHolder.load()
            assertEquals(listOf(kept), stateHolder.state.value.items)

            testScheduler.advanceTimeBy(ActivityStateHolder.REMOVE_UNDO_WINDOW + 1.seconds)
            testScheduler.runCurrent()
            assertEquals(listOf("event-2"), repository.dismissCalls)
            assertNull(stateHolder.state.value.undoableRemoval)
        }

    @Test
    fun undoPutsTheRowBackWhereItWasAndSendsNothing() =
        runTest {
            val first = activityEvent(eventId = "event-1")
            val second = activityEvent(eventId = "event-2")
            val third = activityEvent(eventId = "event-3")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(first, second, third))),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.runCurrent()
            stateHolder.undoRemoval()
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(first, second, third), stateHolder.state.value.items)
            assertNull(stateHolder.state.value.undoableRemoval)
            assertEquals(emptyList(), repository.dismissCalls, "an undone removal never reaches the server")
        }

    @Test
    fun aSecondRemovalCommitsTheFirstAtOnce() =
        runTest {
            val first = activityEvent(eventId = "event-1")
            val second = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(first, second))),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-1") }
            testScheduler.runCurrent()
            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.runCurrent()

            assertEquals(listOf("event-1"), repository.dismissCalls)
            assertEquals(second, stateHolder.state.value.undoableRemoval)
            stateHolder.undoRemoval()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(second), stateHolder.state.value.items, "Undo restores only the latest removal")
            assertEquals(listOf("event-1"), repository.dismissCalls)
        }

    @Test
    fun aFailedDismissPutsTheRowBackAndSaysSo() =
        runTest {
            val kept = activityEvent(eventId = "event-1")
            val removed = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(kept, removed))),
                )
            repository.dismissResult = AppResult.Failure(AppError(code = "network_error", message = "Offline"))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.advanceUntilIdle()

            assertEquals(listOf("event-2"), repository.dismissCalls)
            assertEquals(listOf(kept, removed), stateHolder.state.value.items)
            assertEquals("Offline", stateHolder.state.value.errorMessage)
        }

    @Test
    fun aDismissThatFindsTheRowAlreadyGoneCountsAsDone() =
        runTest {
            // Dismissed on another device, the actor blocked or deleted, moderation: the server has no such row.
            for (code in listOf("ACTIVITY_EVENT_NOT_FOUND", "HTTP_404")) {
                val kept = activityEvent(eventId = "event-1")
                val removed = activityEvent(eventId = "event-2")
                val repository =
                    FakeActivityFeedRepository(
                        result = AppResult.Success(ActivityFeedUi(items = listOf(kept, removed))),
                    )
                repository.dismissResult = AppResult.Failure(AppError(code = code, message = "Activity item was not found."))
                val stateHolder = ActivityStateHolder(repository)
                stateHolder.load()
                val summariesBefore = repository.summaryCalls

                launch { stateHolder.removeFromActivity("event-2") }
                testScheduler.advanceUntilIdle()

                assertEquals(listOf("event-2"), repository.dismissCalls, code)
                assertEquals(listOf(kept), stateHolder.state.value.items, "$code: the row stays gone")
                assertNull(stateHolder.state.value.errorMessage, "$code: no error")
                assertTrue(repository.summaryCalls > summariesBefore, "$code: the summary is refetched")
            }
        }

    @Test
    fun aCommittedRemovalStaysOutOfAStaleRefreshOrPage() =
        runTest {
            // A refresh or page read just before the dismiss landed still serves the row.
            val kept = activityEvent(eventId = "event-1")
            val removed = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(kept, removed), nextCursor = "page-2")),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("event-2"), repository.dismissCalls)

            stateHolder.load()
            assertEquals(listOf(kept), stateHolder.state.value.items, "a stale refresh never brings it back")
            stateHolder.loadMore()
            assertEquals(listOf(kept), stateHolder.state.value.items, "nor does a stale page")
            stateHolder.refreshSilently()
            assertEquals(listOf(kept), stateHolder.state.value.items)

            // Sign-out ends the session's filter.
            stateHolder.reset()
            stateHolder.load()
            assertEquals(listOf(kept, removed), stateHolder.state.value.items)
        }

    @Test
    fun theUndoBarShowsOnlyOnTheRemovalsTabAndTheRemovalStillCommits() =
        runTest {
            val kept = activityEvent(eventId = "event-1")
            val removed = activityEvent(eventId = "event-2")
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = listOf(kept, removed))),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-2") }
            testScheduler.runCurrent()
            assertEquals(ActivityTabUi.Flirts, stateHolder.state.value.undoableRemovalTab)
            assertTrue(stateHolder.state.value.showsUndoBar)

            // On another tab the removal stays pending, without the bar (Undo there would restore out of sight).
            stateHolder.selectTab(ActivityTabUi.Views)
            assertFalse(stateHolder.state.value.showsUndoBar)
            assertEquals(removed, stateHolder.state.value.undoableRemoval)
            assertEquals(emptyList(), repository.dismissCalls)

            // Back on its tab within the window, the bar is back.
            stateHolder.selectTab(ActivityTabUi.Flirts)
            assertTrue(stateHolder.state.value.showsUndoBar)
            assertEquals(listOf(kept), stateHolder.state.value.items)

            stateHolder.selectTab(ActivityTabUi.Views)
            testScheduler.advanceTimeBy(ActivityStateHolder.REMOVE_UNDO_WINDOW + 1.seconds)
            testScheduler.runCurrent()
            assertEquals(listOf("event-2"), repository.dismissCalls, "the window ending commits it")
            assertNull(stateHolder.state.value.undoableRemoval)
            assertNull(stateHolder.state.value.undoableRemovalTab)
            assertFalse(stateHolder.state.value.showsUndoBar)
        }

    @Test
    fun signingOutDuringTheWindowSendsNothingForTheOldSession() =
        runTest {
            val removed = activityEvent(eventId = "event-1")
            val repository = FakeActivityFeedRepository(result = AppResult.Success(ActivityFeedUi(items = listOf(removed))))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()

            launch { stateHolder.removeFromActivity("event-1") }
            testScheduler.runCurrent()
            stateHolder.reset()
            testScheduler.advanceUntilIdle()

            assertEquals(emptyList(), repository.dismissCalls)
        }

    @Test
    fun upsellCopyIsTierAwareAndNeverANumber() {
        // AC-7 (A19): Free (or an unknown plan) hears Social or Select; Social hears Select.
        assertEquals(ActivityUpsellCopy("See who liked you", "With Social or Select"), activityUpsellCopy(ActivityTabUi.Flirts, SubscriptionTier.FREE))
        assertEquals(ActivityUpsellCopy("See who viewed you", "With Social or Select"), activityUpsellCopy(ActivityTabUi.Views, SubscriptionTier.FREE))
        assertEquals(activityUpsellCopy(ActivityTabUi.Flirts, SubscriptionTier.FREE), activityUpsellCopy(ActivityTabUi.Flirts, null))
        assertEquals(ActivityUpsellCopy("See everyone with Select", "More people liked you"), activityUpsellCopy(ActivityTabUi.Flirts, SubscriptionTier.SOCIAL))
        assertEquals(ActivityUpsellCopy("See everyone with Select", "More people viewed you"), activityUpsellCopy(ActivityTabUi.Views, SubscriptionTier.SOCIAL))
        for (tier in listOf(null, SubscriptionTier.FREE, SubscriptionTier.SOCIAL, SubscriptionTier.SELECT)) {
            for (tab in ActivityTabUi.entries) {
                val copy = activityUpsellCopy(tab, tier)
                assertFalse((copy.title + copy.subtitle).any { it.isDigit() }, "no count in $copy")
            }
        }
        assertEquals("See who liked you", ActivityUiState(entitlementTier = SubscriptionTier.FREE).upsellCopy.title)
    }

    @Test
    fun enteringActivityFromTheNavOpensTheTabWithTheNewestUnseenItemAndMarksOnlyThatTab() =
        runTest {
            // AC-8 (A15): the only unseen item is an album request; the member left Activity on Flirts.
            val requestsUnread =
                ActivitySummaryUi.Empty.copy(
                    badgeCount = 1,
                    albumRequestCount = 1,
                    latestBadgeOccurredAt = "2026-05-01T17:30:00Z",
                    latestBadgeTab = ActivityTabUi.Requests,
                )
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = emptyList(), seenThrough = "2026-05-01T17:31:00Z")),
                    summaryResult = AppResult.Success(requestsUnread),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.refreshSummarySilently(announce = false)
            assertEquals(ActivityTabUi.Flirts, stateHolder.state.value.selectedTab)
            assertEquals(setOf(ActivityTabUi.Requests), stateHolder.state.value.tabDots)

            stateHolder.preselectTabOnOpen()

            // No fetch yet (the screen's open load fetches), so no tab is marked before it is shown.
            assertEquals(ActivityTabUi.Requests, stateHolder.state.value.selectedTab)
            assertEquals(emptyList<ActivityLoadCall>(), repository.loadCalls)
            stateHolder.load()
            assertEquals(listOf(ActivityTabUi.Requests), repository.loadCalls.map { it.tab })
            assertEquals(listOf(ActivityTabUi.Requests to "2026-05-01T17:31:00Z"), repository.markSeenCalls)
        }

    @Test
    fun enteringActivityWithNothingUnseenKeepsTheTabTheMemberLeft() =
        runTest {
            val repository = FakeActivityFeedRepository(summaryResult = AppResult.Success(ActivitySummaryUi.Empty))
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.selectTab(ActivityTabUi.Views)

            stateHolder.preselectTabOnOpen()

            assertEquals(ActivityTabUi.Views, stateHolder.state.value.selectedTab)
        }

    @Test
    fun pullToRefreshIsAnExplicitDeepReloadThatMarksTheTabSeen() =
        runTest {
            // AC-8 (A22): 40 rows loaded (two pages); a pull refetches as deep as that, then marks the tab seen.
            val forty = (1..40).map { activityEvent(eventId = "event-$it", type = "flirt") }
            val repository =
                FakeActivityFeedRepository(
                    result = AppResult.Success(ActivityFeedUi(items = forty, seenThrough = "2026-05-01T17:31:00Z")),
                )
            val stateHolder = ActivityStateHolder(repository)
            stateHolder.load()
            repository.loadCalls.clear()
            repository.markSeenCalls.clear()
            val gate = CompletableDeferred<Unit>()
            repository.summaryGate = gate

            val pull = launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.pullToRefresh() }

            assertTrue(stateHolder.state.value.isPullRefreshing, "the pull indicator spins while the reload runs")
            gate.complete(Unit)
            pull.join()
            assertFalse(stateHolder.state.value.isPullRefreshing)
            assertEquals(listOf(ActivityLoadCall(tab = ActivityTabUi.Flirts, cursor = null, limit = 40)), repository.loadCalls)
            assertEquals(listOf(ActivityTabUi.Flirts to "2026-05-01T17:31:00Z"), repository.markSeenCalls)
        }

    @Test
    fun anOrdinaryOpenNeverSpinsThePullIndicator() =
        runTest {
            val repository = FakeActivityFeedRepository()
            val gate = CompletableDeferred<Unit>()
            repository.summaryGate = gate
            val stateHolder = ActivityStateHolder(repository)

            val open = launch(UnconfinedTestDispatcher(testScheduler)) { stateHolder.load() }

            assertFalse(stateHolder.state.value.isPullRefreshing)
            gate.complete(Unit)
            open.join()
        }

    @Test
    fun aSecondTapOnARowWhoseAnswerIsInFlightSendsNothing() =
        runTest {
            // AC-8 review: Grant then Deny on the same row before the first answer lands is one decision, not two.
            val repository = FakeActivityFeedRepository()
            val stateHolder = ActivityStateHolder(repository)
            val gate = CompletableDeferred<Unit>()
            repository.respondGates["album-a"] = gate

            val grant = launch { stateHolder.respondToAlbumRequest("album-a", approve = true) }
            testScheduler.runCurrent()
            assertEquals(setOf("album-a"), stateHolder.state.value.pendingAlbumActionEventIds)

            stateHolder.respondToAlbumRequest("album-a", approve = false)
            gate.complete(Unit)
            grant.join()

            assertEquals(listOf("album-a" to true), repository.respondCalls)
            assertEquals("Album access granted", stateHolder.state.value.actionFeedback)
            assertEquals(emptySet<String>(), stateHolder.state.value.pendingAlbumActionEventIds)
        }

    @Test
    fun answeringOneRowNeverReEnablesAnotherRowStillInFlight() =
        runTest {
            // AC-8 review: rows A and B in flight together; A's answer landing leaves B disabled until B's lands.
            val repository = FakeActivityFeedRepository()
            val stateHolder = ActivityStateHolder(repository)
            val gateA = CompletableDeferred<Unit>()
            val gateB = CompletableDeferred<Unit>()
            repository.respondGates["album-a"] = gateA
            repository.respondGates["album-b"] = gateB

            val a = launch { stateHolder.respondToAlbumRequest("album-a", approve = true) }
            val b = launch { stateHolder.respondToAlbumRequest("album-b", approve = true) }
            testScheduler.runCurrent()
            assertEquals(setOf("album-a", "album-b"), stateHolder.state.value.pendingAlbumActionEventIds)

            gateA.complete(Unit)
            a.join()
            assertEquals(setOf("album-b"), stateHolder.state.value.pendingAlbumActionEventIds)

            gateB.complete(Unit)
            b.join()
            assertEquals(emptySet<String>(), stateHolder.state.value.pendingAlbumActionEventIds)
            assertEquals(listOf("album-a" to true, "album-b" to true), repository.respondCalls)
        }

    @Test
    fun aDecisionCancelledMidCallReleasesItsRow() =
        runTest {
            // The member leaves the tab mid-request (the screen's scope is cancelled): the row's buttons come back.
            val repository = FakeActivityFeedRepository()
            val stateHolder = ActivityStateHolder(repository)
            repository.respondGates["album-a"] = CompletableDeferred()

            val grant = launch { stateHolder.respondToAlbumRequest("album-a", approve = true) }
            testScheduler.runCurrent()
            assertEquals(setOf("album-a"), stateHolder.state.value.pendingAlbumActionEventIds)

            grant.cancel()
            grant.join()
            assertEquals(emptySet<String>(), stateHolder.state.value.pendingAlbumActionEventIds)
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

    // When set, loadSummary waits for it (a summary still in flight).
    var summaryGate: CompletableDeferred<Unit>? = null

    override suspend fun loadSummary(): AppResult<ActivitySummaryUi> {
        summaryCalls += 1
        val result = summaryResult
        summaryGate?.await()
        return result
    }

    override suspend fun markTabSeen(
        tab: ActivityTabUi,
        through: String,
    ): AppResult<MarkActivitySeenResponseDto> {
        markSeenCalls += tab to through
        return markSeenResult
    }

    var dismissResult: AppResult<DismissActivityEventResponseDto>? = null

    override suspend fun dismissActivityEvent(eventId: String): AppResult<DismissActivityEventResponseDto> {
        dismissCalls += eventId
        return dismissResult ?: AppResult.Success(
            DismissActivityEventResponseDto(
                eventId = eventId,
                dismissed = true,
            ),
        )
    }

    val respondCalls = mutableListOf<Pair<String, Boolean>>()

    // Per event id: when set, that decision waits for it (still in flight).
    val respondGates = mutableMapOf<String, CompletableDeferred<Unit>>()

    override suspend fun respondToAlbumRequest(
        eventId: String,
        approve: Boolean,
    ): AppResult<RespondAlbumAccessResponseDto> {
        respondCalls += eventId to approve
        respondGates[eventId]?.await()
        return AppResult.Success(
            RespondAlbumAccessResponseDto(
                eventId = eventId,
                status = if (approve) "approved" else "denied",
            ),
        )
    }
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

private fun summaryAt(latestBadgeOccurredAt: String?): ActivitySummaryUi = ActivitySummaryUi.Empty.copy(badgeCount = if (latestBadgeOccurredAt == null) 0 else 1, latestBadgeOccurredAt = latestBadgeOccurredAt)
