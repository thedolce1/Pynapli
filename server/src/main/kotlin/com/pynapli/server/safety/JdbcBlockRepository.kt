package com.pynapli.server.safety

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import com.pynapli.server.profilelink.endPendingLinkInvitesBetween
import com.pynapli.server.profilelink.lockActiveLinksOfAndBetween
import com.pynapli.server.profilelink.lockPendingLinkInvitesBetween
import com.pynapli.server.profilelink.severActiveLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

class JdbcBlockRepository(
    private val dataSource: DataSource,
) : BlockRepository {
    override suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // SEC-7 (#4, #8), in the block's own transaction: blocking your linked partner ends the link
                // the way Unlink does (Psync, Tonight together, partner chat invites, couple credit; the
                // safety share and venue sharing follow the link), and any pending partner invite between
                // the pair ends. Nothing about either is told to the blocked person.
                // Invites first: an accept in flight holds the invite row, so this waits for it; if the accept
                // won, the sever below (a later statement) sees the fresh link and ends it too.
                blockAndSever(blockerUserId, blockedUserId, reason, blockIdFactory)
            }
        }

    override suspend fun blockWithLinkedPartner(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        linkedPartnerUserId: UUID?,
    ): BlockRecord =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val partner = linkedPartnerUserId?.takeIf { it != blockerUserId && it != blockedUserId }
                // MC-2 (M14): the second block only while the target and that partner are still linked. That link is
                // locked BEFORE the first blockAndSever (whose severActiveLink locks the blocker's own link rows FOR
                // UPDATE), in one id-ordered statement with the blocker's rows: two couples blocking each other with
                // the flag at once otherwise each hold their own link and wait on the other's (40P01). The lock is
                // held to commit, so an unlink in flight is waited for and none can start before the second row.
                // Pending invites between the pair end first, as in block(): the same invites-then-links order as a
                // plain block running against this one (blockAndSever repeats it as a no-op).
                endPendingLinkInvitesBetween(blockerUserId, blockedUserId)
                // The blocker–partner invites too, locked but left pending: they end only if the second block happens.
                if (partner != null) lockPendingLinkInvitesBetween(blockerUserId, partner)
                val partnerStillLinked = partner != null && lockActiveLinksOfAndBetween(blockerUserId, blockedUserId, partner)
                val record = blockAndSever(blockerUserId, blockedUserId, reason, UUID::randomUUID)
                // BlockService already dropped a partner the blocker can't see; the same SEC-7 path as the main row,
                // so it ends a link only if it is the blocker's own.
                if (partner != null && partnerStillLinked) {
                    val second = blockAndSever(blockerUserId, partner, reason, UUID::randomUUID)
                    record.copy(severedPartnerLink = record.severedPartnerLink || second.severedPartnerLink)
                } else {
                    record
                }
            }
        }

    private fun java.sql.Connection.blockAndSever(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord {
        endPendingLinkInvitesBetween(blockerUserId, blockedUserId)
        val severed = severActiveLink(blockerUserId, onlyWithPartnerUserId = blockedUserId) != null
        return insertBlock(blockerUserId, blockedUserId, reason, blockIdFactory).copy(severedPartnerLink = severed)
    }

    private fun java.sql.Connection.insertBlock(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord =
        prepareStatement(
            """
            INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (blocker_user_id, blocked_user_id) DO UPDATE
            SET reason = COALESCE(EXCLUDED.reason, user_blocks.reason),
                -- RT-5 D4: an explicit block of a returning account makes a carried block an
                -- ordinary one, visible in the Blocked list and undoable.
                carried = false
            RETURNING id, blocker_user_id, blocked_user_id, reason, created_at
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, blockIdFactory())
            statement.setObject(2, blockerUserId)
            statement.setObject(3, blockedUserId)
            statement.setString(4, reason)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.toBlockRecord()
            }
        }

    override suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    DELETE FROM user_blocks
                    WHERE blocker_user_id = ?
                      AND blocked_user_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, blockerUserId)
                    statement.setObject(2, blockedUserId)
                    statement.executeUpdate() > 0
                }
        }

    override suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord> = listBlocksPage(blockerUserId, after = null, limit = Int.MAX_VALUE)

    override suspend fun listBlocksPage(
        blockerUserId: UUID,
        after: SafetyListCursor?,
        limit: Int,
    ): List<BlockSummaryRecord> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT b.blocked_user_id,
                           p.display_name,
                           b.reason,
                           b.created_at
                    FROM user_blocks b
                    LEFT JOIN profiles p ON p.user_id = b.blocked_user_id
                    WHERE b.blocker_user_id = ?
                      -- RT-5 D4: a block carried onto a returning account would reveal the new account.
                      AND NOT b.carried
                      -- SEC-5 (#45): keyset paging, newest first.
                      AND (
                          ?::timestamptz IS NULL
                          OR b.created_at < ?::timestamptz
                          OR (b.created_at = ?::timestamptz AND b.blocked_user_id > ?::uuid)
                      )
                    ORDER BY b.created_at DESC, b.blocked_user_id ASC
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, blockerUserId)
                    val at = after?.let { java.sql.Timestamp.from(it.createdAt) }
                    statement.setTimestamp(2, at)
                    statement.setTimestamp(3, at)
                    statement.setTimestamp(4, at)
                    if (after == null) statement.setNull(5, java.sql.Types.OTHER) else statement.setObject(5, after.userId)
                    statement.setInt(6, limit)
                    statement.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    BlockSummaryRecord(
                                        blockedUserId = rs.getObject("blocked_user_id", UUID::class.java),
                                        blockedDisplayName = rs.getString("display_name"),
                                        reason = rs.getString("reason"),
                                        createdAt = rs.getTimestamp("created_at").toInstant(),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    override suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (userIdA == userIdB) return@withContext false
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM user_blocks
                            WHERE (blocker_user_id = ? AND blocked_user_id = ?)
                               OR (blocker_user_id = ? AND blocked_user_id = ?)
                        )
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userIdA)
                        statement.setObject(2, userIdB)
                        statement.setObject(3, userIdB)
                        statement.setObject(4, userIdA)
                        statement.executeQuery().use { rs ->
                            rs.next()
                            rs.getBoolean(1)
                        }
                    }
            }
        }

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT blocked_user_id AS related_id FROM user_blocks WHERE blocker_user_id = ?
                    UNION
                    SELECT blocker_user_id AS related_id FROM user_blocks WHERE blocked_user_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs ->
                        buildSet {
                            while (rs.next()) {
                                add(rs.getObject("related_id", UUID::class.java))
                            }
                        }
                    }
                }
        }

    override suspend fun listUsersBlockedAmong(userIds: Collection<UUID>): Set<UUID> {
        val ids = userIds.distinct()
        if (ids.size < 2) return emptySet()
        return dataSource.withConnection { connection ->
            val members = connection.createArrayOf("uuid", ids.toTypedArray())
            connection
                .prepareStatement(
                    """
                    SELECT blocker_user_id, blocked_user_id
                    FROM user_blocks
                    WHERE blocker_user_id = ANY(?)
                      AND blocked_user_id = ANY(?)
                      AND blocker_user_id <> blocked_user_id
                    """.trimIndent(),
                ).use { statement ->
                    statement.setArray(1, members)
                    statement.setArray(2, members)
                    statement.executeQuery().use { rs ->
                        buildSet {
                            while (rs.next()) {
                                add(rs.getObject("blocker_user_id", UUID::class.java))
                                add(rs.getObject("blocked_user_id", UUID::class.java))
                            }
                        }
                    }
                }
        }
    }

    private fun ResultSet.toBlockRecord(): BlockRecord =
        BlockRecord(
            id = getObject("id", UUID::class.java),
            blockerUserId = getObject("blocker_user_id", UUID::class.java),
            blockedUserId = getObject("blocked_user_id", UUID::class.java),
            reason = getString("reason"),
            createdAt = getTimestamp("created_at").toInstant(),
        )
}
