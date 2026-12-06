package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.db.withConnection
import com.pynapli.server.subscriptions.SubscriptionService
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * P-3b R6: whether a profile offers "Like back" to its viewer, so the Grid (and every profile surface)
 * can answer a like without the viewer going through Activity. Server-computed, never guessed by the app.
 */
fun interface LikeBackOfferLookup {
    suspend fun likeBackOffered(
        viewerUserId: UUID,
        likerUserId: UUID,
    ): Boolean
}

/**
 * True when [likerUserId]'s like on the viewer can still be answered (live: not rewound or retired, inside
 * its Travel 24-hour tail; the two not matched and never unmatched) AND the viewer's Likes You reveals it
 * (likeBackRevealsLiker, the Activity feed's own rule: Free 1 row, Social 10, Select all). The cheap like
 * check runs first; the feed is read only for a real liker on a capped plan (an accepted residual: that
 * read is a few milliseconds the open of a non-liker's profile does not pay).
 */
class JdbcLikeBackOfferLookup(
    private val dataSource: DataSource,
    private val activityService: ActivityService?,
    private val subscriptionService: SubscriptionService?,
) : LikeBackOfferLookup {
    override suspend fun likeBackOffered(
        viewerUserId: UUID,
        likerUserId: UUID,
    ): Boolean {
        if (viewerUserId == likerUserId) return false
        if (!dataSource.withConnection { connection -> connection.likeAnswerable(viewerUserId, likerUserId) }) return false
        val policy = subscriptionService?.getPolicy(viewerUserId) ?: return true
        return likeBackRevealsLiker(activityService, policy, viewerUserId, likerUserId)
    }
}

private fun Connection.likeAnswerable(
    viewerUserId: UUID,
    likerUserId: UUID,
): Boolean =
    prepareStatement(
        """
        WITH pair AS (SELECT ?::uuid AS viewer_id, ?::uuid AS liker_id)
        SELECT ${SwipeLiveLikeSql.liveLikeExists(likerExpr = "pair.liker_id", likedExpr = "pair.viewer_id")}
           AND NOT EXISTS (
                   SELECT 1 FROM matches m
                   WHERE (m.user_a = pair.viewer_id AND m.user_b = pair.liker_id)
                      OR (m.user_a = pair.liker_id AND m.user_b = pair.viewer_id)
               )
           AND NOT EXISTS (
                   SELECT 1 FROM swipe_unmatches u
                   WHERE u.user_a = LEAST(pair.viewer_id, pair.liker_id)
                     AND u.user_b = GREATEST(pair.viewer_id, pair.liker_id)
               )
        FROM pair
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, likerUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
