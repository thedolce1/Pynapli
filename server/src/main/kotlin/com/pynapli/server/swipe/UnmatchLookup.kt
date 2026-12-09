package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
import java.util.UUID
import javax.sql.DataSource

/**
 * Who a member has unmatched, or been unmatched by (S2-1). Read by the messaging guard, which hides
 * and closes a conversation with an unmatched person exactly as it does with a blocked one. It never
 * reaches the Grid: an unmatch is lighter than a block.
 */
interface UnmatchLookup {
    suspend fun unmatchedWith(userId: UUID): Set<UUID>

    suspend fun isUnmatched(
        userA: UUID,
        userB: UUID,
    ): Boolean = userB in unmatchedWith(userA)
}

class JdbcUnmatchLookup(
    private val dataSource: DataSource,
) : UnmatchLookup {
    override suspend fun unmatchedWith(userId: UUID): Set<UUID> = dataSource.withConnection { connection -> connection.listUnmatchedUserIds(userId) }

    override suspend fun isUnmatched(
        userA: UUID,
        userB: UUID,
    ): Boolean {
        if (userA == userB) return false
        return dataSource.withConnection { connection -> connection.isPairUnmatched(userA, userB) }
    }
}

/**
 * Viewed Me from Swipe (founder decision 2026-12-01): a profile opened from Swipe is not a visit. The
 * client says where the open came from, and the server believes "from Swipe" only for someone actually
 * dealt to the viewer in the last 24 hours (or the linked partner whose mini was on that card as dealt),
 * so the claim can't be used to browse anyone else without leaving a view. AC-3: a Psync deck is a swipe
 * deck too, so a card of a Psync session the viewer takes part in (or its partner mini) counts as dealt
 * for [wasRecentlyDealt] only; [recentlyDealtAmong] stays the solo Swipe watch scope (Psync presence has its
 * own, stricter lookup, PsyncPresenceWatchLookup).
 */
fun interface RecentlyDealtLookup {
    suspend fun wasRecentlyDealt(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean

    /**
     * The members of [targetUserIds] [wasRecentlyDealt] to [viewerUserId], in one read: who a Swipe
     * presence watch may follow live (S2-7 review). JDBC is one query and also leaves out unmatched
     * pairs (S2-7 second review: an unmatched card's owner, its partner mini, or a shown partner the
     * viewer unmatched), which [wasRecentlyDealt] (Viewed Me from Swipe) keeps. The default asks one
     * at a time and does not know about unmatches.
     */
    suspend fun recentlyDealtAmong(
        viewerUserId: UUID,
        targetUserIds: Collection<UUID>,
    ): Set<UUID> = targetUserIds.filterTo(mutableSetOf()) { wasRecentlyDealt(viewerUserId, it) }
}

class JdbcRecentlyDealtLookup(
    private val dataSource: DataSource,
) : RecentlyDealtLookup {
    override suspend fun wasRecentlyDealt(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM swipe_deck_cards c
                        WHERE c.viewer_user_id = ?
                          AND c.target_user_id = ?
                          AND c.dealt_at > now() - INTERVAL '24 hours'
                    )
                    OR EXISTS (
                        -- The partner mini actually shown on a dealt card (V144), after the owner's
                        -- partner visibility, hides, blocks and contact blocks: never a partner the
                        -- viewer wasn't shown.
                        SELECT 1
                        FROM swipe_deck_cards c
                        WHERE c.viewer_user_id = ?
                          AND c.shown_partner_user_id = ?
                          AND c.dealt_at > now() - INTERVAL '24 hours'
                    )
                    OR EXISTS (
                        -- AC-3: a card (or the partner mini on it) of a Psync session the viewer takes part in,
                        -- dealt in the last 24 hours: Psync is a swipe deck, so its opens are not visits either
                        -- (V163 indexes both the target and the partner mini).
                        SELECT 1
                        FROM psync_session_participants me
                        JOIN psync_session_cards c ON c.session_id = me.session_id
                        WHERE me.user_id = ?
                          AND (c.target_user_id = ? OR c.card_snapshot -> 'linkedPartner' ->> 'userId' = ?)
                          AND c.dealt_at > now() - INTERVAL '24 hours'
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, viewerUserId)
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, viewerUserId)
                    statement.setObject(4, targetUserId)
                    statement.setObject(5, viewerUserId)
                    statement.setObject(6, targetUserId)
                    statement.setString(7, targetUserId.toString())
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }

    override suspend fun recentlyDealtAmong(
        viewerUserId: UUID,
        targetUserIds: Collection<UUID>,
    ): Set<UUID> {
        val asked = targetUserIds.distinct()
        if (asked.isEmpty()) return emptySet()
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    -- wasRecentlyDealt's rule and window, for a whole watch at once; each half uses its
                    -- own index (V44 viewer/target, V144 viewer/shown partner). Minus unmatched pairs
                    -- (S2-7 second review): a card whose owner the viewer unmatched, or was unmatched
                    -- by, is over, so neither its owner nor the partner mini shown on it stays live,
                    -- and nor does a shown partner the viewer unmatched themselves.
                    SELECT c.target_user_id
                    FROM swipe_deck_cards c
                    WHERE c.viewer_user_id = ?
                      AND c.target_user_id = ANY(?::uuid[])
                      AND c.dealt_at > now() - INTERVAL '24 hours'
                      AND NOT EXISTS (
                          SELECT 1 FROM swipe_unmatches su
                          WHERE su.user_a = LEAST(c.viewer_user_id, c.target_user_id)
                            AND su.user_b = GREATEST(c.viewer_user_id, c.target_user_id)
                      )
                    UNION
                    SELECT c.shown_partner_user_id
                    FROM swipe_deck_cards c
                    WHERE c.viewer_user_id = ?
                      AND c.shown_partner_user_id = ANY(?::uuid[])
                      AND c.dealt_at > now() - INTERVAL '24 hours'
                      AND NOT EXISTS (
                          SELECT 1 FROM swipe_unmatches su
                          WHERE (su.user_a = LEAST(c.viewer_user_id, c.target_user_id)
                                 AND su.user_b = GREATEST(c.viewer_user_id, c.target_user_id))
                             OR (su.user_a = LEAST(c.viewer_user_id, c.shown_partner_user_id)
                                 AND su.user_b = GREATEST(c.viewer_user_id, c.shown_partner_user_id))
                      )
                    """.trimIndent(),
                ).use { statement ->
                    val ids = connection.createArrayOf("uuid", asked.toTypedArray())
                    statement.setObject(1, viewerUserId)
                    statement.setArray(2, ids)
                    statement.setObject(3, viewerUserId)
                    statement.setArray(4, ids)
                    statement.executeQuery().use { rs ->
                        val dealt = mutableSetOf<UUID>()
                        while (rs.next()) dealt += rs.getObject(1, UUID::class.java)
                        dealt
                    }
                }
        }
    }
}
