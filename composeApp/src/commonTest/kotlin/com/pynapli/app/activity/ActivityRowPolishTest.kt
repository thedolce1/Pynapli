package com.pynapli.app.activity

import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** AC-8 row polish (Activity comb A15, A21): the pill dots, the opening tab, and the tile's presence and time. */
@OptIn(ExperimentalTime::class)
class ActivityRowPolishTest {
    private val flirtsUnread = ActivitySummaryUi.Empty.copy(badgeCount = 1, flirtCount = 1)
    private val requestsUnread = ActivitySummaryUi.Empty.copy(badgeCount = 1, albumRequestCount = 1)

    @Test
    fun pillDotsFollowTheBadgeRulesAndSkipTheTabOnScreen() {
        assertEquals(setOf(ActivityTabUi.Flirts), activityTabDots(flirtsUnread, ActivityTabUi.Views))
        assertEquals(emptySet<ActivityTabUi>(), activityTabDots(flirtsUnread, ActivityTabUi.Flirts))
        assertEquals(setOf(ActivityTabUi.Requests), activityTabDots(requestsUnread, ActivityTabUi.Flirts))
        // Every Requests badge type lights the Requests pill, the ones without a count before included.
        val otherRequests =
            listOf(
                ActivitySummaryUi.Empty.copy(partnerInviteCount = 1),
                ActivitySummaryUi.Empty.copy(psyncInviteCount = 1),
                ActivitySummaryUi.Empty.copy(albumGrantedCount = 1),
            )
        for (summary in otherRequests) {
            assertTrue(summary.hasUnread(ActivityTabUi.Requests), "$summary")
        }
        // Views never badge (Viewed Me is listed, never badged), so its pill never gets a dot.
        assertFalse(ActivitySummaryUi.Empty.copy(badgeCount = 9, flirtCount = 9, albumRequestCount = 9).hasUnread(ActivityTabUi.Views))
        assertEquals(emptySet<ActivityTabUi>(), activityTabDots(ActivitySummaryUi.Empty, ActivityTabUi.Flirts))
    }

    @Test
    fun aCappedPlansGatedLikesAreOneDotLikeAnyOther() {
        // AC-2: a Free member's gated likes reach the summary as at most 1 (countsCapped); still just a dot.
        val capped = ActivitySummaryUi.Empty.copy(badgeCount = 1, likeCount = 1, countsCapped = true)

        assertEquals(setOf(ActivityTabUi.Flirts), activityTabDots(capped, ActivityTabUi.Requests))
        assertEquals(setOf(ActivityTabUi.Flirts), ActivityUiState(summary = capped, selectedTab = ActivityTabUi.Requests).tabDots)
    }

    @Test
    fun activityOpensOnTheTabWithTheNewestUnseenItem() {
        val both = ActivitySummaryUi.Empty.copy(badgeCount = 2, flirtCount = 1, albumRequestCount = 1)

        assertEquals(ActivityTabUi.Requests, initialActivityTab(both.copy(latestBadgeTab = ActivityTabUi.Requests), ActivityTabUi.Flirts))
        assertEquals(ActivityTabUi.Flirts, initialActivityTab(both.copy(latestBadgeTab = ActivityTabUi.Flirts), ActivityTabUi.Requests))
        // An older server names no tab: the only tab with something unseen, else Flirts.
        assertEquals(ActivityTabUi.Requests, initialActivityTab(requestsUnread, ActivityTabUi.Flirts))
        assertEquals(ActivityTabUi.Flirts, initialActivityTab(both, ActivityTabUi.Views))
        // Nothing unseen: where the member left it.
        assertEquals(ActivityTabUi.Views, initialActivityTab(ActivitySummaryUi.Empty, ActivityTabUi.Views))
        // A stale hint for a tab with nothing unseen is ignored.
        assertEquals(ActivityTabUi.Flirts, initialActivityTab(flirtsUnread.copy(latestBadgeTab = ActivityTabUi.Requests), ActivityTabUi.Views))
        assertEquals(ActivityTabUi.Requests, ActivityTabUi.fromApiValue("requests"))
        assertEquals(null, ActivityTabUi.fromApiValue("matches"))
    }

    @Test
    fun aTileShowsTheServersPresenceFlagAndNeverMakesOneUp() {
        // A21: the server sends actorOnline through the Grid's presence gate; the tile only maps it.
        assertTrue(event().copy(actorOnline = true).toActivityProfileCardUi().online)
        assertFalse(event().toActivityProfileCardUi().online)
    }

    @Test
    fun aTileCaptionSaysWhatTheyDidAndHowLongAgo() {
        val now = Instant.parse("2026-12-10T18:00:00Z").toEpochMilliseconds()

        assertEquals(ActivityTileCaption("viewed you", "2h"), event(occurredAt = "2026-12-10T15:30:00Z").tileCaption(now, TimeZone.UTC))
        assertEquals(ActivityTileCaption("viewed you", "Dec 3"), event(occurredAt = "2026-12-03T09:15:00Z").tileCaption(now, TimeZone.UTC))
        assertEquals(
            ActivityTileCaption("Maya & Alex liked you together", "4m"),
            event(type = "swipe_like", occurredAt = "2026-12-10T17:56:00Z")
                .copy(pairUserId = "alex-1", pairDisplayName = "Alex")
                .tileCaption(now, TimeZone.UTC),
        )
    }

    private fun event(
        type: String = "profile_view",
        occurredAt: String = "2026-12-10T17:00:00Z",
    ): ActivityEventDto =
        ActivityEventDto(
            eventId = "event-1",
            type = type,
            actorUserId = "actor-1",
            actorDisplayName = "Maya",
            occurredAt = occurredAt,
        )
}
