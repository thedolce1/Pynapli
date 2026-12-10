package com.pynapli.app.activity

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.SubscriptionTier

@Immutable
data class ActivityUiState(
    // Likes the viewer has answered from Activity (event ids), so the button shows it's done.
    val likedBackEventIds: Set<String> = emptySet(),
    val items: List<ActivityEventDto> = emptyList(),
    val selectedTab: ActivityTabUi = ActivityTabUi.Flirts,
    val summary: ActivitySummaryUi = ActivitySummaryUi.Empty,
    val nextCursor: String? = null,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val entitlementTier: String? = null,
    val revealLimit: Int? = null,
    // AC-7 (A12): more Likes You / Viewed Me people wait behind the plan's reveal. A flag, never how many: the
    // wall is always the same fixed set of locked tiles.
    val hasGated: Boolean = false,
    // A14: album requests whose Deny/Grant is in flight (event ids), one entry per row.
    val pendingAlbumActionEventIds: Set<String> = emptySet(),
    // AC-7 (A20): the row just removed from Activity and still undoable (its server call waits out the window).
    val undoableRemoval: ActivityEventDto? = null,
    // The tab that removal came from: the Undo bar shows only there (on another tab the removal stays pending).
    val undoableRemovalTab: ActivityTabUi? = null,
    val actionFeedback: String? = null,
    val errorMessage: String? = null,
    // A22: a pull-to-refresh the member started is running (drives the pull indicator only; a plain open or a
    // background refresh never spins it).
    val isPullRefreshing: Boolean = false,
) {
    /** A15: the pills that carry an unread dot (never a number). */
    val tabDots: Set<ActivityTabUi>
        get() = activityTabDots(summary, selectedTab)

    /** AC-7 (A20): the Undo bar is up: a removal is still undoable and the member is on the tab it came from. */
    val showsUndoBar: Boolean
        get() = undoableRemoval != null && undoableRemovalTab == selectedTab

    /** AC-7 (A19): the gated wall's tier-aware upsell copy for the selected tab. */
    val upsellCopy: ActivityUpsellCopy
        get() = activityUpsellCopy(selectedTab, entitlementTier)

    val activityBadgeCount: Int
        get() = summary.badgeCount

    /** AC-2 badges: a capped plan's badge is a dot, never a number (no count of gated people). */
    val activityBadgeDotOnly: Boolean
        get() = summary.countsCapped
}

@Immutable
data class ActivitySummaryUi(
    val badgeCount: Int,
    val flirtCount: Int,
    val likeCount: Int,
    val albumRequestCount: Int,
    val partnerInviteCount: Int,
    val latestBadgeOccurredAt: String?,
    // AC-2 badges: the plan caps Likes You / Viewed Me; the counts are clamped server-side and render as dots.
    val countsCapped: Boolean = false,
    // A15: the Requests badge types with no count of their own before (an open Psync invite, an album shared with you).
    val psyncInviteCount: Int = 0,
    val albumGrantedCount: Int = 0,
    // A15: the tab holding the newest unseen badge row (null: nothing unseen, or an older server).
    val latestBadgeTab: ActivityTabUi? = null,
) {
    companion object {
        val Empty =
            ActivitySummaryUi(
                badgeCount = 0,
                flirtCount = 0,
                likeCount = 0,
                albumRequestCount = 0,
                partnerInviteCount = 0,
                latestBadgeOccurredAt = null,
            )
    }
}

enum class ActivityTabUi(
    val label: String,
    val apiValue: String,
) {
    // Mobile Activity surface: Flirts (unified inbound interest — taps + swipe-likes + pineapples,
    // with their notes — and the premium reveal money surface), Views, and Requests (album-access +
    // partner/psync/tonight invites). Matches live in the Messages new-matches rail.
    Flirts("Flirts", "flirts"),
    Views("Views", "views"),
    Requests("Requests", "requests"),
    ;

    companion object {
        fun fromApiValue(value: String?): ActivityTabUi? = entries.firstOrNull { it.apiValue == value }
    }
}

/**
 * A15: whether [tab] holds something unseen, by the AC-2 badge rules (ActivityBadgeRules): Flirts its unseen flirts
 * and likes (on a capped plan every gated one together counts as one, so it is a dot all the same), Requests its
 * pending album requests, partner invites, open Psync invites and album grants. Views never: Viewed Me is listed,
 * never badged (as Grindr), so its pill gets no dot either.
 */
internal fun ActivitySummaryUi.hasUnread(tab: ActivityTabUi): Boolean =
    when (tab) {
        ActivityTabUi.Flirts -> flirtCount + likeCount > 0
        ActivityTabUi.Views -> false
        ActivityTabUi.Requests -> albumRequestCount + partnerInviteCount + psyncInviteCount + albumGrantedCount > 0
    }

/** A15: the pills that show an unread dot: every tab with something unseen, except the one being looked at. */
internal fun activityTabDots(
    summary: ActivitySummaryUi,
    selectedTab: ActivityTabUi,
): Set<ActivityTabUi> = ActivityTabUi.entries.filterTo(mutableSetOf()) { it != selectedTab && summary.hasUnread(it) }

/**
 * A15: the tab Activity opens on when the member taps into it (no deep link): the one holding the newest unseen
 * item, so a nav badge lit by a request never opens on an empty Flirts. The server names that tab; an older server
 * doesn't, so then the only tab with something unseen, or Flirts when both have. Nothing unseen: [current] (where
 * they left it).
 */
internal fun initialActivityTab(
    summary: ActivitySummaryUi,
    current: ActivityTabUi,
): ActivityTabUi {
    summary.latestBadgeTab?.takeIf { summary.hasUnread(it) }?.let { return it }
    val unread = ActivityTabUi.entries.filter { summary.hasUnread(it) }
    return when {
        unread.isEmpty() -> current
        unread.size == 1 -> unread.single()
        else -> ActivityTabUi.Flirts
    }
}

/**
 * Flirts and Views render as a 2-up profile grid (FOMO teaser). Requests keeps action
 * rows (album review / invite CTAs), so it stays the list layout.
 */
internal fun ActivityTabUi.isFomoGridTab(): Boolean = this == ActivityTabUi.Flirts || this == ActivityTabUi.Views

@Immutable
data class ActivityFeedUi(
    val items: List<ActivityEventDto>,
    val nextCursor: String? = null,
    val entitlementTier: String? = null,
    val revealLimit: Int? = null,
    val hasGated: Boolean = false,
    // AC-2 badges (A5): the tab watermark (first page only), echoed back by ActivityFeedRepository.markTabSeen.
    val seenThrough: String? = null,
) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 30
    }
}

/** AC-7 (A19): what the gated wall says. Never a number (no count of gated people). */
@Immutable
data class ActivityUpsellCopy(
    val title: String,
    val subtitle: String,
)

/**
 * AC-7 (A19): tier-aware upsell for the gated Likes You / Viewed Me wall. Free (or a plan the client doesn't know)
 * is told Social or Select shows who; Social, which already reveals some, is told Select shows everyone. [tier] is
 * the feed's entitlementTier: the server's plan for the viewer, a linked partner's shared plan included.
 */
internal fun activityUpsellCopy(
    tab: ActivityTabUi,
    tier: String?,
): ActivityUpsellCopy {
    val views = tab == ActivityTabUi.Views
    return if (tier == SubscriptionTier.SOCIAL) {
        ActivityUpsellCopy(
            title = "See everyone with Select",
            subtitle = if (views) "More people viewed you" else "More people liked you",
        )
    } else {
        ActivityUpsellCopy(
            title = if (views) "See who viewed you" else "See who liked you",
            subtitle = "With Social or Select",
        )
    }
}
