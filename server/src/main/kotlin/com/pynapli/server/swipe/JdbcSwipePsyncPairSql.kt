package com.pynapli.server.swipe

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairsForTransaction
import java.sql.Connection
import java.time.Instant
import java.util.UUID

/*
 * P-3b (PSYNC_SPEC "Liking back a couple"): a Psync couple's shared like on someone is answered as the
 * couple. Shared by the pair like-back (the "liked you together" card), and by a Swipe like or an
 * individual like-back that matches one partner (the resolution rule, so timing no longer matters).
 * Every function here runs inside the caller's transaction, under the Swipe pair locks for the viewer
 * and every partner involved (taken in sorted order, before any of these reads).
 */

/** The other half of a couple: [partnerUserId] took part in Psync session [sessionId] with the liker. */
data class PsyncPairPartner(
    val sessionId: UUID,
    val partnerUserId: UUID,
)

/** What a pair like-back made: each answered partner's match (new or already there), and whether it is together. */
data class PairLikeBackResult(
    val matches: Map<UUID, MatchRecord>,
    val together: Boolean,
    val sideEffects: List<MatchSideEffect>,
    val newlyMatched: Set<UUID> = emptySet(),
    val likeCapReached: Boolean = false,
)

/**
 * Unlocked read, for deciding which pair locks to take: [likedUserId]'s live like on [viewerUserId]
 * was delivered by a Psync session, and that session's other participant. Null otherwise (a Swipe like,
 * or a lapsed one). Re-checked under the locks before anything is written.
 */
internal fun Connection.findPsyncPairPartner(
    viewerUserId: UUID,
    likedUserId: UUID,
): PsyncPairPartner? =
    prepareStatement(
        """
        SELECT sa.psync_session_id, other.user_id
        FROM swipe_actions sa
        JOIN psync_session_participants other
          ON other.session_id = sa.psync_session_id
         AND other.user_id <> sa.actor_user_id
         AND other.user_id <> sa.target_user_id
        WHERE sa.actor_user_id = ?
          AND sa.target_user_id = ?
          AND sa.psync_session_id IS NOT NULL
          AND ${SwipeLiveLikeSql.liveSessionLikeExists(likerExpr = "sa.actor_user_id", likedExpr = "sa.target_user_id", sessionExpr = "sa.psync_session_id")}
        ORDER BY sa.created_at DESC
        LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, likedUserId)
        statement.setObject(2, viewerUserId)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                PsyncPairPartner(
                    sessionId = rs.getObject(1, UUID::class.java),
                    partnerUserId = rs.getObject(2, UUID::class.java),
                )
            }
        }
    }

/** The participants of Psync session [sessionId] (two for any session that was dealt). */
internal fun Connection.psyncSessionParticipantIds(sessionId: UUID): List<UUID> =
    prepareStatement("SELECT user_id FROM psync_session_participants WHERE session_id = ? ORDER BY user_id").use { statement ->
        statement.setObject(1, sessionId)
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/**
 * Whether [viewerUserId] can answer [partnerUserId]'s like from Psync session [sessionId] with a match:
 *  - the partner's like on the viewer from that session is live (SwipeLiveLikeSql: not rewound or retired,
 *    inside the Travel 24-hour tail);
 *  - the partner is still an active, visible member outside the quarantine / terminate tiers (the like-back
 *    target rule, likeBackTargetEligible);
 *  - the pair never unmatched (S2-1), and neither blocks the other;
 *  - neither has hidden or reported the other.
 * Contact hides ("Hide from people you know") and the Likes You reveal are checked by the service, which
 * holds the tokens and the plan. A live Swipe pass by the viewer is checked by the caller where it matters.
 */
internal fun Connection.psyncPartnerAnswerable(
    viewerUserId: UUID,
    partnerUserId: UUID,
    sessionId: UUID,
): Boolean {
    if (!likeBackTargetEligible(partnerUserId)) return false
    return prepareStatement(
        """
        WITH pair AS (SELECT ?::uuid AS viewer_id, ?::uuid AS partner_id, ?::uuid AS session_id)
        SELECT ${SwipeLiveLikeSql.liveSessionLikeExists(likerExpr = "pair.partner_id", likedExpr = "pair.viewer_id", sessionExpr = "pair.session_id")}
           AND NOT EXISTS (
                   SELECT 1 FROM swipe_unmatches u
                   WHERE u.user_a = LEAST(pair.viewer_id, pair.partner_id)
                     AND u.user_b = GREATEST(pair.viewer_id, pair.partner_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM user_blocks b
                   WHERE (b.blocker_user_id = pair.viewer_id AND b.blocked_user_id = pair.partner_id)
                      OR (b.blocker_user_id = pair.partner_id AND b.blocked_user_id = pair.viewer_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM user_hidden_profiles h
                   WHERE (h.hider_user_id = pair.viewer_id AND h.hidden_user_id = pair.partner_id)
                      OR (h.hider_user_id = pair.partner_id AND h.hidden_user_id = pair.viewer_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM safety_reports r
                   WHERE (r.reporter_user_id = pair.viewer_id AND r.reported_user_id = pair.partner_id)
                      OR (r.reporter_user_id = pair.partner_id AND r.reported_user_id = pair.viewer_id)
               )
        FROM pair
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, partnerUserId)
        statement.setObject(3, sessionId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
}

/** The match between [a] and [b], if there is one. */
internal fun Connection.findMatchBetween(
    a: UUID,
    b: UUID,
): MatchRecord? {
    val (userA, userB) = canonicalPair(a, b)
    return prepareStatement("SELECT id, user_a, user_b, created_at FROM matches WHERE user_a = ? AND user_b = ?").use { statement ->
        statement.setObject(1, userA)
        statement.setObject(2, userB)
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                MatchRecord(
                    matchId = rs.getObject("id", UUID::class.java),
                    userA = rs.getObject("user_a", UUID::class.java),
                    userB = rs.getObject("user_b", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                )
            }
        }
    }
}

/** [viewerUserId] has a live (not rewound or retired) Swipe pass on [otherUserId]. */
internal fun Connection.hasLivePass(
    viewerUserId: UUID,
    otherUserId: UUID,
): Boolean =
    prepareStatement(
        "SELECT EXISTS (SELECT 1 FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ? AND action = 'pass' AND rewound_at IS NULL)",
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, otherUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

private fun Connection.togetherOpen(userId: UUID): Boolean =
    prepareStatement("SELECT COALESCE(together_enabled, false) FROM discovery_settings WHERE user_id = ?").use { statement ->
        statement.setObject(1, userId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * The together row the recap, the merged match celebration, the partner-offer de-duplication and the
 * group chat read (the same insert Psync resolution makes; idempotent per session and target).
 */
internal fun Connection.insertTogetherMatchRow(
    sessionId: UUID,
    targetUserId: UUID,
    matchId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO psync_session_matches (id, session_id, target_user_id, kind, owner_user_id, match_id)
        VALUES (?, ?, ?, 'together', NULL, ?)
        ON CONFLICT DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, sessionId)
        statement.setObject(3, targetUserId)
        statement.setObject(4, matchId)
        statement.executeUpdate()
    }
}

/**
 * R2: [viewerUserId] just matched [matchedUserId] (a Swipe like or an individual like-back), inside the
 * caller's transaction and under the pair locks for both (viewer, matchedUserId) and (viewer,
 * [pair].partnerUserId). When [matchedUserId]'s live like on the viewer came from Psync session
 * [pair].sessionId, the viewer is together-open, and the other partner's like from that session is live
 * and answerable, the other partner is matched too and the together row is written: exactly what
 * resolution would have made had the viewer liked first. A live Swipe pass by the viewer on the other
 * partner stops it (they said no to that person). Not together-open: nothing here; the other partner's
 * like stays pending and the card keeps offering it.
 *
 * Returns the other partner's match and its announcement when one was made (or already existed); null
 * when nothing applies. No like row is written for the viewer toward the other partner and nothing is
 * counted against a like cap (as at resolution).
 */
internal fun Connection.mirrorPsyncPairMatch(
    viewerUserId: UUID,
    matchedUserId: UUID,
    pair: PsyncPairPartner,
    matchIdFactory: () -> UUID,
): PsyncPairMirror? {
    val partner = pair.partnerUserId
    if (partner == viewerUserId || partner == matchedUserId) return null
    // The like that matched must itself be the session's delivered like, and the session the couple's.
    val participants = psyncSessionParticipantIds(pair.sessionId)
    if (participants.toSet() != setOf(matchedUserId, partner)) return null
    if (!psyncPartnerAnswerable(viewerUserId, matchedUserId, pair.sessionId)) return null
    if (!togetherOpen(viewerUserId)) return null
    if (!psyncPartnerAnswerable(viewerUserId, partner, pair.sessionId)) return null
    if (hasLivePass(viewerUserId, partner)) return null
    val existing = findMatchBetween(viewerUserId, partner)
    val partnerMatch = existing ?: upsertMatch(viewerUserId, partner, matchIdFactory)
    insertTogetherMatchRow(pair.sessionId, viewerUserId, partnerMatch.matchId)
    return PsyncPairMirror(
        partnerUserId = partner,
        match = partnerMatch,
        sideEffects = if (existing == null) listOf(MatchSideEffectPlans.matchAnnouncement(viewerUserId, partner, partnerMatch.matchId)) else emptyList(),
    )
}

/** The other partner's match made by [mirrorPsyncPairMatch], and what it owes. */
data class PsyncPairMirror(
    val partnerUserId: UUID,
    val match: MatchRecord,
    val sideEffects: List<MatchSideEffect>,
)

/**
 * R1: answer a couple's "liked you together" card in one transaction. [partnerUserIds] are the session's
 * participants that passed the service's own gates (block, contact hide, Likes You reveal); the rest of
 * every like-back gate is checked here, under the Swipe pair locks for the viewer and each of them,
 * taken in sorted order (as Swipe and resolution take them).
 *
 * - The like cap (Free) is counted ONCE for the card, first, before anything about the partners is read
 *   (as likeBackTransaction does), and only when a new like will be recorded.
 * - Each answerable partner (psyncPartnerAnswerable: their like from THIS session is live) gets the
 *   viewer's like and a match; an earlier pass on them is replaced (the viewer changed their mind); a
 *   partner already matched keeps that match.
 * - Both participants matched: the together row is written. Answering the card is the viewer's explicit
 *   consent to the couple, so together-open is not required here.
 * - Nobody answerable: rolled back (the cap count with it), null.
 */
internal fun Connection.pairLikeBackTransaction(
    viewerUserId: UUID,
    sessionId: UUID,
    partnerUserIds: List<UUID>,
    travelLocationId: UUID?,
    matchIdFactory: () -> UUID,
    now: Instant,
    likeCap: SwipeLikeCap?,
): PairLikeBackResult? {
    val partners = partnerUserIds.distinct().filter { it != viewerUserId }
    if (partners.isEmpty()) return null
    inTransaction {
        lockPairsForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, partners.map { viewerUserId to it })
        val needsNewLike = partners.any { findMatchBetween(viewerUserId, it) == null && !viewerHasStandingLike(viewerUserId, it) }
        if (likeCap != null && needsNewLike && !consumeSwipeLike(viewerUserId, likeCap, now)) {
            rollback()
            return PairLikeBackResult(matches = emptyMap(), together = false, sideEffects = emptyList(), likeCapReached = true)
        }
        val answerable = partners.filter { psyncPartnerAnswerable(viewerUserId, it, sessionId) }
        if (answerable.isEmpty()) {
            rollback()
            return null
        }
        val matches = linkedMapOf<UUID, MatchRecord>()
        val newlyMatched = mutableSetOf<UUID>()
        val sideEffects = mutableListOf<MatchSideEffect>()
        for (partner in answerable) {
            val existing = findMatchBetween(viewerUserId, partner)
            if (existing != null) {
                matches[partner] = existing
                continue
            }
            prepareStatement(
                """
                UPDATE swipe_actions SET rewound_at = now(), retired_reason = 'replaced_by_like_back'
                WHERE actor_user_id = ? AND target_user_id = ? AND rewound_at IS NULL AND action = 'pass'
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, viewerUserId)
                statement.setObject(2, partner)
                statement.executeUpdate()
            }
            val inserted = insertSwipeAction(UUID.randomUUID(), viewerUserId, partner, "like", null, null, travelLocationId)
            val match = upsertMatch(viewerUserId, partner, matchIdFactory)
            matches[partner] = match
            newlyMatched += partner
            // Each partner gets their own match announcement (the push goes to them; the viewer acted).
            sideEffects += MatchSideEffectPlans.forSwipe(viewerUserId, partner, "like", match, likeNewlyRecorded = inserted)
        }
        val participants = psyncSessionParticipantIds(sessionId)
        val together = participants.size == 2 && participants.all { it in matches }
        if (together) insertTogetherMatchRow(sessionId, viewerUserId, matches.getValue(participants.last()).matchId)
        insertMatchSideEffects(sideEffects, now)
        commit()
        return PairLikeBackResult(matches = matches, together = together, sideEffects = sideEffects, newlyMatched = newlyMatched)
    }
}
