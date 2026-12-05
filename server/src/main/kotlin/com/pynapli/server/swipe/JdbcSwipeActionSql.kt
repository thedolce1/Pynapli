package com.pynapli.server.swipe

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairForTransaction
import com.pynapli.server.subscriptions.IncludedAllowance
import com.pynapli.server.subscriptions.consumePremiumInventoryRecordReturningId
import com.pynapli.server.subscriptions.reconcileIncludedAllowances
import com.pynapli.shared.network.dto.SwipeAction
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

internal fun Connection.recordSwipeActionTransaction(
    actionId: UUID,
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
    noteText: String?,
    consumedInventoryId: UUID?,
    travelLocationId: UUID?,
    matchIdFactory: () -> UUID,
    spendInventory: SwipeInventorySpend? = null,
    includedAllowance: IncludedAllowance? = null,
    now: Instant = Instant.now(),
    // Reach (DestinationReachPolicy, DestinationReachDecision.ALLOWED_IF_MATCH): the like was allowed
    // toward someone beyond the actor's reach only because the target's like on them is live, so it
    // must match here, under the pair lock. If it no longer does (rewound, travel tail lapsed, an
    // unmatch since the check), nothing is recorded or spent and the result says so.
    requireMatch: Boolean = false,
    // S2-6a: the actor's like cap (Free). Counted only for a plain like that lands here (consumeSwipeLike).
    likeCap: SwipeLikeCap? = null,
    afterInsert: Connection.() -> Unit = {},
): SwipeActionResult {
    inTransaction {
        // A likes B and B likes A at the same moment: each insert-then-check would miss the other's
        // uncommitted like and neither would make the match. Both directions take this one lock.
        lockPairForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, actorUserId, targetUserId)
        var inventoryId = consumedInventoryId
        if (spendInventory != null) {
            // A replay of an action that already went through spends nothing. This must come
            // before the spend: a retry that spent first could find nothing left and report an
            // inventory error for an action that succeeded.
            findSwipeActionById(actionId, actorUserId)?.let { existing ->
                rollback()
                return SwipeActionResult(recorded = existing.rewoundAt == null, match = existing.match, newlyRecorded = false, sideEffects = emptyList())
            }
            // The plan's included units for this period (granted once per period, or withheld when
            // the tier no longer includes them), so the spend below takes them before purchased ones.
            // One upsert on the actor's own row; the rollbacks below undo it with the swipe.
            includedAllowance?.let { reconcileIncludedAllowances(actorUserId, listOf(it), now) }
            val spentId =
                consumePremiumInventoryRecordReturningId(actorUserId, spendInventory.inventoryType, now)
                    ?: run {
                        rollback()
                        return SwipeActionResult(recorded = false, match = null, newlyRecorded = false, inventoryUnavailable = true, sideEffects = emptyList())
                    }
            if (spendInventory.storesInventoryId) inventoryId = spentId
        }
        // Pass recycling (S2-3): a pass over 30 days old no longer excludes the target, so a new
        // decision on them replaces it. Retired here, under the pair lock, or the live-decision unique
        // index would turn the new swipe into a silent conflict below.
        retireExpiredPass(actorUserId, targetUserId)
        // On a conflict the rollback also undoes the spend above, so a swipe that did not land
        // costs nothing.
        if (!insertSwipeAction(actionId, actorUserId, targetUserId, action, noteText, inventoryId, travelLocationId)) {
            val existing = findSwipeActionById(actionId, actorUserId)
            rollback()
            return SwipeActionResult(
                recorded = existing != null,
                match = existing?.match,
                newlyRecorded = false,
                // Whoever recorded it first owns its side effects (already in the outbox).
                sideEffects = emptyList(),
            )
        }

        // S2-6a: the like landed, so it counts against the cap (a replay or a conflict returned above and
        // counts nothing). Before the match check on purpose: a far like allowed only if it matches gets
        // the same answer here whether or not it would have matched. Used up: the rollback undoes the
        // insert and the card mark never ran.
        if (likeCap != null && action == SwipeAction.LIKE && !consumeSwipeLike(actorUserId, likeCap, now)) {
            rollback()
            return SwipeActionResult(
                recorded = false,
                match = null,
                newlyRecorded = false,
                sideEffects = emptyList(),
                likeCapReached = true,
            )
        }
        val match = createMatchForMutualPositiveSwipe(actorUserId, targetUserId, action, matchIdFactory)
        if (requireMatch && match == null) {
            // Undoes the insert and any spend: a far like is never recorded without its match.
            rollback()
            return SwipeActionResult(recorded = false, match = null, newlyRecorded = false, sideEffects = emptyList(), requiredMatchMissing = true)
        }
        // Crash-safe side effects: what this like or match owes is written in this same
        // transaction, so it can't be lost between the commit and its delivery.
        val sideEffects = MatchSideEffectPlans.forSwipe(actorUserId, targetUserId, action, match)
        insertMatchSideEffects(sideEffects, now)
        afterInsert()

        commit()
        return SwipeActionResult(recorded = true, match = match, sideEffects = sideEffects)
    }
}

/**
 * Like back someone who liked the viewer, outside the Swipe deck (from Activity). Null when the
 * target has no live like toward the viewer (rewound, or a travel like past its 24h tail), so
 * there is nothing to like back. A pass the viewer made earlier is replaced: they changed their
 * mind. Both likes are now positive, so the match is made in the same transaction.
 *
 * S2-6a review: with [likeCap] (Free) a like-back that records a new like counts against the cap. It is
 * counted first, before the target's like is looked at, so a used-up cap answers the same whatever the
 * target did; when there is then nothing to like back, the rollback undoes the count. A repeat (the
 * viewer's like already stands) counts nothing.
 */
internal fun Connection.likeBackTransaction(
    actionId: UUID,
    viewerUserId: UUID,
    targetUserId: UUID,
    travelLocationId: UUID?,
    matchIdFactory: () -> UUID,
    now: Instant = Instant.now(),
    likeCap: SwipeLikeCap? = null,
): SwipeActionResult? {
    inTransaction {
        lockPairForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, viewerUserId, targetUserId)
        if (likeCap != null && !viewerHasStandingLike(viewerUserId, targetUserId) && !consumeSwipeLike(viewerUserId, likeCap, now)) {
            rollback()
            return SwipeActionResult(
                recorded = false,
                match = null,
                newlyRecorded = false,
                sideEffects = emptyList(),
                likeCapReached = true,
            )
        }
        // Same target rule as a Swipe like (audit #8): an inactive, deleted, hidden or quarantined /
        // terminated liker can't be liked back into a match (and a push). An unmatched pair never
        // matches again. Both answer as "nothing to like back".
        if (
            !targetHasActivePositiveSwipe(targetUserId, viewerUserId) ||
            !likeBackTargetEligible(targetUserId) ||
            isPairUnmatched(viewerUserId, targetUserId)
        ) {
            rollback()
            return null
        }
        prepareStatement(
            """
            UPDATE swipe_actions SET rewound_at = now(), retired_reason = 'replaced_by_like_back'
            WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL AND action = 'pass'
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, viewerUserId)
            statement.setObject(2, targetUserId)
            statement.executeUpdate()
        }
        val inserted = insertSwipeAction(actionId, viewerUserId, targetUserId, "like", null, null, travelLocationId)
        val match = upsertMatch(viewerUserId, targetUserId, matchIdFactory)
        // The like goes to Likes You only when it is new; the match is announced either way (a
        // repeat is harmless: every delivery step is idempotent).
        val sideEffects = MatchSideEffectPlans.forSwipe(viewerUserId, targetUserId, "like", match, likeNewlyRecorded = inserted)
        insertMatchSideEffects(sideEffects, now)
        commit()
        return SwipeActionResult(recorded = true, match = match, newlyRecorded = inserted, sideEffects = sideEffects)
    }
}

internal fun Connection.findSwipeActionById(
    actionId: UUID,
    actorUserId: UUID,
): SwipeActionRecord? =
    prepareStatement(
        """
        SELECT sa.id AS action_id,
               sa.actor_user_id,
               sa.target_user_id,
               sa.action,
               sa.note_text,
               sa.created_at AS action_created_at,
               sa.rewound_at,
               m.id AS match_id,
               m.user_a,
               m.user_b,
               m.created_at AS match_created_at
        FROM swipe_actions sa
        LEFT JOIN matches m
          ON (
              (m.user_a = sa.actor_user_id AND m.user_b = sa.target_user_id)
              OR (m.user_a = sa.target_user_id AND m.user_b = sa.actor_user_id)
          )
        WHERE sa.id = ?
          AND sa.actor_user_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actionId)
        statement.setObject(2, actorUserId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                val matchId = rs.getObject("match_id") as? UUID
                SwipeActionRecord(
                    actionId = rs.getObject("action_id", UUID::class.java),
                    actorUserId = rs.getObject("actor_user_id", UUID::class.java),
                    targetUserId = rs.getObject("target_user_id", UUID::class.java),
                    action = rs.getString("action"),
                    noteText = rs.getString("note_text"),
                    createdAt = rs.getTimestamp("action_created_at").toInstant(),
                    rewoundAt = rs.getTimestamp("rewound_at")?.toInstant(),
                    match =
                        matchId?.let {
                            MatchRecord(
                                matchId = it,
                                userA = rs.getObject("user_a", UUID::class.java),
                                userB = rs.getObject("user_b", UUID::class.java),
                                createdAt = rs.getTimestamp("match_created_at").toInstant(),
                            )
                        },
                )
            }
        }
    }

internal fun Connection.rewindSwipeActionTransaction(
    actionId: UUID,
    actorUserId: UUID,
    targetUserId: UUID,
    session: SwipeDeckSessionRecord,
    card: SwipeDeckSessionCardRecord,
    rewoundAt: Instant,
): Boolean {
    inTransaction {
        // Same lock as recording a swipe: the target's like can't make a match from a like that is
        // being rewound, and a rewind can't deadlock against a paid swipe on the same person (which
        // locks the inventory row before the action row, the reverse of the order below).
        lockPairForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, actorUserId, targetUserId)
        val rewoundAction =
            markSwipeActionRewound(actionId, actorUserId, targetUserId, rewoundAt)
                ?: run {
                    rollback()
                    return false
                }

        refundPremiumInventory(rewoundAction.consumedInventoryId, rewoundAt)
        insertDeckSession(session)
        insertDeckCards(listOf(card))
        commit()
        return true
    }
}

private fun Connection.insertSwipeAction(
    actionId: UUID,
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
    noteText: String?,
    consumedInventoryId: UUID?,
    travelLocationId: UUID?,
): Boolean =
    prepareStatement(
        """
        INSERT INTO swipe_actions (
            id, actor_user_id, target_user_id, action,
            note_text, consumed_inventory_id, travel_location_id
        )
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actionId)
        statement.setObject(2, actorUserId)
        statement.setObject(3, targetUserId)
        statement.setString(4, action)
        statement.setString(5, noteText)
        statement.setObject(6, consumedInventoryId)
        statement.setObject(7, travelLocationId)
        statement.executeUpdate() > 0
    }

private fun Connection.markSwipeActionRewound(
    actionId: UUID,
    actorUserId: UUID,
    targetUserId: UUID,
    rewoundAt: Instant,
): RewoundSwipeAction? =
    prepareStatement(
        """
        UPDATE swipe_actions sa
        SET rewound_at = ?
        WHERE sa.id = ?
          AND sa.actor_user_id = ?
          AND sa.target_user_id = ?
          AND sa.rewound_at IS NULL
          AND sa.action IN ('like', 'pass', 'pineapple_like')
          -- Rewind bound (S2-1): within 24 hours, never a like delivered from Psync, never an
          -- unmatched pair (the candidate query applies the same rule; this re-checks under the lock).
          AND sa.created_at > now() - INTERVAL '24 hours'
          AND sa.psync_session_id IS NULL
          -- Still the actor's most recent solo decision (rewound or not; Psync-delivered likes don't
          -- count), re-checked here so a swipe recorded since the candidate was read wins.
          AND NOT EXISTS (
              SELECT 1
              FROM swipe_actions newer
              WHERE newer.actor_user_id = sa.actor_user_id
                AND newer.psync_session_id IS NULL
                AND (newer.created_at, newer.id) > (sa.created_at, sa.id)
          )
          ${SwipeUnmatchSql.notUnmatchedClause("sa.actor_user_id", "sa.target_user_id")}
          AND NOT EXISTS (
              SELECT 1
              FROM matches m
              WHERE (m.user_a = sa.actor_user_id AND m.user_b = sa.target_user_id)
                 OR (m.user_a = sa.target_user_id AND m.user_b = sa.actor_user_id)
          )
          AND NOT EXISTS (
              SELECT 1
              FROM safety_reports sr
              WHERE sr.reporter_user_id = sa.actor_user_id
                AND sr.reported_user_id = sa.target_user_id
          )
        RETURNING sa.consumed_inventory_id
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(rewoundAt))
        statement.setObject(2, actionId)
        statement.setObject(3, actorUserId)
        statement.setObject(4, targetUserId)
        statement.executeQuery().use { rs ->
            if (rs.next()) {
                RewoundSwipeAction(
                    consumedInventoryId = rs.getObject("consumed_inventory_id", UUID::class.java),
                )
            } else {
                null
            }
        }
    }

private fun Connection.refundPremiumInventory(
    inventoryId: UUID?,
    rewoundAt: Instant,
) {
    if (inventoryId == null) return
    prepareStatement(
        """
        UPDATE premium_inventory
        SET quantity = quantity + 1,
            updated_at = ?
        WHERE id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setTimestamp(1, Timestamp.from(rewoundAt))
        statement.setObject(2, inventoryId)
        statement.executeUpdate()
    }
}

private data class RewoundSwipeAction(
    val consumedInventoryId: UUID?,
)

private fun Connection.createMatchForMutualPositiveSwipe(
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
    matchIdFactory: () -> UUID,
): MatchRecord? {
    if (action !in POSITIVE_SWIPE_ACTIONS) return null
    // An unmatched pair never matches again (their live likes stay, so this is only a backstop).
    return if (targetHasActivePositiveSwipe(targetUserId, actorUserId) && !isPairUnmatched(actorUserId, targetUserId)) {
        upsertMatch(actorUserId, targetUserId, matchIdFactory)
    } else {
        null
    }
}

private fun Connection.targetHasActivePositiveSwipe(
    actorUserId: UUID,
    targetUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT ${SwipeLiveLikeSql.liveLikeExists(likerExpr = "?", likedExpr = "?")}
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setObject(2, targetUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

/**
 * Like-back target rule: the person who liked the viewer is still an active, undeleted, visible member
 * outside the quarantine / terminate risk tiers (as for a Swipe like; location and deck visibility do
 * not apply, since the like is answered from Activity).
 */
/**
 * The viewer already has an unrewound like or Pineapple Like on the target, so a like-back records
 * nothing new (the insert below meets the live-decision index) and must count nothing.
 */
private fun Connection.viewerHasStandingLike(
    viewerUserId: UUID,
    targetUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM swipe_actions
            WHERE actor_user_id = ? AND target_user_id = ?
              AND rewound_at IS NULL AND action IN ('like', 'pineapple_like')
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, targetUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

private fun Connection.likeBackTargetEligible(targetUserId: UUID): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM users target
            JOIN profiles target_profile
              ON target_profile.user_id = target.id
            LEFT JOIN account_risk_states target_risk
              ON target_risk.user_id = target.id
            WHERE target.id = ?
              AND target.status = 'active'
              AND target.deleted_at IS NULL
              AND target_profile.visibility_status = 'visible'
              AND COALESCE(target_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, targetUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

private val POSITIVE_SWIPE_ACTIONS = setOf("like", "pineapple_like")

/**
 * The like that makes a match: [likerExpr]'s live like or Pineapple Like on [likedExpr] (two SQL
 * expressions naming user ids). Shared by the match check above and the reach rule's mutual-like
 * exception (DestinationReachPolicy), so a far like is only allowed by a like that really matches.
 */
internal object SwipeLiveLikeSql {
    /**
     * `EXISTS (...)`: not rewound, and within the 24h Like tail (SWIPE_IMPLEMENTATION_SPEC L353): a
     * like sent in Travel mode only counts for matching while the session is active or within 24h
     * after it ended. Likes without a travel_location_id always count.
     */
    fun liveLikeExists(
        likerExpr: String,
        likedExpr: String,
    ): String =
        """
        EXISTS (
            SELECT 1 FROM swipe_actions live_like
            LEFT JOIN travel_locations live_like_tl
              ON live_like_tl.id = live_like.travel_location_id
            WHERE live_like.actor_user_id = $likerExpr
              AND live_like.target_user_id = $likedExpr
              AND live_like.action IN ('like', 'pineapple_like')
              AND live_like.rewound_at IS NULL
              AND (
                  live_like.travel_location_id IS NULL
                  OR live_like_tl.active_until IS NULL
                  OR live_like_tl.active_until > now() - INTERVAL '24 hours'
              )
        )
        """.trimIndent()
}

/**
 * Advisory-lock namespace for a pair of users' swipe decisions on each other. Every transaction
 * that writes a like between two people and then checks for the like back (Swipe, like-back, Psync
 * resolve) takes it, so overlapping likes can't each miss the other.
 */
internal const val SWIPE_PAIR_LOCK_NAMESPACE = "swipe-pair"
