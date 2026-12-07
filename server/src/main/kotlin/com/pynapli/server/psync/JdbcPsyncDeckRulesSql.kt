package com.pynapli.server.psync

import com.pynapli.server.db.withConnection
import com.pynapli.server.discovery.CoupleVerifiedFilterSql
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
 * - Only sessions BOTH partners answered all the way through (completed, and each answered every dealt
 *   card). There the results already tell each partner what the other did with a card they liked (no
 *   "You both liked", no match: the partner passed). In a session left midway nothing has said whether
 *   the partner passed a card or never reached it, and a card going missing next time would: those
 *   cards come back. A card dropped mid-session (a later block) leaves the session uncounted: safe side.
 * - Only removes cards; its only effect is that a card both of them already answered, in a session whose
 *   results they have seen, is not dealt to them again.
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
                JOIN psync_sessions s
                  ON s.id = a.session_id
                 AND s.status = 'completed'
                 AND (SELECT COUNT(*) FROM psync_session_actions xa
                      WHERE xa.session_id = s.id AND xa.actor_user_id = a.actor_user_id)
                     >= (SELECT COUNT(*) FROM psync_session_cards ca WHERE ca.session_id = s.id)
                 AND (SELECT COUNT(*) FROM psync_session_actions xb
                      WHERE xb.session_id = s.id AND xb.actor_user_id = b.actor_user_id)
                     >= (SELECT COUNT(*) FROM psync_session_cards cb WHERE cb.session_id = s.id)
                WHERE a.actor_user_id = ?
                  AND a.created_at >= ?
                  AND GREATEST(a.created_at, b.created_at) >= ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userB)
                statement.setObject(2, userA)
                // Sargable lower bound for the V162 index: a session's two decisions are never further
                // apart than a session lives, far less than this margin.
                statement.setTimestamp(3, Timestamp.from(since.minus(PSYNC_ANSWERED_EXCLUSION_WINDOW)))
                statement.setTimestamp(4, Timestamp.from(since))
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

/**
 * P-5 L9a: each of [ownerUserIds]' current linked partner, when that partner may be shown to every one of
 * [viewers] now. The rule is the profile's and the deal's (CoupleVerifiedFilterSql.partnerShownToViewer,
 * repeated per viewer): the partner is active, not deleted, visible, not incognito, outside the quarantine
 * and terminate tiers, no block either way with the viewer, not hidden by the viewer, and the owner's
 * partner_visibility allows the viewer (public; verified only for a verified viewer; matches only for a
 * viewer the owner matched; hidden never). Viewer ids are bound as one array, so the rule text carries no
 * placeholders.
 */
internal suspend fun DataSource.psyncLinkedPartnersShownToAll(
    viewers: List<UUID>,
    ownerUserIds: List<UUID>,
): Map<UUID, UUID> {
    val owners = ownerUserIds.distinct()
    val viewerIds = viewers.distinct()
    if (owners.isEmpty() || viewerIds.isEmpty()) return emptyMap()
    val shownToViewer =
        CoupleVerifiedFilterSql.partnerShownToViewer(
            partnerUser = "pu",
            partnerProfile = "pp",
            partnerSettings = "pds",
            partnerRisk = "pr",
            ownerSettings = "ods",
            owner = "o.id",
            viewer = "v.id",
        )
    return withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT o.id AS owner_id, pu.id AS partner_id
                FROM unnest(?::uuid[]) AS o(id)
                JOIN user_profile_links upl
                  ON upl.user_id = o.id
                 AND upl.status = 'active'
                 AND upl.unlinked_at IS NULL
                JOIN users pu ON pu.id = upl.linked_user_id
                JOIN profiles pp ON pp.user_id = pu.id
                JOIN discovery_settings pds ON pds.user_id = pu.id
                JOIN discovery_settings ods ON ods.user_id = o.id
                LEFT JOIN account_risk_states pr ON pr.user_id = pu.id
                WHERE NOT EXISTS (
                    SELECT 1
                    FROM unnest(?::uuid[]) AS v(id)
                    WHERE NOT (
                        $shownToViewer
                    )
                )
                """.trimIndent(),
            ).use { statement ->
                statement.setArray(1, connection.createArrayOf("uuid", owners.toTypedArray()))
                statement.setArray(2, connection.createArrayOf("uuid", viewerIds.toTypedArray()))
                statement.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) put(rs.getObject("owner_id", UUID::class.java), rs.getObject("partner_id", UUID::class.java))
                    }
                }
            }
    }
}

/**
 * P-5 L8: of [targetUserIds], the ones an ended session's recap no longer lists for the couple
 * [partnerUserIds]: the deck's own rule (psyncInvalidTargets: Swipe's eligibility rule, a block either way,
 * a hide or a report by either partner) plus an unmatch (S2-1) with either partner.
 */
internal suspend fun DataSource.psyncRecapHiddenTargets(
    partnerUserIds: List<UUID>,
    targetUserIds: List<UUID>,
): Set<UUID> {
    val targets = targetUserIds.distinct()
    if (targets.isEmpty()) return emptySet()
    val partners = partnerUserIds.distinct()
    return withConnection { connection ->
        val invalid = connection.psyncInvalidTargets(partners, targets)
        val unmatched: Set<UUID> =
            if (partners.isEmpty()) {
                emptySet()
            } else {
                connection
                    .prepareStatement(
                        """
                        SELECT DISTINCT t.id
                        FROM unnest(?::uuid[]) AS t(id)
                        CROSS JOIN unnest(?::uuid[]) AS p(id)
                        WHERE EXISTS (
                            SELECT 1 FROM swipe_unmatches su
                            WHERE su.user_a = LEAST(p.id, t.id)
                              AND su.user_b = GREATEST(p.id, t.id)
                        )
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setArray(1, connection.createArrayOf("uuid", targets.toTypedArray()))
                        statement.setArray(2, connection.createArrayOf("uuid", partners.toTypedArray()))
                        statement.executeQuery().use { rs ->
                            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
                        }
                    }
            }
        invalid + unmatched
    }
}

private fun ResultSet.peekTagArray(column: String): List<String> {
    val values: List<Any?> = (getArray(column)?.array as? Array<*>)?.toList().orEmpty()
    return values
        .mapNotNull { (it as? String)?.trim()?.takeIf { tag -> tag.isNotEmpty() } }
        .distinct()
}
