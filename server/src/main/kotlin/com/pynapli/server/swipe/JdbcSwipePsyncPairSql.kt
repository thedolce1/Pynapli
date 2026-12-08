package com.pynapli.server.swipe

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.discovery.CoupleVerifiedFilterSql
import java.sql.Connection
import java.time.Instant
import java.util.UUID

/*
 * P-3b (PSYNC_SPEC "Liking back a couple (P-3b)"): a Psync couple's shared like on someone is answered as the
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
    // P-5 L9a: the pair is no longer shown to the viewer (psyncPairShownTo); nothing was written.
    val pairNotShown: Boolean = false,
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
 * Whether [viewerUserId] can answer [partnerUserId]'s like from Psync session [sessionId] with a match: the
 * shared answerable rule (P-3b L2, SwipeAnswerableLikeSql) for the like that session delivered (live,
 * inside the Travel tail; partner in good standing; never unmatched; no block, hide or report either way).
 * An existing match does not stop it (R1 and R2 keep an already-matched partner's match). Contact hides
 * ("Hide from people you know") and the Likes You reveal are checked by the service, which holds the tokens
 * and the plan. A live Swipe pass by the viewer is checked by the caller where it matters.
 */
internal fun Connection.psyncPartnerAnswerable(
    viewerUserId: UUID,
    partnerUserId: UUID,
    sessionId: UUID,
): Boolean = likeAnswerableNow(viewerUserId, partnerUserId, sessionId)

/**
 * P-3b L4: the partner link Psync session [sessionId] was played under is still active. The together row
 * is a couple's record, so it is written only while the two are still linked (as P-3's results push reads
 * isPartnerLinkActive); after an unlink each partner's match is an ordinary match.
 */
internal fun Connection.psyncSessionLinkActive(sessionId: UUID): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM psync_sessions s
            JOIN user_profile_links l ON l.id = s.partner_link_id
            WHERE s.id = ?
              AND l.status = 'active'
              AND l.unlinked_at IS NULL
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, sessionId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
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

/**
 * Psync P-5 L9a: the couple [partnerUserIds] counts as a pair toward [viewerUserId] only while EVERY
 * partner's partner_visibility lets the viewer see their linked partner
 * (CoupleVerifiedFilterSql.ownerShowsPartnerToViewer, the predicate the "liked you together" fold and the
 * together-match moment read). Read now, inside the caller's transaction: a `matches_only` partner the
 * viewer has just matched in this transaction shows their partner. A partner with no settings row reads as
 * the column default ('public'), as the fold does.
 */
internal fun Connection.psyncPairShownTo(
    viewerUserId: UUID,
    partnerUserIds: Collection<UUID>,
): Boolean {
    val partners = partnerUserIds.distinct()
    if (partners.isEmpty()) return false
    return prepareStatement(
        """
        SELECT NOT EXISTS (
            SELECT 1
            FROM discovery_settings pair_ds
            CROSS JOIN (SELECT ?::uuid AS id) AS pair_viewer
            WHERE pair_ds.user_id = ANY(?::uuid[])
              AND NOT ${CoupleVerifiedFilterSql.ownerShowsPartnerToViewer(settings = "pair_ds", owner = "pair_ds.user_id", viewer = "pair_viewer.id")}
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setArray(2, createArrayOf("uuid", partners.toTypedArray()))
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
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
 * like stays pending and the card keeps offering it. Nor when the pair is not shown to the viewer
 * (psyncPairShownTo, P-5 L9a).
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
    // P-5 L9a: the two count as a pair toward the viewer only while both partners' partner_visibility lets
    // the viewer see their partner (the fold's and the moment's rule). Otherwise nothing is mirrored: only
    // the matched partner is matched, the other's like stays answerable on its own, no together row.
    if (!psyncPairShownTo(viewerUserId, participants)) return null
    val existing = findMatchBetween(viewerUserId, partner)
    val partnerMatch = existing ?: upsertMatch(viewerUserId, partner, matchIdFactory)
    // L4: the together row only while the couple is still linked; after an unlink both matches stand as
    // ordinary matches.
    if (psyncSessionLinkActive(pair.sessionId)) insertTogetherMatchRow(pair.sessionId, viewerUserId, partnerMatch.matchId)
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
 * - The pair no longer shown to the viewer (P-5 L9a, psyncPairShownTo): rolled back, `pairNotShown`.
 * - Nobody answerable: rolled back, null. The service has already answered OUT_OF_LIKES for a used-up cap
 *   before anything about the partners was read, so reading them first here leaks nothing.
 * - The like cap (Free) is counted ONCE for the card, and only when a new like will be recorded: some
 *   answerable partner is not yet matched and not already liked by the viewer.
 * - Each answerable partner (psyncPartnerAnswerable: their like from THIS session is live) gets the
 *   viewer's like and a match; an earlier pass on them is replaced (the viewer changed their mind); a
 *   partner already matched keeps that match.
 * - Both participants matched and their partner link still active: the together row is written. Answering
 *   the card is the viewer's explicit consent to the couple, so together-open is not required here.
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
        // P-5 L9a: a pairSessionId (cached while the card was folded) is honoured only while the pair is still
        // shown to the viewer. Otherwise nothing is written or counted here; the service answers the card's
        // own person as an individual like-back.
        if (!psyncPairShownTo(viewerUserId, psyncSessionParticipantIds(sessionId))) {
            rollback()
            return PairLikeBackResult(matches = emptyMap(), together = false, sideEffects = emptyList(), pairNotShown = true)
        }
        val answerable = partners.filter { psyncPartnerAnswerable(viewerUserId, it, sessionId) }
        if (answerable.isEmpty()) {
            rollback()
            return null
        }
        // One like for the card, and only when it records something new: an answerable partner not yet
        // matched and not already liked by the viewer. A partner who lapsed or unmatched is not paid for.
        val needsNewLike = answerable.any { findMatchBetween(viewerUserId, it) == null && !viewerHasStandingLike(viewerUserId, it) }
        if (likeCap != null && needsNewLike && !consumeSwipeLike(viewerUserId, likeCap, now)) {
            rollback()
            return PairLikeBackResult(matches = emptyMap(), together = false, sideEffects = emptyList(), likeCapReached = true)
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
        // L4: a together match only while the couple is still linked; after an unlink the matches stand as
        // ordinary matches and the answer names them as such.
        val together = participants.size == 2 && participants.all { it in matches } && psyncSessionLinkActive(sessionId)
        if (together) insertTogetherMatchRow(sessionId, viewerUserId, matches.getValue(participants.last()).matchId)
        insertMatchSideEffects(sideEffects, now)
        commit()
        return PairLikeBackResult(matches = matches, together = together, sideEffects = sideEffects, newlyMatched = newlyMatched)
    }
}
