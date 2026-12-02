package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
import java.util.UUID
import javax.sql.DataSource

/**
 * Whether a [MatchSideEffect] still describes something true when it is delivered (S2-1). A side effect
 * claimed before an unmatch and delivered after it must not bring the match back (an Activity row, the
 * match conversation, the push), so [MatchSideEffectDelivery] skips an effect that is no longer live
 * and lets it be marked delivered.
 */
fun interface MatchSideEffectLiveness {
    suspend fun isLive(effect: MatchSideEffect): Boolean
}

class JdbcMatchSideEffectLiveness(
    private val dataSource: DataSource,
) : MatchSideEffectLiveness {
    override suspend fun isLive(effect: MatchSideEffect): Boolean =
        dataSource.withConnection { connection ->
            if (connection.isPairUnmatched(effect.actorUserId, effect.targetUserId)) return@withConnection false
            val matchId = effect.matchId
            if (effect.kind != MatchSideEffectKind.MATCH || matchId == null) return@withConnection true
            connection.matchRowExists(matchId)
        }
}

private fun java.sql.Connection.matchRowExists(matchId: UUID): Boolean =
    prepareStatement("SELECT EXISTS (SELECT 1 FROM matches WHERE id = ?)").use { statement ->
        statement.setObject(1, matchId)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
