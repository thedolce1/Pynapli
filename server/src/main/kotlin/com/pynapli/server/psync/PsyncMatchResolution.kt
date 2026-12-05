package com.pynapli.server.psync

import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.swipe.SWIPE_PAIR_LOCK_NAMESPACE
import com.pynapli.server.swipe.SwipeLikeCap
import com.pynapli.server.swipe.SwipeMutualMatchSql
import com.pynapli.server.swipe.consumeSwipeLike
import com.pynapli.server.swipe.isPairUnmatched
import com.pynapli.server.swipe.membersInGoodStandingAmong
import com.pynapli.shared.network.dto.SwipeAction
import java.sql.Connection
import java.time.Instant
import java.util.UUID

/*
 * Match-resolution JDBC operations for JdbcPsyncSessionRepository, extracted to keep the
 * repository class focused on the PsyncSessionRepository interface methods. These `Connection`
 * extensions turn a completed deck into together/solo/no-match outcomes and persist them; they hold
 * no reference to the repository's `json` instance or status constants. Behavior matches the
 * original private members verbatim.
 */

/**
 * Resolve every deck target into a together / solo / no-match outcome and persist it.
 * Together: both partners liked + target is together-open + target reciprocated (liked >=1
 * partner). Otherwise each partner who liked a target that liked them back gets a solo
 * passthrough match.
 *
 * P-1 eligibility: a target that no longer holds for the couple (psyncInvalidTargets: Swipe's eligibility
 * rule, blocks either way, hides or reports by either partner; read after the pair locks are taken) is skipped
 * entirely, nothing delivered and no match. A participant no longer in good standing (banned, suspended,
 * deleted, quarantined or terminated: membersInGoodStandingAmong, read before the locks, as the session
 * row lock already serialises completion) has no likes delivered and makes no match; their partner's likes are then lone likes, exactly as if the gated partner had passed.
 * A skipped Pineapple Like has no `swipe_actions` row, so the refund sweep returns it.
 *
 * S2-6a review: [likeCaps] holds each participant's like cap (Free; absent when unlimited). A plain like
 * a partner sent ALONE is delivered as an ordinary like from that person, so it counts against their own
 * cap here, at resolution; with none left it is not delivered at all (nothing recorded, no Likes You row,
 * no push, no match from it). Likes the couple sent together are never counted.
 */
internal fun Connection.resolveMatches(
    session: PsyncSession,
    matchIdFactory: () -> UUID,
    now: Instant = Instant.now(),
    likeCaps: Map<UUID, SwipeLikeCap> = emptyMap(),
): PsyncResolution {
    val initiator = session.initiatorUserId
    val partner =
        session.participants.firstOrNull { it.userId != initiator }?.userId
            // a session always has two participants; nothing to resolve otherwise
            ?: return PsyncResolution(emptyList(), emptyList())
    val targets = deckTargetIds(session.id)
    // P-1 / M7: a participant who is no longer in good standing has no likes to deliver.
    val inGoodStanding = membersInGoodStandingAmong(listOf(initiator, partner))
    val likedByInitiator = if (initiator in inGoodStanding) likedTargetsByActor(session.id, initiator) else emptyMap()
    val likedByPartner = if (partner in inGoodStanding) likedTargetsByActor(session.id, partner) else emptyMap()
    // The target may be liking a partner from Swipe right now. Take the same per-pair lock Swipe
    // takes before any check or insert below, or each side could miss the other's like. All of
    // them up front and in sorted order, so two overlapping resolves can't deadlock.
    lockPairsForTransaction(
        SWIPE_PAIR_LOCK_NAMESPACE,
        likedByInitiator.keys.map { initiator to it } + likedByPartner.keys.map { partner to it },
    )
    // P-1: read after the pair locks are taken, so anything committed before this point is seen. Blocks,
    // hides, reports and eligibility changes don't take the pair lock, so one committing during the rest
    // of this resolution can still miss it: the same race solo Swipe has between its check and its insert.
    val invalidTargets = psyncInvalidTargets(listOf(initiator, partner), targets)
    val delivered = mutableListOf<PsyncDeliveredLike>()

    val matches =
        buildList {
            for (target in targets) {
                if (likedByInitiator[target] == null && likedByPartner[target] == null) continue
                // Blocks, hides, reports and ineligibility override all match state; such a like is never
                // delivered (P-1). blockedBetween is the original block check, kept as a backstop.
                if (target in invalidTargets) continue
                if (blockedBetween(target, initiator) || blockedBetween(target, partner)) continue

                // Unmatch (S2-1): a pair that unmatched never matches again, and (P-1) a like from a partner
                // the target unmatched (or who unmatched the target) mid-session is treated as never sent: it
                // is not delivered, makes no match and, as a Pineapple Like, is refunded by the sweep. Only
                // that pair is affected; the other partner's like resolves on its own, as a lone like.
                val unmatchedA = isPairUnmatched(initiator, target)
                val unmatchedB = isPairUnmatched(partner, target)
                val aLikeSent = likedByInitiator[target]?.takeUnless { unmatchedA }
                val bLikeSent = likedByPartner[target]?.takeUnless { unmatchedB }
                if (aLikeSent == null && bLikeSent == null) continue
                val tLikesA = targetLikesPartner(target, initiator) && !unmatchedA
                val tLikesB = targetLikesPartner(target, partner) && !unmatchedB

                // S2-4a "Who can like me" (always, every plan): a partner's like counts only if the target
                // takes likes from that partner's own kind (a linked partner is a couple: the two swipe
                // together, so Psync has no partner gate), or the target already likes that partner. The
                // latter is a match path, not an exemption to probe with: the like becomes a match (or
                // part of a together match), which tells the couple nothing a match does not. The deck
                // never deals a target who refuses couples; this catches a setting changed mid-session. A refused like is never delivered and
                // never makes a match, together or solo, exactly as if it had not been sent. Like a block, a
                // refused Pineapple Like is refunded by the sweep (no `swipe_actions` row is written for it).
                // When BOTH partners liked, the delivered likes name each other, so reading them as a couple
                // reveals nothing. A LONE partner's like arrives as an ordinary like from that individual, so it
                // gets solo Swipe's rule: a couple only if their partner is shown to the target. Otherwise a
                // couples-only target could infer a partner hidden from them.
                val together = aLikeSent != null && bLikeSent != null
                var aLike = aLikeSent?.takeIf { tLikesA || targetAdmitsLikeFrom(target, initiator, together) }
                var bLike = bLikeSent?.takeIf { tLikesB || targetAdmitsLikeFrom(target, partner, together) }
                // S2-6a review: a lone partner's plain like is delivered (and counted) here, first, so a used-up
                // cap drops it before it can make a match. Null: not delivered.
                var aDelivered: Boolean? = null
                var bDelivered: Boolean? = null
                if (!together && aLike != null) {
                    aDelivered = deliverLonePsyncLike(session, initiator, target, aLike, likeCaps[initiator], now)
                    if (aDelivered == null) aLike = null
                }
                if (!together && bLike != null) {
                    bDelivered = deliverLonePsyncLike(session, partner, target, bLike, likeCaps[partner], now)
                    if (bDelivered == null) bLike = null
                }
                val aLiked = aLike != null
                val bLiked = bLike != null
                if (!aLiked && !bLiked) continue

                // Deliver each partner's like as a normal swipe like so the target can see it and
                // like back later. A like the target has not answered yet goes to their Likes You.
                if (aLike != null && aDelivered == null) {
                    aDelivered = deliverPsyncLike(session.id, session.travelLocationId, initiator, target, aLike)
                }
                if (bLike != null && bDelivered == null) {
                    bDelivered = deliverPsyncLike(session.id, session.travelLocationId, partner, target, bLike)
                }
                if (aLike != null && aDelivered == true && !tLikesA) {
                    delivered += PsyncDeliveredLike(initiator, target, aLike.action)
                }
                if (bLike != null && bDelivered == true && !tLikesB) {
                    delivered += PsyncDeliveredLike(partner, target, bLike.action)
                }

                if (aLiked && bLiked && !unmatchedA && !unmatchedB && togetherEnabled(target) && (tLikesA || tLikesB)) {
                    val matchA = upsertMatch(initiator, target, matchIdFactory)
                    val matchB = upsertMatch(partner, target, matchIdFactory)
                    insertSessionMatch(session.id, target, kind = "together", ownerUserId = null, matchId = matchB)
                    add(PsyncResolvedMatch(initiator, target, matchA, "together"))
                    add(PsyncResolvedMatch(partner, target, matchB, "together"))
                    continue
                }
                // Solo passthrough(s): each liking partner the target liked back.
                if (aLiked && tLikesA) {
                    val matchId = upsertMatch(initiator, target, matchIdFactory)
                    insertSessionMatch(session.id, target, kind = "solo", ownerUserId = initiator, matchId = matchId)
                    add(PsyncResolvedMatch(initiator, target, matchId, "solo"))
                }
                if (bLiked && tLikesB) {
                    val matchId = upsertMatch(partner, target, matchIdFactory)
                    insertSessionMatch(session.id, target, kind = "solo", ownerUserId = partner, matchId = matchId)
                    add(PsyncResolvedMatch(partner, target, matchId, "solo"))
                }
            }
        }
    // A like that resolved into a match (a together match can include a partner the target never
    // liked individually) is not also announced as a pending like.
    val matchedPairs = matches.map { it.partnerUserId to it.targetUserId }.toSet()
    return PsyncResolution(matches, delivered.filterNot { (it.actorUserId to it.targetUserId) in matchedPairs })
}

/**
 * S2-4a "Who can like me" for a Psync like: [targetUserId] takes likes from [actorUserId]'s own kinds
 * (SwipeMutualMatchSql.likesFromAdmitsOwnKindsSql: `couple` while linked). No live-like exemption here;
 * [resolveMatches] keeps the "target already likes this partner" match path itself.
 */
internal fun Connection.targetAdmitsLikeFrom(
    targetUserId: UUID,
    actorUserId: UUID,
    together: Boolean,
): Boolean {
    val admits =
        if (together) {
            SwipeMutualMatchSql.likesFromAdmitsOwnKindsSql(settings = "ds", actorId = "me.id")
        } else {
            // Solo Swipe's rule (reversed partner gate); its one placeholder, the gate's id array, is bound
            // empty by design (contact blocks are never read for this gate).
            SwipeMutualMatchSql.likesFromAdmitsSql(settings = "ds", targetId = "ds.user_id", actorId = "me.id")
        }
    return prepareStatement(
        """
        WITH me AS (SELECT ?::uuid AS id, ?::uuid AS target_id)
        -- No settings row means the defaults: likes from anyone.
        SELECT NOT EXISTS (
            SELECT 1
            FROM me
            JOIN discovery_settings ds ON ds.user_id = me.target_id
            WHERE NOT $admits
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, actorUserId)
        statement.setObject(2, targetUserId)
        if (!together) statement.setArray(3, createArrayOf("uuid", emptyArray<UUID>()))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }
}

/**
 * Write a partner's Psync like into `swipe_actions`, tagged with the session it came from. Returns
 * false when the partner already has a live decision on this target from the ordinary Swipe deck;
 * that earlier decision stands and nothing new is delivered.
 */
internal fun Connection.deliverPsyncLike(
    sessionId: UUID,
    // The travel destination the session was dealt at, so the like follows the same 24-hour
    // after-leaving rule as a like sent from Travel mode in Swipe.
    travelLocationId: UUID?,
    actorUserId: UUID,
    targetUserId: UUID,
    like: PsyncLike,
): Boolean =
    prepareStatement(
        """
        INSERT INTO swipe_actions (
            id, actor_user_id, target_user_id, action, psync_session_id, consumed_inventory_id, travel_location_id
        )
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, actorUserId)
        statement.setObject(3, targetUserId)
        statement.setString(4, like.action)
        statement.setObject(5, sessionId)
        // Carried over so a later Swipe rewind of this Pineapple Like refunds the row that paid.
        statement.setObject(6, like.consumedInventoryId)
        statement.setObject(7, travelLocationId)
        statement.executeUpdate() > 0
    }

/**
 * S2-6a review: deliver a like one partner sent alone. A plain like with [cap] (the actor's Free cap)
 * counts against it when it lands: under a savepoint, so with no like left the insert is undone and the
 * answer is null (not delivered). True: delivered (and counted); false: the actor's earlier live
 * decision on the target stands, nothing new was written or counted. A Pineapple Like is never counted.
 */
internal fun Connection.deliverLonePsyncLike(
    session: PsyncSession,
    actorUserId: UUID,
    targetUserId: UUID,
    like: PsyncLike,
    cap: SwipeLikeCap?,
    now: Instant,
): Boolean? {
    if (cap == null || like.action != SwipeAction.LIKE) {
        return deliverPsyncLike(session.id, session.travelLocationId, actorUserId, targetUserId, like)
    }
    val savepoint = setSavepoint()
    if (!deliverPsyncLike(session.id, session.travelLocationId, actorUserId, targetUserId, like)) {
        releaseSavepoint(savepoint)
        return false
    }
    if (!consumeSwipeLike(actorUserId, cap, now)) {
        rollback(savepoint)
        return null
    }
    releaseSavepoint(savepoint)
    return true
}

/** A partner's like on a deck target: `like` or `pineapple_like`, plus the inventory row it spent. */
internal data class PsyncLike(
    val action: String,
    val consumedInventoryId: UUID?,
)

internal fun Connection.participantIdsForSessions(sessionIds: List<UUID>): Map<UUID, List<UUID>> =
    prepareStatement(
        "SELECT session_id, user_id FROM psync_session_participants WHERE session_id = ANY(?)",
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", sessionIds.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildMap<UUID, MutableList<UUID>> {
                while (rs.next()) {
                    val sessionId = rs.getObject("session_id", UUID::class.java)
                    val userId = rs.getObject("user_id", UUID::class.java)
                    getOrPut(sessionId) { mutableListOf() }.add(userId)
                }
            }
        }
    }

internal fun Connection.deckTargetIds(sessionId: UUID): List<UUID> =
    prepareStatement(
        "SELECT target_user_id FROM psync_session_cards WHERE session_id = ? ORDER BY position ASC",
    ).use { statement ->
        statement.setObject(1, sessionId)
        statement.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getObject("target_user_id", UUID::class.java)) }
        }
    }

internal fun Connection.likedTargetsByActor(
    sessionId: UUID,
    actorUserId: UUID,
): Map<UUID, PsyncLike> =
    prepareStatement(
        """
        SELECT target_user_id, action, consumed_inventory_id
        FROM psync_session_actions
        WHERE session_id = ? AND actor_user_id = ? AND action IN ('like', 'pineapple_like')
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, sessionId)
        statement.setObject(2, actorUserId)
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    put(
                        rs.getObject("target_user_id", UUID::class.java),
                        PsyncLike(rs.getString("action"), rs.getObject("consumed_inventory_id", UUID::class.java)),
                    )
                }
            }
        }
    }

internal fun Connection.togetherEnabled(userId: UUID): Boolean =
    prepareStatement(
        "SELECT COALESCE(together_enabled, false) FROM discovery_settings WHERE user_id = ?",
    ).use { statement ->
        statement.setObject(1, userId)
        statement.executeQuery().use { rs -> if (!rs.next()) false else rs.getBoolean(1) }
    }

internal fun Connection.targetLikesPartner(
    targetUserId: UUID,
    partnerUserId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM swipe_actions
            WHERE actor_user_id = ? AND target_user_id = ?
              -- Same definition of a live like as the Swipe match query (JdbcSwipeActionSql):
              -- a Pineapple Like counts, a rewound like does not.
              AND action IN ('like', 'pineapple_like')
              AND rewound_at IS NULL
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, targetUserId)
        statement.setObject(2, partnerUserId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

internal fun Connection.blockedBetween(
    userA: UUID,
    userB: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM user_blocks
            WHERE (blocker_user_id = ? AND blocked_user_id = ?)
               OR (blocker_user_id = ? AND blocked_user_id = ?)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userA)
        statement.setObject(2, userB)
        statement.setObject(3, userB)
        statement.setObject(4, userA)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }

internal fun Connection.upsertMatch(
    actorUserId: UUID,
    targetUserId: UUID,
    matchIdFactory: () -> UUID,
): UUID {
    val (userA, userB) =
        if (actorUserId.toString() < targetUserId.toString()) {
            actorUserId to targetUserId
        } else {
            targetUserId to actorUserId
        }
    return prepareStatement(
        """
        INSERT INTO matches (id, user_a, user_b)
        VALUES (?, ?, ?)
        ON CONFLICT (user_a, user_b) DO UPDATE SET user_a = EXCLUDED.user_a
        RETURNING id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, matchIdFactory())
        statement.setObject(2, userA)
        statement.setObject(3, userB)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getObject("id", UUID::class.java)
        }
    }
}

internal fun Connection.insertSessionMatch(
    sessionId: UUID,
    targetUserId: UUID,
    kind: String,
    ownerUserId: UUID?,
    matchId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, sessionId)
        statement.setObject(3, targetUserId)
        statement.setString(4, kind)
        statement.setObject(5, ownerUserId)
        statement.setObject(6, matchId)
        statement.executeUpdate()
    }
}
