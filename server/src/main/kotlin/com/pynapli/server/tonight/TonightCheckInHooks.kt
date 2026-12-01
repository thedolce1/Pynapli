package com.pynapli.server.tonight

import com.pynapli.shared.network.dto.TonightCheckInDto
import java.util.UUID

/**
 * What the Tonight session service needs from venue check-in (T4b) without depending on it: the
 * check-in shown on a participant's own session, and dropping it on quick exit. (Every session end
 * path also drops it in the database, in the same transaction: V141's trigger.)
 */
interface TonightCheckInHooks {
    /** The check-in on [sessionId] as [viewerUserId] (one of its participants) sees it, or null. */
    suspend fun checkInFor(
        sessionId: UUID,
        viewerUserId: UUID,
    ): TonightCheckInDto?

    /** Deletes any check-in on a session [userId] takes part in. Idempotent; never limited. */
    suspend fun checkOutAll(userId: UUID)
}
