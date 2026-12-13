package com.pynapli.server.safety

import com.pynapli.shared.monetization.FeatureAccessPolicy
import com.pynapli.shared.monetization.PynapliFeature
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.BlocksListDto
import java.util.UUID

class BlockService(
    private val repository: BlockRepository,
    // SEC-7 (#4): a block that ended a partner link runs the same follow-up as Unlink (both people's plans
    // re-read, a Travel row neither plan still holds ended). Best effort, as for Unlink.
    private val onPartnerUnlinked: suspend (Collection<UUID>) -> Unit = {},
) {
    suspend fun blockUser(
        blockerUserId: UUID,
        targetUserIdText: String,
        reason: String?,
    ): BlockSummaryDto {
        FeatureAccessPolicy.requireAlwaysFreeSafetyFeature(PynapliFeature.BlockUser)
        val targetUserId = targetUserIdText.toUuidOrThrow()
        if (targetUserId == blockerUserId) throw SafetyException("BLOCK_SELF_FORBIDDEN")

        val cleanedReason =
            reason?.trim()?.takeIf { it.isNotEmpty() }?.also {
                if (it.length > MAX_REASON_LENGTH) throw SafetyException("BLOCK_REASON_TOO_LONG")
            }

        val record = repository.block(blockerUserId, targetUserId, cleanedReason)
        if (record.severedPartnerLink) runCatching { onPartnerUnlinked(listOf(blockerUserId, targetUserId)) }
        return BlockSummaryDto(
            blockedUserId = record.blockedUserId.toString(),
            blockedDisplayName = null,
            reason = record.reason,
            createdAt = record.createdAt.toString(),
        )
    }

    suspend fun unblockUser(
        blockerUserId: UUID,
        targetUserIdText: String,
    ): Boolean {
        FeatureAccessPolicy.requireAlwaysFreeSafetyFeature(PynapliFeature.UnblockUser)
        val targetUserId = targetUserIdText.toUuidOrThrow()
        if (targetUserId == blockerUserId) throw SafetyException("BLOCK_SELF_FORBIDDEN")
        return repository.unblock(blockerUserId, targetUserId)
    }

    /**
     * SEC-5 (#45): one page, newest first: [limit] clamped server-side (default 50, at most 100), and
     * `nextCursor` while more remain. A client that ignores the cursor sees the newest page.
     */
    suspend fun listBlocks(
        blockerUserId: UUID,
        cursorText: String? = null,
        limit: Int? = null,
    ): BlocksListDto {
        FeatureAccessPolicy.requireAlwaysFreeSafetyFeature(PynapliFeature.ListBlocks)
        val after = SafetyListCursor.decodeOrNull(cursorText)
        val pageSize = safetyListPageSize(limit)
        // One extra row says whether another page exists.
        val rows = repository.listBlocksPage(blockerUserId, after, pageSize + 1)
        val page = rows.take(pageSize)
        return BlocksListDto(
            nextCursor = if (rows.size > pageSize) page.last().let { SafetyListCursor(it.createdAt, it.blockedUserId).encode() } else null,
            blocks =
                page.map { record ->
                    BlockSummaryDto(
                        blockedUserId = record.blockedUserId.toString(),
                        blockedDisplayName = record.blockedDisplayName,
                        reason = record.reason,
                        createdAt = record.createdAt.toString(),
                    )
                },
        )
    }

    private fun String.toUuidOrThrow(): UUID = runCatching { UUID.fromString(this) }.getOrElse { throw SafetyException("INVALID_BLOCK_TARGET") }

    companion object {
        private const val MAX_REASON_LENGTH = 500
    }
}

class SafetyException(
    val code: String,
) : RuntimeException(code)
