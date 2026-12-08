package com.pynapli.server.swipe

import java.sql.Connection
import java.util.UUID

/**
 * Pass recycling (S2-3, founder decision 2026-12-01: "a pass expires after 30 days"). A live solo pass
 * older than [RECYCLE_AFTER] no longer excludes its target from the actor's Swipe deck: they can be
 * dealt again, ranked like anyone else. Everything else a live decision does is unchanged:
 *
 *  - likes and Pineapple Likes never expire (they are pending interest);
 *  - a Psync-delivered decision never expires;
 *  - a pair with an unmatch (S2-1), a block either way or a safety report either way never recycles;
 *  - the clock is the live pass row's own `created_at`, so a pass that was rewound and made again
 *    starts its 30 days afresh (a rewind-and-re-pass loop never recycles early);
 *  - rewind is untouched: it only ever reaches a decision under 24 hours old.
 *
 * Psync deals keep excluding every live decision of either partner (PsyncDeckCoordinator,
 * alreadySettledTargets): recycling
 * is a solo-deck rule, so a Psync like is never delivered on top of an expired pass.
 *
 * One fragment, used by every place that asks "does a live decision still exclude this target": the
 * deck rank (JdbcSwipeDeckRankSql), the cached window's swiped check (listActiveSwipedTargetIds), the
 * action eligibility checks (JdbcSwipeActionEligibilitySql) and the write path, which retires the
 * expired row under the pair lock before inserting the new decision ([retireExpiredPass]) so the
 * live-decision unique index (V45) never drops the new swipe.
 *
 * No bind parameters. The predicate reads the row found by the (actor, target) live-decision index,
 * so it needs no index of its own; the report check uses `idx_safety_reports_reported_recent`.
 */
internal object SwipePassRecycling {
    const val RECYCLE_AFTER = "'30 days'"

    /**
     * True when the `swipe_actions` row aliased [row] is an expired pass: it no longer excludes its
     * target. [tag] prefixes the fragment's own subquery aliases.
     */
    fun expiredPass(
        row: String,
        tag: String = "rp",
    ): String =
        """
        (
            $row.action = 'pass'
            AND $row.psync_session_id IS NULL
            AND $row.created_at <= now() - interval $RECYCLE_AFTER
            AND NOT EXISTS (
                SELECT 1 FROM swipe_unmatches ${tag}_su
                WHERE ${tag}_su.user_a = LEAST($row.actor_user_id, $row.target_user_id)
                  AND ${tag}_su.user_b = GREATEST($row.actor_user_id, $row.target_user_id)
            )
            AND NOT EXISTS (
                SELECT 1 FROM user_blocks ${tag}_ub
                WHERE (${tag}_ub.blocker_user_id = $row.actor_user_id AND ${tag}_ub.blocked_user_id = $row.target_user_id)
                   OR (${tag}_ub.blocker_user_id = $row.target_user_id AND ${tag}_ub.blocked_user_id = $row.actor_user_id)
            )
            AND NOT EXISTS (
                SELECT 1 FROM safety_reports ${tag}_sr
                WHERE (${tag}_sr.reporter_user_id = $row.actor_user_id AND ${tag}_sr.reported_user_id = $row.target_user_id)
                   OR (${tag}_sr.reporter_user_id = $row.target_user_id AND ${tag}_sr.reported_user_id = $row.actor_user_id)
            )
        )
        """.trimIndent()

    /**
     * The row-only half of [expiredPass]: a solo pass at least [RECYCLE_AFTER] old (no probes). True
     * means "may recycle unless the pair never recycles" ([pairNeverRecycles]).
     */
    fun recyclableRow(row: String): String = "($row.action = 'pass' AND $row.psync_session_id IS NULL AND $row.created_at <= now() - interval $RECYCLE_AFTER)"

    /**
     * The probe half of [expiredPass]: an unmatch, a block either way or a report either way between
     * [actor] and [target] (SQL expressions). Split out so the deck can run the probes only on the
     * decisions that actually meet a candidate (S2-5 review), not on a heavy swiper's whole history.
     */
    fun pairNeverRecycles(
        actor: String,
        target: String,
        tag: String,
    ): String =
        """
        (
            EXISTS (
                SELECT 1 FROM swipe_unmatches ${tag}_su
                WHERE ${tag}_su.user_a = LEAST($actor, $target)
                  AND ${tag}_su.user_b = GREATEST($actor, $target)
            )
            OR EXISTS (
                SELECT 1 FROM user_blocks ${tag}_ub
                WHERE (${tag}_ub.blocker_user_id = $actor AND ${tag}_ub.blocked_user_id = $target)
                   OR (${tag}_ub.blocker_user_id = $target AND ${tag}_ub.blocked_user_id = $actor)
            )
            OR EXISTS (
                SELECT 1 FROM safety_reports ${tag}_sr
                WHERE (${tag}_sr.reporter_user_id = $actor AND ${tag}_sr.reported_user_id = $target)
                   OR (${tag}_sr.reporter_user_id = $target AND ${tag}_sr.reported_user_id = $actor)
            )
        )
        """.trimIndent()

    /** `AND NOT <expired pass>` for a live-decision lookup on [row]: the decision still excludes. */
    fun stillExcludes(
        row: String,
        tag: String = "rp",
    ): String = "AND NOT ${expiredPass(row, tag)}"
}

/**
 * Retires [actorUserId]'s expired pass on [targetUserId] (if any) so a new decision can be recorded:
 * the row is kept as history with `rewound_at` set and `retired_reason = 'pass_expired'` (V146), so the
 * data export says "expired after 30 days", not "rewound". Call under the pair lock, in the transaction that inserts the new decision.
 */
internal fun Connection.retireExpiredPass(
    actorUserId: UUID,
    targetUserId: UUID,
) {
    prepareStatement(
        """
        UPDATE swipe_actions sa SET rewound_at = now(), retired_reason = 'pass_expired'
        WHERE sa.actor_user_id = ?
          AND sa.target_user_id = ?
          AND sa.rewound_at IS NULL
          AND ${SwipePassRecycling.expiredPass("sa")}
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setObject(2, targetUserId)
        statement.executeUpdate()
    }
}
