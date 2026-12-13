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
    // MC-2 (M14): the target's linked partner exactly as the target's profile would show it to the blocker
    // (ProfileService.visibleLinkedPartnerUserId: the same rule that fills PublicProfileDto.linkedPartner), or
    // null. The default shows no partner, so "Also block" does nothing unless production wires the rule.
    private val visibleLinkedPartner: suspend (viewerUserId: UUID, targetUserId: UUID) -> UUID? = { _, _ -> null },
) {
    suspend fun blockUser(
        blockerUserId: UUID,
        targetUserIdText: String,
        reason: String?,
        alsoBlockLinkedPartner: Boolean = false,
    ): BlockSummaryDto {
        FeatureAccessPolicy.requireAlwaysFreeSafetyFeature(PynapliFeature.BlockUser)
        val targetUserId = targetUserIdText.toUuidOrThrow()
        if (targetUserId == blockerUserId) throw SafetyException("BLOCK_SELF_FORBIDDEN")

        val cleanedReason =
            reason?.trim()?.takeIf { it.isNotEmpty() }?.also {
                if (it.length > MAX_REASON_LENGTH) throw SafetyException("BLOCK_REASON_TOO_LONG")
            }

        // Read before the main block: once it exists the target's profile (and so its partner) is hidden.
        // A partner the blocker can't see is dropped here, so the answer below is the same as with no partner.
        val partnerUserId =
            if (alsoBlockLinkedPartner) visibleLinkedPartnerOrNull(blockerUserId, targetUserId) else null
        val record = repository.blockWithLinkedPartner(blockerUserId, targetUserId, cleanedReason, partnerUserId)
        if (record.severedPartnerLink) {
            runCatching { onPartnerUnlinked(listOfNotNull(blockerUserId, targetUserId, partnerUserId)) }
        }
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

    // Fails closed: an error reads as "no visible partner". Never the blocker (their own partner's profile names
    // them as the partner) and never the target.
    private suspend fun visibleLinkedPartnerOrNull(
        blockerUserId: UUID,
        targetUserId: UUID,
    ): UUID? {
        val partnerUserId =
            try {
                visibleLinkedPartner(blockerUserId, targetUserId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        return partnerUserId?.takeIf { it != blockerUserId && it != targetUserId }
    }

    private fun String.toUuidOrThrow(): UUID = runCatching { UUID.fromString(this) }.getOrElse { throw SafetyException("INVALID_BLOCK_TARGET") }

    companion object {
        private const val MAX_REASON_LENGTH = 500
    }
}

class SafetyException(
    val code: String,
) : RuntimeException(code)
