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
 * so the claim can't be used to browse anyone else without leaving a view.
 */
fun interface RecentlyDealtLookup {
    suspend fun wasRecentlyDealt(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean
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
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, viewerUserId)
                    statement.setObject(2, targetUserId)
                    statement.setObject(3, viewerUserId)
                    statement.setObject(4, targetUserId)
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }
}
