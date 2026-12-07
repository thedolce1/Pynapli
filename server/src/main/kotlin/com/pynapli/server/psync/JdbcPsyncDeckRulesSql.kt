package com.pynapli.server.psync

import com.pynapli.server.db.withConnection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** P-4 L4: a target's own peek tags for a Psync card's In common (never boundaries). */
data class PsyncPeekTags(
    val lifestyleTags: List<String> = emptyList(),
    val experienceLevel: String? = null,
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
)

/**
 * P-4 M12 (PSYNC_SPEC "Deck rules (P-4)"): the targets [userA] and [userB] both answered in the same
 * Psync session, the later decision at or after [since].
 *
 * - Same session, both actors: a decision made with someone else (a former partner) never counts, and
 *   a lone decision by one partner never removes a card for the couple (the other partner never got
 *   to answer it, so it comes back).
 * - Any session status: a cancelled session's decisions were still both made.
 * - Only removes cards; it reads nothing either partner can't already see of their own deck, and its
 *   only effect is that a card both of them already answered is not dealt to them again.
 *
 * Index: `idx_psync_session_actions_actor_target` (V162) finds [userA]'s decisions; the join reaches
 * [userB]'s through the decision unique key (session, actor, target).
 */
internal suspend fun DataSource.psyncCoupleAnsweredTargets(
    userA: UUID,
    userB: UUID,
    since: Instant,
): Set<UUID> {
    if (userA == userB) return emptySet()
    return withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT DISTINCT a.target_user_id
                FROM psync_session_actions a
                JOIN psync_session_actions b
                  ON b.session_id = a.session_id
                 AND b.target_user_id = a.target_user_id
                 AND b.actor_user_id = ?
                WHERE a.actor_user_id = ?
                  AND GREATEST(a.created_at, b.created_at) >= ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userB)
                statement.setObject(2, userA)
                statement.setTimestamp(3, Timestamp.from(since))
                statement.executeQuery().use { rs ->
                    buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
                }
            }
    }
}

/**
 * P-4 L4: [targetUserIds]' stored profile tags, exactly what `GET /v1/profiles/{id}` (the peek) returns
 * any viewer: the lifestyle age gate is on write, and the peek has no read-side gate
 * (hydrateSwipeCardIdentity). Callers only ask about cards already on the viewer's deck.
 */
internal suspend fun DataSource.psyncPeekTagsAmong(targetUserIds: List<UUID>): Map<UUID, PsyncPeekTags> {
    val ids = targetUserIds.distinct()
    if (ids.isEmpty()) return emptyMap()
    return withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT p.user_id, p.lifestyle_tags, p.experience_level, p.logistics_tags, p.intents
                FROM profiles p
                WHERE p.user_id = ANY(?::uuid[])
                """.trimIndent(),
            ).use { statement ->
                statement.setArray(1, connection.createArrayOf("uuid", ids.toTypedArray()))
                statement.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(
                                rs.getObject("user_id", UUID::class.java),
                                PsyncPeekTags(
                                    lifestyleTags = rs.peekTagArray("lifestyle_tags"),
                                    experienceLevel = rs.getString("experience_level")?.trim()?.takeIf { it.isNotEmpty() },
                                    logisticsTags = rs.peekTagArray("logistics_tags"),
                                    intents = rs.peekTagArray("intents"),
                                ),
                            )
                        }
                    }
                }
            }
    }
}

private fun ResultSet.peekTagArray(column: String): List<String> {
    val values: List<Any?> = (getArray(column)?.array as? Array<*>)?.toList().orEmpty()
    return values
        .mapNotNull { (it as? String)?.trim()?.takeIf { tag -> tag.isNotEmpty() } }
        .distinct()
}
