package com.pynapli.server.swipe

import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceVisibility
import java.util.UUID

/**
 * Who of [userIds] shows online on a dealt Swipe or Psync card (owners and partner minis). With
 * [visibility] (the Swipe surface's presence gate, S2-7) only members the Swipe deck could show: so a
 * partner mini never shows the dot of a partner who is hidden while travelling or off Swipe, and a
 * card's dot at deal time follows the same rule as the live presence stream. Fails closed: any error
 * shows nobody online. Null [visibility] (tests) keeps the plain Redis answer.
 */
internal suspend fun onlineSwipeUserIdsFor(
    presenceService: PresenceService?,
    userIds: Collection<UUID>,
    visibility: PresenceVisibility? = null,
): Set<UUID> {
    val service = presenceService ?: return emptySet()
    if (userIds.isEmpty()) return emptySet()
    return runCatching {
        val online = service.onlineUserIds(userIds)
        if (visibility == null || online.isEmpty()) online else online intersect visibility.broadcastableAmong(online)
    }.getOrDefault(emptySet())
}

internal fun IssuedSwipeDeckSession.toSwipeDeckSessionRecord(
    viewerUserId: UUID,
    scopeHash: String,
    radiusMeters: Int,
    pageLimit: Int,
    filterPayload: String,
): SwipeDeckSessionRecord =
    SwipeDeckSessionRecord(
        sessionId = sessionId,
        deckSessionToken = deckSessionId,
        deckSessionTokenHash = deckSessionTokenHash,
        viewerUserId = viewerUserId,
        scopeHash = scopeHash,
        radiusMeters = radiusMeters,
        pageLimit = pageLimit,
        filterPayload = filterPayload,
        generatedAt = generatedAt,
        expiresAt = expiresAt,
    )

internal fun SwipeDeckSessionRecord.toIssuedSwipeDeckSession(): IssuedSwipeDeckSession =
    IssuedSwipeDeckSession(
        sessionId = sessionId,
        deckSessionId = deckSessionToken,
        deckSessionTokenHash = deckSessionTokenHash,
        generatedAt = generatedAt,
        expiresAt = expiresAt,
    )
