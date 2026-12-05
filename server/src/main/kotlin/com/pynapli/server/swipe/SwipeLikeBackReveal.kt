package com.pynapli.server.swipe

import com.pynapli.server.activity.ACTIVITY_MAX_LIMIT
import com.pynapli.server.activity.ActivityFeedTab
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.shared.network.dto.SwipeAction
import java.util.UUID

/**
 * S2-6a review: whether [viewerUserId]'s Likes You reveals [likerUserId], by the Activity feed's own rule
 * (ActivityFeedActions.listActivity): on a plan with a capped reveal (`activityRevealLimit`, Free 1,
 * Social 10) only the newest visible rows of a tab are revealed, after the feed's block, contact-block
 * and risk filters. The liker is revealed when their like (or the "liked you together" row naming them
 * as the partner) is among the revealed rows of the Flirts tab or of the All tab, the two tabs that
 * list likes. The feed is read, not re-derived, so the two can never disagree.
 *
 * A plan with the full reveal (Select) reveals every liker. Fails closed: without an Activity feed to
 * read on a capped plan nobody is revealed.
 */
internal suspend fun likeBackRevealsLiker(
    activityService: ActivityService?,
    policy: EntitlementPolicy,
    viewerUserId: UUID,
    likerUserId: UUID,
): Boolean {
    if (policy.fullActivityReveal) return true
    val activity = activityService ?: return false
    val liker = likerUserId.toString()
    return LIKE_BACK_REVEAL_TABS.any { tab ->
        activity
            .listActivity(viewerUserId, limit = ACTIVITY_MAX_LIMIT, tabText = tab.value)
            .items
            // The feed already stops at the reveal limit on this plan; take() keeps that true even for an
            // Activity service wired without plans.
            .take(policy.activityRevealLimit)
            .any { row -> row.type in LIKE_EVENT_TYPES && (row.actorUserId == liker || row.pairUserId == liker) }
    }
}

private val LIKE_BACK_REVEAL_TABS = listOf(ActivityFeedTab.FLIRTS, ActivityFeedTab.ALL)

private val LIKE_EVENT_TYPES = setOf("swipe_like", SwipeAction.PINEAPPLE_LIKE)
