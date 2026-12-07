package com.pynapli.server.psync

import com.pynapli.server.swipe.SwipeLiveLikeSql
import com.pynapli.server.swipe.SwipeMutualMatchSql
import java.sql.Connection
import java.util.UUID

/*
 * P-6 M10: the per-target reads of P-3 resolution, each made once for every shared candidate instead of once
 * per target (and partner). Each is the single-pair rule it replaces, evaluated over targets x partners with
 * the same SQL fragment, so the answers are the same pair by pair (PsyncScaleP6IntegrationTest checks them
 * against the single-pair helpers in PsyncMatchResolution.kt). Read after the Swipe pair locks are taken,
 * where the single-pair reads were, and only once: nothing resolution writes (swipe_actions rows by a
 * partner, matches, psync_session_matches) changes any of them for another target.
 */

/** The gate reads [resolveMatches] needs for its shared candidates, keyed by target (and partner). */
internal data class PsyncResolutionGates(
    /** Targets with a block either way with either partner (blockedBetween). */
    val blocked: Set<UUID>,
    /** Targets unmatched with either partner, whoever unmatched (isPairUnmatched). */
    val unmatched: Set<UUID>,
    /** (target, partner): the target has a live like on that partner (targetLikesPartner). */
    val targetLikes: Set<Pair<UUID, UUID>>,
    /** (target, partner): the target takes likes from that partner's own kinds (targetAdmitsLikeFrom, together). */
    val admits: Set<Pair<UUID, UUID>>,
    /** Targets who are together-open (togetherEnabled). */
    val togetherOpen: Set<UUID>,
)

internal fun Connection.resolutionGates(
    partnerUserIds: List<UUID>,
    targetUserIds: List<UUID>,
): PsyncResolutionGates {
    val partners = partnerUserIds.distinct()
    val targets = targetUserIds.distinct()
    if (partners.isEmpty() || targets.isEmpty()) {
        return PsyncResolutionGates(emptySet(), emptySet(), emptySet(), emptySet(), emptySet())
    }
    return PsyncResolutionGates(
        blocked = targetsBlockedWithAny(targets, partners),
        unmatched = targetsUnmatchedWithAny(targets, partners),
        targetLikes = targetLiveLikesOn(targets, partners),
        admits = targetsAdmittingLikesFrom(targets, partners),
        togetherOpen = togetherOpenAmong(targets),
    )
}

/** Of [targets], those with a block either way with any of [partners] (blockedBetween, per pair). */
internal fun Connection.targetsBlockedWithAny(
    targets: List<UUID>,
    partners: List<UUID>,
): Set<UUID> =
    targetSet(
        """
        SELECT DISTINCT rb_t.id
        FROM unnest(?::uuid[]) AS rb_t(id)
        CROSS JOIN unnest(?::uuid[]) AS rb_p(id)
        WHERE EXISTS (
            SELECT 1 FROM user_blocks
            WHERE (blocker_user_id = rb_t.id AND blocked_user_id = rb_p.id)
               OR (blocker_user_id = rb_p.id AND blocked_user_id = rb_t.id)
        )
        """.trimIndent(),
        targets,
        partners,
    )

/** Of [targets], those that unmatched, or were unmatched by, any of [partners] (isPairUnmatched, per pair). */
internal fun Connection.targetsUnmatchedWithAny(
    targets: List<UUID>,
    partners: List<UUID>,
): Set<UUID> =
    targetSet(
        """
        SELECT DISTINCT ru_t.id
        FROM unnest(?::uuid[]) AS ru_t(id)
        CROSS JOIN unnest(?::uuid[]) AS ru_p(id)
        WHERE EXISTS (
            SELECT 1 FROM swipe_unmatches
            WHERE user_a = LEAST(ru_t.id, ru_p.id)
              AND user_b = GREATEST(ru_t.id, ru_p.id)
        )
        """.trimIndent(),
        targets,
        partners,
    )

/**
 * (target, partner) pairs where the target has a live like on the partner: the shared Swipe definition
 * (SwipeLiveLikeSql.liveLikeExists, as targetLikesPartner), so a Pineapple Like counts, a rewound or retired
 * like does not, and a Travel like counts only within its 24-hour tail.
 */
internal fun Connection.targetLiveLikesOn(
    targets: List<UUID>,
    partners: List<UUID>,
): Set<Pair<UUID, UUID>> =
    pairSet(
        """
        SELECT rl_t.id, rl_p.id
        FROM unnest(?::uuid[]) AS rl_t(id)
        CROSS JOIN unnest(?::uuid[]) AS rl_p(id)
        WHERE ${SwipeLiveLikeSql.liveLikeExists(likerExpr = "rl_t.id", likedExpr = "rl_p.id")}
        """.trimIndent(),
        targets,
        partners,
    )

/**
 * (target, partner) pairs where the target takes likes from the partner's own kinds: S2-4a "Who can like me"
 * for a Psync like (targetAdmitsLikeFrom with together = true). The same `NOT EXISTS (... WHERE NOT rule)`
 * shape, so a target with no settings row, or a NULL `likes_from`, admits, exactly as the single-pair read.
 */
internal fun Connection.targetsAdmittingLikesFrom(
    targets: List<UUID>,
    partners: List<UUID>,
): Set<Pair<UUID, UUID>> =
    pairSet(
        """
        SELECT adm_t.id, adm_p.id
        FROM unnest(?::uuid[]) AS adm_t(id)
        CROSS JOIN unnest(?::uuid[]) AS adm_p(id)
        WHERE NOT EXISTS (
            SELECT 1
            FROM discovery_settings ds
            WHERE ds.user_id = adm_t.id
              AND NOT ${SwipeMutualMatchSql.likesFromAdmitsOwnKindsSql(settings = "ds", actorId = "adm_p.id")}
        )
        """.trimIndent(),
        targets,
        partners,
    )

/** Of [targets], those who are together-open (togetherEnabled: no settings row reads as not open). */
internal fun Connection.togetherOpenAmong(targets: List<UUID>): Set<UUID> =
    prepareStatement(
        "SELECT user_id FROM discovery_settings WHERE user_id = ANY(?::uuid[]) AND COALESCE(together_enabled, false)",
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", targets.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
        }
    }

private fun Connection.targetSet(
    sql: String,
    targets: List<UUID>,
    partners: List<UUID>,
): Set<UUID> =
    prepareStatement(sql).use { statement ->
        statement.setArray(1, createArrayOf("uuid", targets.toTypedArray()))
        statement.setArray(2, createArrayOf("uuid", partners.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
        }
    }

private fun Connection.pairSet(
    sql: String,
    targets: List<UUID>,
    partners: List<UUID>,
): Set<Pair<UUID, UUID>> =
    prepareStatement(sql).use { statement ->
        statement.setArray(1, createArrayOf("uuid", targets.toTypedArray()))
        statement.setArray(2, createArrayOf("uuid", partners.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java)) }
        }
    }
