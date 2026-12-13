package com.pynapli.server.activity

import com.pynapli.shared.activity.ActivityBadgeRules
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AC-2 badges (A16): one badge list (ActivityBadgeRules in :shared) drives the summary SQL, the badge sum and the
 * client's unread marker, and every badge type can be cleared by opening a client tab.
 */
class ActivityBadgeParityTest {
    // The tabs the clients show (no Matches tab: new matches live in the Messages rail).
    private val clientTabs = listOf(ActivityFeedTab.FLIRTS, ActivityFeedTab.VIEWS, ActivityFeedTab.REQUESTS)

    @Test
    fun theSummaryCountsExactlyTheSharedBadgeList() {
        val counted = JdbcActivitySummarySql.BADGE_COUNT_COLUMNS.values.flatten()

        assertEquals(ActivityBadgeRules.BADGE_EVENT_TYPES, counted.toSet())
        assertEquals(counted.size, counted.toSet().size, "no type is counted twice")
        for (type in ActivityBadgeRules.BADGE_EVENT_TYPES) {
            assertTrue("'$type'" in JdbcActivitySummarySql.ACTIVITY_SUMMARY_QUERY, "$type is in the summary SQL")
        }
    }

    @Test
    fun theBadgeIsTheSumOfEveryCountColumn() {
        val record =
            ActivitySummaryRecord(
                profileViewCount = 9,
                flirtCount = 1,
                likeCount = 2,
                albumRequestCount = 4,
                partnerInviteCount = 8,
                latestBadgeOccurredAt = Instant.EPOCH,
                psyncInviteCount = 16,
                albumGrantedCount = 32,
            )

        // Views never badge; every BADGE_COUNT_COLUMNS column does.
        assertEquals(63, record.badgeCount)
        assertEquals(6, JdbcActivitySummarySql.BADGE_COUNT_COLUMNS.size, "a new column needs its term in badgeCount")
    }

    @Test
    fun everyBadgeTypeIsClearedByOpeningSomeClientTab() {
        val clearable = clientTabs.flatMapTo(HashSet()) { it.seenEventTypes }

        for (type in ActivityBadgeRules.BADGE_EVENT_TYPES) {
            assertTrue(type in clearable, "$type badges but no client tab marks it seen")
        }
        assertEquals("match" in clearable, false, "matches are not an Activity tab")
    }

    @Test
    fun aTonightInviteIsARequestsRowCountedWithPartnerInvites() {
        // AC-6 (plan AC-9, founder Q2): folded into the existing column, so there is no new DTO field.
        assertTrue(ActivityBadgeRules.TONIGHT_INVITE in ActivityFeedTab.REQUESTS.eventTypes)
        assertTrue(ActivityBadgeRules.TONIGHT_INVITE in JdbcActivitySummarySql.BADGE_COUNT_COLUMNS.getValue("partner_invite_count"))
        assertTrue(ActivityBadgeRules.TONIGHT_INVITE in JdbcActivitySummarySql.REQUESTS_BADGE_TYPES)
        assertEquals(ActivityFeedTab.REQUESTS, ActivityFeedTab.fromEventType(ActivityBadgeRules.TONIGHT_INVITE))
        assertTrue(ActivityFeedTab.REQUESTS.interestEventTypes.isEmpty(), "Requests are never gated")
        for (retired in listOf("playing_tonight", "psync_started", "psync_expired")) {
            assertTrue(retired !in ActivityFeedTab.REQUESTS.eventTypes, "$retired is retired")
        }
        assertEquals(6, JdbcActivitySummarySql.BADGE_COUNT_COLUMNS.size)
    }

    @Test
    fun matchesAndViewsNeverBadge() {
        assertTrue("match" !in ActivityBadgeRules.BADGE_EVENT_TYPES)
        assertTrue("profile_view" !in ActivityBadgeRules.BADGE_EVENT_TYPES)
    }
}
