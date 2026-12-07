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
 * True when [likerUserId]'s like on the viewer can still be answered (the shared answerable rule,
 * SwipeAnswerableLikeSql, and the two not matched) AND the viewer's Likes You reveals it (the Activity
 * feed's own rule: Free 1 row, Social 10, Select all; likeBackRevealedLikerIds).
 *
 * P-3b review (timing): on a capped plan the reveal set is read on EVERY call, before and whatever the like
 * check says, and the like check always runs, so opening a profile costs the same whether or not that
 * person liked the viewer (no timing oracle for a hidden liker). A full-reveal plan (Select) sees every
 * liker anyway and pays only the like check. Not cached across requests: a stale set could offer a Like
 * back the server then refuses.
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
        val policy = subscriptionService?.getPolicy(viewerUserId)
        // Null: everyone is revealed (no plans wired, or a full-reveal plan).
        val revealed = policy?.let { likeBackRevealedLikerIds(activityService, it, viewerUserId) }
        val answerable = dataSource.withConnection { connection -> connection.likeAnswerable(viewerUserId, likerUserId) }
        return answerable && (revealed == null || likerUserId in revealed)
    }
}

private fun Connection.likeAnswerable(
    viewerUserId: UUID,
    likerUserId: UUID,
): Boolean =
    prepareStatement(
        """
        WITH pair AS (SELECT ?::uuid AS viewer_id, ?::uuid AS liker_id)
        SELECT ${SwipeAnswerableLikeSql.answerableLikeExists(likerExpr = "pair.liker_id", likedExpr = "pair.viewer_id")}
           AND NOT EXISTS (
                   SELECT 1 FROM matches m
                   WHERE (m.user_a = pair.viewer_id AND m.user_b = pair.liker_id)
                      OR (m.user_a = pair.liker_id AND m.user_b = pair.viewer_id)
               )
        FROM pair
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.setObject(2, likerUserId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
