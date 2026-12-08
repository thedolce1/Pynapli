package com.pynapli.server.psync

import com.pynapli.server.db.withConnection
import com.pynapli.server.swipe.swipeEligibleTargetsAmong
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * P-1 (PSYNC_SPEC "Eligibility and enforcement (P-1)"): of [targetUserIds], the dealt cards that no longer hold for the couple
 * [partnerUserIds]. A card drops when the target is no longer swipeable (Swipe's own rule,
 * SwipeTargetEligibilitySql: banned, suspended, deleted, quarantined, hidden, incognito, off Swipe, hidden
 * while traveling), or when either partner blocks or is blocked by them, has hidden them, or reported them.
 * Read on every deck read, on submit and at resolution, so all three agree on which cards are gone.
 * "Hide from people you know" is read separately (it needs the contact-block tokens): everyone hiding from either
 * partner joins the couple's drop set beside this one (P-5 M8, PsyncDeckCoordinator.hiddenFromAny).
 */
internal fun Connection.psyncInvalidTargets(
    partnerUserIds: List<UUID>,
    targetUserIds: List<UUID>,
): Set<UUID> {
    val targets = targetUserIds.distinct()
    if (targets.isEmpty()) return emptySet()
    val eligible = swipeEligibleTargetsAmong(targets)
    val severed: Set<UUID> =
        if (partnerUserIds.isEmpty()) {
            emptySet()
        } else {
            prepareStatement(
                """
                SELECT DISTINCT t.id
                FROM unnest(?::uuid[]) AS t(id)
                CROSS JOIN unnest(?::uuid[]) AS p(id)
                WHERE EXISTS (
                          SELECT 1 FROM user_blocks ub
                          WHERE (ub.blocker_user_id = p.id AND ub.blocked_user_id = t.id)
                             OR (ub.blocker_user_id = t.id AND ub.blocked_user_id = p.id)
                      )
                   OR EXISTS (
                          SELECT 1 FROM user_hidden_profiles uhp
                          WHERE uhp.hider_user_id = p.id
                            AND uhp.hidden_user_id = t.id
                      )
                   OR EXISTS (
                          SELECT 1 FROM safety_reports sr
                          WHERE sr.reporter_user_id = p.id
                            AND sr.reported_user_id = t.id
                      )
                """.trimIndent(),
            ).use { statement ->
                statement.setArray(1, createArrayOf("uuid", targets.toTypedArray()))
                statement.setArray(2, createArrayOf("uuid", partnerUserIds.distinct().toTypedArray()))
                statement.executeQuery().use { rs ->
                    buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
                }
            }
        }
    return targets.filterNotTo(mutableSetOf()) { it in eligible } + severed
}

internal suspend fun DataSource.psyncInvalidDeckTargets(
    partnerUserIds: List<UUID>,
    targetUserIds: List<UUID>,
): Set<UUID> = withConnection { connection -> connection.psyncInvalidTargets(partnerUserIds, targetUserIds) }
