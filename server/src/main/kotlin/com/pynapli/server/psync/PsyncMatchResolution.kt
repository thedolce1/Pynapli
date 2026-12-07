package com.pynapli.server.psync

import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.swipe.SWIPE_PAIR_LOCK_NAMESPACE
import com.pynapli.server.swipe.SwipeLiveLikeSql
import com.pynapli.server.swipe.SwipeMutualMatchSql
import com.pynapli.server.swipe.membersInGoodStandingAmong
import com.pynapli.server.swipe.psyncPairShownTo
import java.sql.Connection
import java.util.UUID

/*
 * Match-resolution JDBC operations for JdbcPsyncSessionRepository, extracted to keep the
 * repository class focused on the PsyncSessionRepository interface methods. These `Connection`
 * extensions turn a completed deck into delivered likes and matches and persist them; they hold
 * no reference to the repository's `json` instance or status constants.
 */

/**
 * A match P-3 resolution makes outside a together match: the couple's shared like met a target who is
 * not together-open but already liked that partner. It is that partner's ordinary match: never recorded
 * in `psync_session_matches` (whose kinds stay 'together' and the legacy 'solo') and never counted in the
 * recap. In-memory only ([PsyncResolvedMatch.kind]).
 */
internal const val PSYNC_MATCH_KIND_ORDINARY = "ordinary"

/**
 * Resolve every deck target and persist what it produced (P-3, founder decision F1: Psync sends only
 * likes both partners made).
 *
 * Shared: both partners liked the target in this session and both likes pass every gate below. Only a
 * shared target delivers anything:
 *  - each partner's like is written to `swipe_actions`, tagged with the session, and (when the target has
 *    not liked that partner back) announced as a pending like; two pending likes fold into the target's
 *    "liked you together" card (PsyncSideEffectPlans);
 *  - together match: the target is together-open, already likes at least one partner, and is shown the pair
 *    (P-5 L9a: both partners' partner_visibility lets the target see their linked partner);
 *  - otherwise, a partner the target already likes gets their ordinary match from the delivered like (the
 *    like went out and was reciprocated). It is not a together match and is not recorded as a Psync match.
 *
 * Lone: anything else, including a like whose partner's like was gated out. A lone like stays private: no
 * `swipe_actions` row, no match (even when the target already likes that partner), nothing counted against
 * a like cap, no push. A lone Pineapple Like is refunded by the sweep (claimUndeliveredPsyncPineappleRefunds
 * keys on the missing `swipe_actions` row).
 *
 * Gates, each of which makes the target not shared:
 *  - P-1 eligibility: the target no longer holds for the couple (psyncInvalidTargets), or a block either way;
 *  - P-5 M8: the target hides from either partner ("Hide from people you know", [alsoDropped]);
 *  - P-1 standing: a participant no longer in good standing (membersInGoodStandingAmong) has no likes;
 *  - S2-1 unmatch: a partner who unmatched the target, or was unmatched by them;
 *  - S2-4a "Who can like me": the target takes likes from neither the couple's kind nor already likes that
 *    partner (together form: the two delivered likes name each other, so a couple reading reveals nothing);
 *  - M6: either partner has a live (not rewound) Swipe pass on the target. A live Swipe like by a partner
 *    who also liked in Psync stands in for their Psync like: it is not written again, and a Psync Pineapple
 *    Like spent on top of it is refunded by the sweep.
 *
 * The pair locks Swipe takes are held for every shared candidate before any gate is read, so a Swipe like,
 * pass or rewind racing this resolution is either seen here or waits for it.
 */
internal fun Connection.resolveMatches(
    session: PsyncSession,
    matchIdFactory: () -> UUID,
    // P-5 M8: targets dropped for the couple beyond psyncInvalidTargets (people hiding from either partner,
    // "Hide from people you know"). Never resolved, like any dropped card.
    alsoDropped: Set<UUID> = emptySet(),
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
    // F1: only a target both partners liked can deliver anything; a lone like is never read further.
    val sharedCandidates = targets.filter { it in likedByInitiator && it in likedByPartner && it !in alsoDropped }
    if (sharedCandidates.isEmpty()) return PsyncResolution(emptyList(), emptyList())
    // The target may be swiping on a partner right now. Take the same per-pair lock Swipe takes before
    // any check or insert below, or either side could miss the other. All of them up front and in sorted
    // order, so two overlapping resolves can't deadlock.
    lockPairsForTransaction(
        SWIPE_PAIR_LOCK_NAMESPACE,
        sharedCandidates.flatMap { listOf(initiator to it, partner to it) },
    )
    // P-1: read after the pair locks are taken, so anything committed before this point is seen. Blocks,
    // hides, reports and eligibility changes don't take the pair lock, so one committing during the rest
    // of this resolution can still miss it: the same race solo Swipe has between its check and its insert.
    val invalidTargets = psyncInvalidTargets(listOf(initiator, partner), sharedCandidates)
    // M6: both partners' live Swipe decisions on the candidates, read under the pair locks.
    val liveSwipe = liveSwipeDecisions(listOf(initiator, partner), sharedCandidates)
    // P-6 M10: the per-target gate reads below, made once for every candidate still valid (a handful of
    // set-based queries instead of up to eight round trips per target under the locks). Same rules, read at
    // the same point (after the pair locks); nothing this resolution writes changes them for another target.
    val gates = resolutionGates(listOf(initiator, partner), sharedCandidates.filterNot { it in invalidTargets })
    val delivered = mutableListOf<PsyncDeliveredLike>()

    val matches =
        buildList {
            for (target in sharedCandidates) {
                val aLike = likedByInitiator.getValue(target)
                val bLike = likedByPartner.getValue(target)
                // Blocks, hides, reports and ineligibility override all match state (P-1). The block read is
                // the original block check (blockedBetween), kept as a backstop.
                if (target in invalidTargets) continue
                if (target in gates.blocked) continue
                // Unmatch (S2-1): a pair that unmatched never matches again, and a like from a partner the
                // target unmatched (or who unmatched the target) is treated as never sent, which leaves the
                // other partner's like lone.
                if (target in gates.unmatched) continue
                // M6: a live Swipe pass by either partner beats the Psync likes. Nothing is delivered.
                if (liveSwipe[initiator to target] == LIVE_SWIPE_PASS || liveSwipe[partner to target] == LIVE_SWIPE_PASS) continue
                val tLikesA = (target to initiator) in gates.targetLikes
                val tLikesB = (target to partner) in gates.targetLikes
                // S2-4a "Who can like me" (always, every plan): each partner's like counts only if the target
                // takes likes from the couple's kind (a linked partner is a couple), or already likes that
                // partner (a match path, which tells the couple nothing a match does not). The deck never
                // deals a target who refuses couples; this catches a setting changed mid-session.
                if (!tLikesA && (target to initiator) !in gates.admits) continue
                if (!tLikesB && (target to partner) !in gates.admits) continue

                // Shared: deliver each partner's like as a normal swipe like so the target can see it and
                // like back later. False: that partner's live Swipe like already stands (M6), nothing new.
                val aDelivered = deliverPsyncLike(session.id, session.travelLocationId, initiator, target, aLike)
                val bDelivered = deliverPsyncLike(session.id, session.travelLocationId, partner, target, bLike)
                if (aDelivered && !tLikesA) delivered += PsyncDeliveredLike(initiator, target, aLike.action)
                if (bDelivered && !tLikesB) delivered += PsyncDeliveredLike(partner, target, bLike.action)

                if (!tLikesA && !tLikesB) continue
                // A partner the target already likes matches through their delivered like, as any reciprocated
                // like does. Made first, so the visibility check below counts it like R2 does (a `matches_only`
                // partner the target has just matched shows their partner): the same consent state gives the same
                // result on every path.
                val matchA = if (tLikesA) upsertMatch(initiator, target, matchIdFactory) else null
                val matchB = if (tLikesB) upsertMatch(partner, target, matchIdFactory) else null
                // P-5 L9a: a together match pairs the couple toward the target, so it needs the target together-open
                // and the pair shown to them (both partners' partner_visibility, the rule R2 and the like-back use).
                // The pair check stays per target, after this target's ordinary matches are made (P-6 M10).
                if (target in gates.togetherOpen && psyncPairShownTo(target, listOf(initiator, partner))) {
                    val togetherA = matchA ?: upsertMatch(initiator, target, matchIdFactory)
                    val togetherB = matchB ?: upsertMatch(partner, target, matchIdFactory)
                    insertSessionMatch(session.id, target, kind = "together", ownerUserId = null, matchId = togetherB)
                    add(PsyncResolvedMatch(initiator, target, togetherA, "together"))
                    add(PsyncResolvedMatch(partner, target, togetherB, "together"))
                    continue
                }
                // Not together-open, or the pair not shown: the liked partners' ordinary matches, not Psync ones (no
                // provenance row), and nothing names the pair.
                matchA?.let { add(PsyncResolvedMatch(initiator, target, it, PSYNC_MATCH_KIND_ORDINARY)) }
                matchB?.let { add(PsyncResolvedMatch(partner, target, it, PSYNC_MATCH_KIND_ORDINARY)) }
            }
        }
    // A like that resolved into a match (a together match can include a partner the target never
    // liked individually) is not also announced as a pending like.
    val matchedPairs = matches.map { it.partnerUserId to it.targetUserId }.toSet()
    return PsyncResolution(matches, delivered.filterNot { (it.actorUserId to it.targetUserId) in matchedPairs })
}

private const val LIVE_SWIPE_PASS = "pass"

/**
 * M6 (P-3): each of [actorUserIds]' live (not rewound) `swipe_actions` decision on each of [targetUserIds],
 * keyed by (actor, target): `like`, `pineapple_like` or `pass`. The V45 unique index allows one per pair.
 */
internal fun Connection.liveSwipeDecisions(
    actorUserIds: List<UUID>,
    targetUserIds: List<UUID>,
): Map<Pair<UUID, UUID>, String> {
    if (actorUserIds.isEmpty() || targetUserIds.isEmpty()) return emptyMap()
    return prepareStatement(
        """
        SELECT actor_user_id, target_user_id, action
        FROM swipe_actions
        WHERE actor_user_id = ANY(?) AND target_user_id = ANY(?) AND rewound_at IS NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", actorUserIds.distinct().toTypedArray()))
        statement.setArray(2, createArrayOf("uuid", targetUserIds.distinct().toTypedArray()))
        statement.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    put(
                        rs.getObject("actor_user_id", UUID::class.java) to rs.getObject("target_user_id", UUID::class.java),
                        rs.getString("action"),
                    )
                }
            }
        }
    }
}

/**
 * S2-4a "Who can like me" for a Psync like: [targetUserId] takes likes from [actorUserId]'s own kinds
 * (SwipeMutualMatchSql.likesFromAdmitsOwnKindsSql: `couple` while linked). No live-like exemption here;
 * [resolveMatches] keeps the "target already likes this partner" match path itself. P-3 resolution asks
 * only with [together] true, since only shared likes are delivered.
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
 * Write a partner's shared Psync like into `swipe_actions`, tagged with the session it came from. Returns
 * false when the partner already has a live decision on this target from the ordinary Swipe deck; that
 * earlier decision stands and nothing new is delivered.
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

/*
 * Single-pair reads. Resolution reads their batched forms (PsyncResolutionReads.kt, P-6 M10); these stay as
 * the per-pair definitions the batched reads are checked against (PsyncScaleP6IntegrationTest).
 */

internal fun Connection.togetherEnabled(userId: UUID): Boolean =
    prepareStatement(
        "SELECT COALESCE(together_enabled, false) FROM discovery_settings WHERE user_id = ?",
    ).use { statement ->
        statement.setObject(1, userId)
        statement.executeQuery().use { rs -> if (!rs.next()) false else rs.getBoolean(1) }
    }

/**
 * The target's live like on a partner: the shared Swipe definition (SwipeLiveLikeSql.liveLikeExists), so a
 * Pineapple Like counts, a rewound or retired like does not, and a like sent in Travel mode counts only
 * within its 24-hour tail after the trip ended (P-3b R5).
 */
internal fun Connection.targetLikesPartner(
    targetUserId: UUID,
    partnerUserId: UUID,
): Boolean =
    prepareStatement(
        "SELECT ${SwipeLiveLikeSql.liveLikeExists(likerExpr = "?", likedExpr = "?")}",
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
