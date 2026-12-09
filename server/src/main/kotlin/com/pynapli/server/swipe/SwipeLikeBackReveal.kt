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
 * as the partner) is among the revealed rows of the Flirts tab. The feed is read, not re-derived, so the two
 * can never disagree. AC-2: that includes the window rule: a like the viewer themself removed (dismissed,
 * unmatched, a liker they blocked or hid) keeps its reveal slot and is not listed, so no action of theirs ever
 * makes the next liker answerable. (All's like rows are a subset of Flirts' reveal, so All is not read.)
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
    val revealed = likeBackRevealedLikerIds(activityService, policy, viewerUserId) ?: return true
    return likerUserId in revealed
}

/**
 * P-3b review (R6 timing): every liker [viewerUserId]'s Likes You reveals, by the rule of
 * [likeBackRevealsLiker], or null when the plan reveals everyone (Select). On a capped plan the tab is
 * always read whole (no early exit), so the work done never depends on who liked the viewer.
 */
internal suspend fun likeBackRevealedLikerIds(
    activityService: ActivityService?,
    policy: EntitlementPolicy,
    viewerUserId: UUID,
): Set<UUID>? {
    if (policy.fullActivityReveal) return null
    val activity = activityService ?: return emptySet()
    val revealed = mutableSetOf<UUID>()
    for (tab in LIKE_BACK_REVEAL_TABS) {
        activity
            .listActivity(viewerUserId, limit = ACTIVITY_MAX_LIMIT, tabText = tab.value)
            .items
            // The feed already stops at the reveal limit on this plan; take() keeps that true even for an
            // Activity service wired without plans.
            .take(policy.activityRevealLimit)
            .filter { row -> row.type in LIKE_EVENT_TYPES }
            .forEach { row ->
                row.actorUserId.toUuidOrNull()?.let(revealed::add)
                row.pairUserId?.toUuidOrNull()?.let(revealed::add)
            }
    }
    return revealed
}

private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()

private val LIKE_BACK_REVEAL_TABS = listOf(ActivityFeedTab.FLIRTS)

private val LIKE_EVENT_TYPES = setOf("swipe_like", SwipeAction.PINEAPPLE_LIKE)
