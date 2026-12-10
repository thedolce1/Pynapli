package com.pynapli.app.activity

import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.shared.network.dto.ActivityEventDto

/**
 * Maps an Activity event actor to a [GridProfileCardUi] so a tapped Views/Flirts FOMO tile can
 * open the same profile detail sheet the Grid uses. `id` is the actor user id, which the profile
 * detail loader resolves to the canonical server profile.
 */
internal fun ActivityEventDto.toActivityProfileCardUi(): GridProfileCardUi =
    GridProfileCardUi(
        id = actorUserId,
        displayName = actorDisplayName,
        thumbnailUrl = actorPhotoUrl,
        thumbnailCacheKey = actorPhotoCacheKey,
        // A21: the server's answer, through the Grid's presence gate (never computed here).
        online = actorOnline,
        distanceLabel = distanceLabel,
        distanceMeters = distanceMeters,
    )

/** The event a profile opened from this tile can answer with "Like back" (likes only), else null. */
internal fun ActivityEventDto.likeBackEventIdOrNull(): String? = eventId.takeIf { type == "swipe_like" || type == "pineapple_like" }

/**
 * A14 / AC-7 (A20): what tapping an Activity row or tile does, the one path every shell uses. Opens the actor's profile
 * through the server's gated fetch (one it won't show reads as an error in the sheet), offering "Like back" for a like
 * and "Remove from Activity" for this row either way.
 */
internal suspend fun ProfileDetailStateHolder.openFromActivity(event: ActivityEventDto) {
    open(
        event.toActivityProfileCardUi(),
        likeBackEventId = event.likeBackEventIdOrNull(),
        removableActivityEventId = event.eventId,
    )
}
