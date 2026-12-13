package com.pynapli.server.safety

import java.time.Instant
import java.util.UUID

interface BlockRepository {
    suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID = UUID::randomUUID,
    ): BlockRecord

    /**
     * MC-2 (M14): blocks [blockedUserId] and, when [linkedPartnerUserId] is given (a partner the blocker can see, as
     * BlockService resolved it), that partner too, as a second ordinary block, but only while the two are still
     * linked. Returns the main block. The default runs two plain blocks (fakes); the JDBC repository does it in one
     * transaction.
     */
    suspend fun blockWithLinkedPartner(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        linkedPartnerUserId: UUID?,
    ): BlockRecord {
        val record = block(blockerUserId, blockedUserId, reason)
        if (linkedPartnerUserId == null || linkedPartnerUserId == blockerUserId || linkedPartnerUserId == blockedUserId) return record
        val second = block(blockerUserId, linkedPartnerUserId, reason)
        return record.copy(severedPartnerLink = record.severedPartnerLink || second.severedPartnerLink)
    }

    suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean

    suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord>

    /**
     * SEC-5 (#45): up to [limit] blocks after [after], newest first. The default pages [listBlocks] in
     * memory (fakes); the JDBC repository reads only the page.
     */
    suspend fun listBlocksPage(
        blockerUserId: UUID,
        after: SafetyListCursor?,
        limit: Int,
    ): List<BlockSummaryRecord> =
        listBlocks(blockerUserId)
            .sortedWith(compareByDescending<BlockSummaryRecord> { it.createdAt }.thenBy { it.blockedUserId })
            .filter { after.admits(it.createdAt, it.blockedUserId) }
            .take(limit)

    suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean

    suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID>

    /**
     * MC-1 (M6): which of [userIds] have a block, either way, with another of [userIds] (a conversation's members:
     * the inbox rule closes it for each of them). The default asks per user (fakes); the JDBC repository answers
     * in one query.
     */
    suspend fun listUsersBlockedAmong(userIds: Collection<UUID>): Set<UUID> {
        val ids = userIds.toSet()
        if (ids.size < 2) return emptySet()
        return ids.filterTo(mutableSetOf()) { userId -> listBlockedRelatedUserIds(userId).any { it != userId && it in ids } }
    }
}

data class BlockRecord(
    val id: UUID,
    val blockerUserId: UUID,
    val blockedUserId: UUID,
    val reason: String?,
    val createdAt: Instant,
    // SEC-7 (#4): the block ended the blocker's partner link with the blocked person.
    val severedPartnerLink: Boolean = false,
)

data class BlockSummaryRecord(
    val blockedUserId: UUID,
    val blockedDisplayName: String?,
    val reason: String?,
    val createdAt: Instant,
)
