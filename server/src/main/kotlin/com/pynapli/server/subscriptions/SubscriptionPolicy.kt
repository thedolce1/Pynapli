package com.pynapli.server.subscriptions

import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier

data class EntitlementPolicy(
    val tier: String,
    val activityRevealLimit: Int,
    // Saved filter presets (Grid and Swipe). Since founder decision 2 (2026-11-26) no live filter is
    // paid, so this gates presets only; the name is kept for the entitlement payload.
    val advancedFiltersAllowed: Boolean,
    val gridPageLimit: Int,
    val gridResultDepthLimit: Int,
    // PSYNC_SPEC Monetization: Free has a limited deck size; Social/Select get larger decks.
    val psyncMaxDeckSize: Int,
    // PSYNC_SPEC Monetization: "Limited Psync sessions" on Free, more on Social. How many sessions
    // the user may START as initiator in a rolling 24 hours; an invite that never starts is free.
    val psyncDailySessionLimit: Int = Int.MAX_VALUE,
    // Section 3 paywall on tap: for a client that accepts locked cards, the Grid keeps paging past
    // [gridResultDepthLimit] with locked cards (no identity) up to this depth. G3-D (endless scroll):
    // Int.MAX_VALUE on Free and Social, so the locked window never ends and paging stops only when the
    // ranked people run out, as on Select. Equal to [gridResultDepthLimit] means nothing is ever
    // locked. Never arithmetic on MAX_VALUE.
    val gridLockedPreviewDepth: Int = gridResultDepthLimit,
    // The plan that unlocks those locked cards; null when nothing is locked.
    val gridUnlockTier: String? = null,
    // S2-6a (founder 2026-12-04): Swipe likes per [SWIPE_LIKE_WINDOW], counted from the first like of
    // the window. Free 50; null on Social and Select (unlimited). Passes and Pineapple Likes never count.
    val swipeLikeLimit: Int? = null,
) {
    val fullActivityReveal: Boolean
        get() = activityRevealLimit == Int.MAX_VALUE

    /**
     * R12 (RT-2): the better of two partners' policies, for what a couple does together (Psync). The
     * higher tier's policy (on a tie, this one), with the Psync limits each the larger of the two. A
     * linked partner's subscription is already in both members' policies (2-for-1), but a promo or admin
     * grant is per person, so without this the couple's limits would depend on who started.
     */
    fun coupleBest(other: EntitlementPolicy): EntitlementPolicy {
        val base = if (tierRank(other.tier) > tierRank(tier)) other else this
        return base.copy(
            psyncMaxDeckSize = maxOf(psyncMaxDeckSize, other.psyncMaxDeckSize),
            psyncDailySessionLimit = maxOf(psyncDailySessionLimit, other.psyncDailySessionLimit),
        )
    }

    companion object {
        private fun tierRank(tier: String): Int =
            when (tier) {
                SubscriptionTier.SELECT -> 2
                SubscriptionTier.SOCIAL -> 1
                else -> 0
            }

        fun unrestricted(): EntitlementPolicy =
            EntitlementPolicy(
                tier = SubscriptionTier.SELECT,
                activityRevealLimit = Int.MAX_VALUE,
                advancedFiltersAllowed = true,
                gridPageLimit = 120,
                gridResultDepthLimit = Int.MAX_VALUE,
                psyncMaxDeckSize = PSYNC_MAX_DECK_SIZE,
            )

        // Grid result depth per tier (MONETIZATION_SPEC): Free 60, Social 600, Select unlimited. The
        // depth is where locking starts; past it an opted-in client keeps scrolling locked cards with
        // no end (G3-D, founder 2026-11-27: endless scroll on every plan).
        const val GRID_FREE_DEPTH = 60
        const val GRID_SOCIAL_DEPTH = 600
        const val GRID_LOCKED_PREVIEW_UNBOUNDED = Int.MAX_VALUE

        // PSYNC_SPEC deck-size caps per tier (overall hard cap is 50; see psync_sessions CHECK).
        const val PSYNC_MAX_DECK_SIZE = 50
        const val PSYNC_SOCIAL_DECK_SIZE = 25
        const val PSYNC_FREE_DECK_SIZE = 10

        // Started sessions per rolling 24h, per initiator. Select is unlimited.
        const val PSYNC_SOCIAL_DAILY_SESSIONS = 5
        const val PSYNC_FREE_DAILY_SESSIONS = 1

        // S2-6a: the Free like cap. The window starts at the first counted like and resets 12 hours
        // after it (not on a rolling count): the next like after that starts a new window.
        const val FREE_SWIPE_LIKE_LIMIT = 50
        val SWIPE_LIKE_WINDOW: java.time.Duration = java.time.Duration.ofHours(12)
    }
}

fun SubscriptionEntitlementDto.toPolicy(): EntitlementPolicy =
    when (tier) {
        SubscriptionTier.SELECT ->
            EntitlementPolicy(
                tier = tier,
                activityRevealLimit = Int.MAX_VALUE,
                advancedFiltersAllowed = true,
                gridPageLimit = 120,
                gridResultDepthLimit = Int.MAX_VALUE,
                psyncMaxDeckSize = EntitlementPolicy.PSYNC_MAX_DECK_SIZE,
            )
        SubscriptionTier.SOCIAL ->
            EntitlementPolicy(
                tier = tier,
                activityRevealLimit = 10,
                advancedFiltersAllowed = true,
                gridPageLimit = 90,
                gridResultDepthLimit = EntitlementPolicy.GRID_SOCIAL_DEPTH,
                psyncMaxDeckSize = EntitlementPolicy.PSYNC_SOCIAL_DECK_SIZE,
                psyncDailySessionLimit = EntitlementPolicy.PSYNC_SOCIAL_DAILY_SESSIONS,
                gridLockedPreviewDepth = EntitlementPolicy.GRID_LOCKED_PREVIEW_UNBOUNDED,
                gridUnlockTier = SubscriptionTier.SELECT,
            )
        else ->
            EntitlementPolicy(
                tier = SubscriptionTier.FREE,
                activityRevealLimit = 1,
                advancedFiltersAllowed = false,
                gridPageLimit = 60,
                gridResultDepthLimit = EntitlementPolicy.GRID_FREE_DEPTH,
                psyncMaxDeckSize = EntitlementPolicy.PSYNC_FREE_DECK_SIZE,
                psyncDailySessionLimit = EntitlementPolicy.PSYNC_FREE_DAILY_SESSIONS,
                gridLockedPreviewDepth = EntitlementPolicy.GRID_LOCKED_PREVIEW_UNBOUNDED,
                gridUnlockTier = SubscriptionTier.SOCIAL,
                swipeLikeLimit = EntitlementPolicy.FREE_SWIPE_LIKE_LIMIT,
            )
    }
