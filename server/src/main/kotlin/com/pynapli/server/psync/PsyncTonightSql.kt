package com.pynapli.server.psync

import com.pynapli.server.db.withConnection
import com.pynapli.server.tonight.TonightBadgeSql
import java.util.UUID
import javax.sql.DataSource

/**
 * Of [targetUserIds], those with a Playing tonight pill (TonightBadgeSql) that all of [viewers] may see:
 * a verified-only session needs every viewer photo-verified, as when the Psync deck was dealt.
 */
internal suspend fun DataSource.psyncLiveTonightTargets(
    viewers: List<UUID>,
    targetUserIds: List<UUID>,
): Set<UUID> {
    if (viewers.isEmpty() || targetUserIds.isEmpty()) return emptySet()
    val allViewersVerified =
        viewers.indices.joinToString(separator = " AND ", prefix = "(", postfix = ")") { index ->
            TonightBadgeSql.viewerFacePhotoVerified("ptn_viewer$index")
        }
    val live = TonightBadgeSql.liveSessionVisible(userId = "pc.user_id", tag = "ptn", viewerVerified = allViewersVerified)
    val sql = "SELECT pc.user_id FROM unnest(?::uuid[]) AS pc(user_id) WHERE $live"
    return withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setArray(1, connection.createArrayOf("uuid", targetUserIds.toTypedArray()))
            viewers.forEachIndexed { index, viewer -> statement.setObject(index + 2, viewer) }
            statement.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getObject("user_id", UUID::class.java)) }
            }
        }
    }
}
