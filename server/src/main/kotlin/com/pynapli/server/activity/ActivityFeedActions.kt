package com.pynapli.server.activity

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.ActivityFeedResponseDto
import java.util.UUID

internal class ActivityFeedActions(
    private val repository: ActivityRepository,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver?,
    private val blockRepository: BlockRepository?,
    private val riskPolicyService: RiskPolicyService?,
    private val subscriptionService: SubscriptionService?,
    private val cursorCodec: ActivityCursorCodec,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    private val mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
) {
    suspend fun listActivity(
        recipientUserId: UUID,
        limit: Int = ACTIVITY_DEFAULT_LIMIT,
        tabText: String? = null,
        cursorText: String? = null,
    ): ActivityFeedResponseDto {
        val normalizedLimit = limit.coerceIn(1, ACTIVITY_MAX_LIMIT)
        val tab = ActivityFeedTab.from(tabText)
        val cursorScopeHash = ActivityCursorCodec.scopeHash(recipientUserId, tab)
        val cursor =
            cursorText
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { token ->
                    try {
                        cursorCodec.decode(token, cursorScopeHash)
                    } catch (_: ActivityCursorException) {
                        throw ActivityException("INVALID_ACTIVITY_CURSOR")
                    }
                }
        val planPolicy = subscriptionService?.getPolicy(recipientUserId) ?: EntitlementPolicy.unrestricted()
        // Founder decision 2026-11-27: a Boost reveals the booster's whole Viewed Me (the Views tab)
        // from its start until 24 hours after it ends, whatever the plan. Only the reveal limit lifts:
        // which views exist (reciprocity, incognito, blocks, contact blocks, risk, 7 days) is unchanged.
        val policy =
            if (
                tab == ActivityFeedTab.VIEWS &&
                !planPolicy.fullActivityReveal &&
                subscriptionService?.boostUnlocksViewedMe(recipientUserId) == true
            ) {
                planPolicy.copy(activityRevealLimit = Int.MAX_VALUE)
            } else {
                planPolicy
            }
        val remainingReveal =
            if (policy.fullActivityReveal) {
                Int.MAX_VALUE
            } else {
                (policy.activityRevealLimit - (cursor?.seenCount ?: 0)).coerceAtLeast(0)
            }
        if (remainingReveal == 0) {
            return ActivityFeedResponseDto(
                items = emptyList(),
                nextCursor = null,
                entitlementTier = policy.tier,
                revealLimit = policy.activityRevealLimit,
                gatedCount = 0,
            )
        }

        val pageLimit = normalizedLimit.coerceAtMost(remainingReveal)
        // P-3b R3: a couple's "liked you together" card is ONE row (two like events), for the page and for
        // the capped reveal alike, so enough events are read for pageLimit rows of two, plus one.
        val fetchLimit = pageLimit * 2 + 1
        val events =
            repository.listActivity(
                ActivityFeedQuery(
                    recipientUserId = recipientUserId,
                    eventTypes = tab.eventTypes,
                    limit = fetchLimit,
                    cursor = cursor,
                ),
            )
        val blockedRelatedIds = blockRepository?.listBlockedRelatedUserIds(recipientUserId).orEmpty()
        val hiddenFromRecipient = contactBlockVisibility?.hiddenFrom(recipientUserId).orEmpty()
        val blockVisible =
            if (blockedRelatedIds.isEmpty() && hiddenFromRecipient.isEmpty()) {
                events
            } else {
                // Backstop: the SQL already leaves out anyone hiding from the recipient.
                events.filterNot { it.actorUserId in blockedRelatedIds || it.actorUserId in hiddenFromRecipient }
            }
        val visible =
            if (riskPolicyService == null) {
                blockVisible
            } else {
                buildList {
                    for (event in blockVisible) {
                        if (!riskPolicyService.shouldSuppressPassiveActivity(event.actorUserId)) {
                            add(event)
                        }
                    }
                }
            }
        // Fold first, then reveal rows (P-3b R3): a revealed couple card always carries both partners, and
        // the pair name never names someone blocked or hiding from the recipient.
        val folded = visible.foldPairLikeRows(blockedRelatedIds + hiddenFromRecipient)
        val revealedRows = mutableListOf<FoldedActivityRow>()
        var lastConsumedIndex = -1
        for (row in folded) {
            // A row that starts before the last event already consumed (inside a couple card's span) would
            // be skipped by the cursor, so it comes along while the reveal still allows it.
            val insideConsumedSpan = row.firstIndex < lastConsumedIndex && revealedRows.size < remainingReveal
            if (revealedRows.size >= pageLimit && !insideConsumedSpan) break
            revealedRows += row
            lastConsumedIndex = maxOf(lastConsumedIndex, row.lastIndex)
        }
        val seenCount = (cursor?.seenCount ?: 0) + revealedRows.size
        // More events past the ones consumed: in this read, or possibly beyond it when it was full.
        val hasMoreVisibleInFetchedPage = visible.size > lastConsumedIndex + 1 || events.size >= fetchLimit
        val canPageWithinReveal = policy.fullActivityReveal || seenCount < policy.activityRevealLimit
        val nextCursor =
            if (hasMoreVisibleInFetchedPage && canPageWithinReveal && lastConsumedIndex >= 0) {
                // Anchored past every event consumed, so a folded partner's like never comes back as a row.
                cursorCodec.encode(cursorScopeHash, visible[lastConsumedIndex].toCursorAnchor(seenCount))
            } else {
                null
            }
        val gatedCount =
            if (!policy.fullActivityReveal && nextCursor == null) {
                // As before: "more waiting" (at most one, counted in rows), never how many.
                if (folded.size > revealedRows.size) 1 else 0
            } else {
                0
            }
        val rows = revealedRows.map { it.record }
        val images = mediaImages.forAssetsOrOriginals(mediaAssetUrlResolver, rows.map { it.actorProfilePhotoMediaAssetId })
        return ActivityFeedResponseDto(
            items = rows.map { it.toDto(mediaAssetUrlResolver, images) },
            nextCursor = nextCursor,
            entitlementTier = policy.tier,
            revealLimit = if (policy.fullActivityReveal) null else policy.activityRevealLimit,
            gatedCount = gatedCount,
        )
    }
}

/**
 * A Psync couple who both liked the recipient produce two like events (each is a real like the
 * recipient can answer). Shown once: "Maya & Alex liked you together" on the first, the second
 * dropped. If the partner is blocked, gone, or their own like isn't in this read, the row stays an
 * ordinary single like. P-3b: the card stays one row whatever each like's state (so a capped reveal never
 * splits the couple), with the couple's Like back state (withCoupleLikeState).
 */
internal fun List<ActivityEventRecord>.foldPairLikes(blockedRelatedIds: Set<java.util.UUID>): List<ActivityEventRecord> =
    foldPairLikeRows(blockedRelatedIds).map { it.record }

/** One feed row and the positions of the events it stands for ([firstIndex] the row's own, [lastIndex] a folded partner's). */
internal data class FoldedActivityRow(
    val record: ActivityEventRecord,
    val firstIndex: Int,
    val lastIndex: Int,
)

/** [foldPairLikes], keeping which events each row consumed (for the reveal count and the cursor). */
internal fun List<ActivityEventRecord>.foldPairLikeRows(blockedRelatedIds: Set<java.util.UUID>): List<FoldedActivityRow> {
    val consumed = BooleanArray(size)
    val rows = mutableListOf<FoldedActivityRow>()
    for (index in indices) {
        if (consumed[index]) continue
        consumed[index] = true
        val event = this[index]
        val partner = event.pairUserId?.takeIf { it !in blockedRelatedIds && event.pairDisplayName != null }
        val session = event.pairSessionId
        val partnerIndex =
            if (partner == null || session == null) {
                -1
            } else {
                (index + 1 until size).firstOrNull { other ->
                    !consumed[other] &&
                        this[other].actorUserId == partner &&
                        this[other].pairSessionId == session
                } ?: -1
            }
        if (partnerIndex < 0) {
            rows += FoldedActivityRow(event.copy(pairUserId = null, pairDisplayName = null), index, index)
        } else {
            consumed[partnerIndex] = true
            rows += FoldedActivityRow(event.withCoupleLikeState(this[partnerIndex]), index, partnerIndex)
        }
    }
    return rows
}

/**
 * P-3b R4: a couple's card stands for both likes. It offers Like back while either partner's like can still
 * be answered (answering the card answers whoever can be, the other already matched or gone); otherwise it
 * reads as matched when either matched, or as lapsed.
 */
private fun ActivityEventRecord.withCoupleLikeState(partner: ActivityEventRecord): ActivityEventRecord {
    if (likeLive == null && partner.likeLive == null) return this
    val answerable = likeAnswerable == true || partner.likeAnswerable == true
    return copy(
        likeLive = answerable,
        likeMatched = !answerable && (likeMatched == true || partner.likeMatched == true),
    )
}
