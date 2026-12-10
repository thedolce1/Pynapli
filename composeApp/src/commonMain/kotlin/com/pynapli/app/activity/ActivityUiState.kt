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
    val pendingAlbumActionEventId: String? = null,
    // AC-7 (A20): the row just removed from Activity and still undoable (its server call waits out the window).
    val undoableRemoval: ActivityEventDto? = null,
    // The tab that removal came from: the Undo bar shows only there (on another tab the removal stays pending).
    val undoableRemovalTab: ActivityTabUi? = null,
    val actionFeedback: String? = null,
    val errorMessage: String? = null,
) {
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
