package com.pynapli.server.swipe

import com.pynapli.server.subscriptions.EntitlementPolicy
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * S2-6a, the Free like cap (founder 2026-12-04): [limit] Swipe likes per [window], counted from the
 * first like of the window, which resets [window] after it. Counted, when it lands: a plain Swipe like
 * (one that matches too), a like-back from Likes You (likeBackTransaction, S2-6a review) and a Psync
 * like a partner sent alone, which is delivered as an ordinary like from that person (resolveMatches,
 * at the session's resolution; at 0 it is not delivered). Never counted: passes, Pineapple Likes (their
 * own inventory), likes the server refuses, and the likes a Psync couple sends together. Rewind refunds
 * nothing.
 */
data class SwipeLikeCap(
    val limit: Int,
    val window: Duration,
)

/** What is left of the viewer's like window. [resetsAt] is null when no window is running (a full allowance). */
data class SwipeLikeAllowance(
    val remaining: Int,
    val resetsAt: Instant?,
)

/** The viewer's plan caps likes (Free); null when likes are unlimited (Social, Select). */
internal fun EntitlementPolicy.swipeLikeCap(): SwipeLikeCap? = swipeLikeLimit?.let { SwipeLikeCap(it, EntitlementPolicy.SWIPE_LIKE_WINDOW) }

/** The Free cap is used up. The error body carries `likesResetAt` (ISO instant) in its details. */
internal const val OUT_OF_LIKES = "OUT_OF_LIKES"

internal const val LIKES_RESET_AT_DETAIL = "likesResetAt"

internal fun outOfLikes(resetsAt: Instant?): SwipeException =
    SwipeException(
        code = OUT_OF_LIKES,
        details = resetsAt?.let { mapOf(LIKES_RESET_AT_DETAIL to it.toString()) }.orEmpty(),
    )

/**
 * Counts one like against [cap], inside the caller's transaction. A conditional upsert on the actor's
 * own row: the row lock serializes two likes racing at 49 (the second re-reads the row the first wrote,
 * finds 50 and fails), an expired window restarts at [now] with this like as its first, and a rollback
 * of the like undoes the count. False when the cap is used up; nothing was written then.
 */
internal fun Connection.consumeSwipeLike(
    actorUserId: UUID,
    cap: SwipeLikeCap,
    now: Instant,
): Boolean {
    val expiredBefore = Timestamp.from(now.minus(cap.window))
    return prepareStatement(
        """
        INSERT INTO swipe_like_windows AS w (user_id, window_started_at, used)
        VALUES (?, ?, 1)
        ON CONFLICT (user_id) DO UPDATE SET
            window_started_at =
                CASE WHEN w.window_started_at <= ? THEN EXCLUDED.window_started_at ELSE w.window_started_at END,
            used = CASE WHEN w.window_started_at <= ? THEN 1 ELSE w.used + 1 END
        WHERE w.window_started_at <= ? OR w.used < ?
        RETURNING used
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setTimestamp(2, Timestamp.from(now))
        statement.setTimestamp(3, expiredBefore)
        statement.setTimestamp(4, expiredBefore)
        statement.setTimestamp(5, expiredBefore)
        statement.setInt(6, cap.limit)
        statement.executeQuery().use { rs -> rs.next() }
    }
}

/** The actor's allowance at [now] (read-only; the consume above stays the authority for races). */
internal fun Connection.findSwipeLikeAllowance(
    actorUserId: UUID,
    cap: SwipeLikeCap,
    now: Instant,
): SwipeLikeAllowance =
    prepareStatement("SELECT window_started_at, used FROM swipe_like_windows WHERE user_id = ?").use { statement ->
        statement.setObject(1, actorUserId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) return@use SwipeLikeAllowance(remaining = cap.limit, resetsAt = null)
            val startedAt = rs.getTimestamp("window_started_at").toInstant()
            val resetsAt = startedAt.plus(cap.window)
            if (!resetsAt.isAfter(now)) {
                SwipeLikeAllowance(remaining = cap.limit, resetsAt = null)
            } else {
                SwipeLikeAllowance(remaining = (cap.limit - rs.getInt("used")).coerceAtLeast(0), resetsAt = resetsAt)
            }
        }
    }
