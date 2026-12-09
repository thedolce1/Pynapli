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
        // AC-2 (A1): the reveal cap is a Likes You / Viewed Me paywall only. Requests (album requests, partner,
        // Psync and Tonight invites) and Matches are never gated (ACTIVITY_SPEC "Bad gating").
        val boostUnlocksViews =
            tab == ActivityFeedTab.VIEWS &&
                !planPolicy.fullActivityReveal &&
                subscriptionService?.boostUnlocksViewedMe(recipientUserId) == true
        val policy =
            if (tab.interestEventTypes.isEmpty() || boostUnlocksViews) {
                planPolicy.copy(activityRevealLimit = Int.MAX_VALUE)
            } else {
                planPolicy
            }
        val blockedRelatedIds = blockRepository?.listBlockedRelatedUserIds(recipientUserId).orEmpty()
        val hiddenFromRecipient = contactBlockVisibility?.hiddenFrom(recipientUserId).orEmpty()
        // AC-2 (A2): on a capped plan the revealed rows are the newest N interest rows of the tab COUNTING the
        // ones the recipient dismissed, so dismissing a revealed row never reveals the next liker or viewer.
        // Recomputed on every page (it never depends on the cursor); null when nothing is capped.
        val revealWindow =
            if (policy.fullActivityReveal) {
                null
            } else {
                revealWindowEventIds(recipientUserId, tab, policy.activityRevealLimit, blockedRelatedIds + hiddenFromRecipient)
            }

        // A capped Flirts or Views page never shows more than the window, so it reads no more than that
        // (2N+1 events still reach the first gated row). All mixes in rows that always show.
        val pageLimit =
            if (revealWindow != null && tab != ActivityFeedTab.ALL) {
                normalizedLimit.coerceAtMost(policy.activityRevealLimit.coerceAtLeast(1))
            } else {
                normalizedLimit
            }
        // P-3b R3: a couple's "liked you together" card is ONE row (two like events), for the page and for
        // the capped reveal alike, so enough events are read for pageLimit rows of two, plus one. Folded partners
        // carried from an earlier page are read again and dropped, so the read grows by their count: otherwise a
        // read holding only carried partners would end the feed early.
        val carriedConsumed = cursor?.consumedEventIds.orEmpty()
        val fetchLimit = pageLimit * 2 + 1 + carriedConsumed.size
        val events =
            repository.listActivity(
                ActivityFeedQuery(
                    recipientUserId = recipientUserId,
                    eventTypes = tab.eventTypes,
                    limit = fetchLimit,
                    cursor = cursor,
                ),
            )
        // A couple card's folded partner already shown on an earlier page never comes back as its own row.
        val unconsumed = if (carriedConsumed.isEmpty()) events else events.filterNot { it.eventId in carriedConsumed }
        val blockVisible =
            if (blockedRelatedIds.isEmpty() && hiddenFromRecipient.isEmpty()) {
                unconsumed
            } else {
                // Backstop: the SQL already leaves out anyone hiding from the recipient.
                unconsumed.filterNot { it.actorUserId in blockedRelatedIds || it.actorUserId in hiddenFromRecipient }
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
        // AC-2: an interest row (like, flirt, view) is shown only inside the reveal window, every event it
        // stands for included (a couple card never names a partner past the window). Other rows always show.
        val shown =
            if (revealWindow == null) {
                folded
            } else {
                folded.filter { row ->
                    row.record.type !in tab.interestEventTypes ||
                        (visible[row.firstIndex].eventId in revealWindow && visible[row.lastIndex].eventId in revealWindow)
                }
            }
        val gatedInRead = shown.size < folded.size
        // A page is never more than pageLimit rows. Rows are taken in order, so every event before the first
        // row left out is consumed (a taken row's own event, a taken couple card's folded partner, or a gated row).
        val revealedRows = shown.take(pageLimit)
        val firstLeftOut = shown.getOrNull(revealedRows.size)
        val anchorIndex =
            when {
                revealedRows.isEmpty() -> -1
                firstLeftOut != null -> firstLeftOut.firstIndex - 1
                else -> visible.lastIndex
            }
        val seenCount = (cursor?.seenCount ?: 0) + revealedRows.size
        // More rows past the ones taken: in this read, or possibly beyond it when it was full.
        val hasMoreVisibleInFetchedPage = firstLeftOut != null || events.size >= fetchLimit
        // On Flirts or Views every row is an interest row and the window is the newest rows, so once a gated
        // row was read and nothing shown is left over, nothing further down can be revealed. All mixes in
        // rows that always show, so it keeps paging.
        val canPageWithinReveal =
            revealWindow == null || tab == ActivityFeedTab.ALL || !gatedInRead || firstLeftOut != null
        val nextCursor =
            if (hasMoreVisibleInFetchedPage && canPageWithinReveal && anchorIndex >= 0) {
                // Anchored at the last event of the consumed prefix, so a row between a couple card and its
                // folded partner is served next, and the folded partners past the anchor travel with the
                // cursor so they never come back as rows of their own.
                val anchorEvent = visible[anchorIndex]
                val anchorRawIndex = events.indexOfFirst { it.eventId == anchorEvent.eventId }
                val stillAhead =
                    carriedConsumed.filter { id ->
                        val rawIndex = events.indexOfFirst { it.eventId == id }
                        rawIndex < 0 || rawIndex > anchorRawIndex
                    }
                val foldedAhead = revealedRows.filter { it.lastIndex > anchorIndex }.map { visible[it.lastIndex].eventId }
                val consumedAhead = (foldedAhead + stillAhead).distinct().take(ACTIVITY_MAX_LIMIT).toSet()
                cursorCodec.encode(cursorScopeHash, anchorEvent.toCursorAnchor(seenCount, consumedAhead))
            } else {
                null
            }
        // "More waiting" (at most one), never how many: a gated interest row was read. Flirts and Views say it
        // on their last page; All says it on the page that read it.
        val gatedCount = if (gatedInRead && (nextCursor == null || tab == ActivityFeedTab.ALL)) 1 else 0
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

    /**
     * AC-2 (A2): the events a capped plan reveals on [tab]: the newest [revealLimit] rows of its interest types
     * (ActivityFeedTab.interestEventTypes) with the feed's own filters and couple fold, dismissed rows
     * included. A dismissed row keeps its slot, so dismissing never pulls the next person into view.
     */
    private suspend fun revealWindowEventIds(
        recipientUserId: UUID,
        tab: ActivityFeedTab,
        revealLimit: Int,
        blockedOrHidden: Set<UUID>,
    ): Set<UUID> {
        if (revealLimit <= 0) return emptySet()
        val events =
            repository
                .listActivity(
                    ActivityFeedQuery(
                        recipientUserId = recipientUserId,
                        eventTypes = tab.interestEventTypes,
                        limit = revealLimit * 2 + 1,
                        cursor = null,
                        includeDismissed = true,
                    ),
                ).filterNot { it.actorUserId in blockedOrHidden }
        return events
            .foldPairLikeRows(blockedOrHidden)
            .take(revealLimit)
            .flatMapTo(HashSet()) { row -> listOf(events[row.firstIndex].eventId, events[row.lastIndex].eventId) }
    }
}

/**
 * A Psync couple who both liked the recipient produce two like events (each is a real like the
 * recipient can answer). Shown once: "Maya & Alex liked you together" on the first, the second
 * dropped. If the partner is blocked, gone, or their own like isn't in this read, the row stays an
 * ordinary single like. P-3b: the card stays one row whatever each like's state (so a capped reveal never
 * splits the couple), with the couple's Like back state (withCoupleLikeState).
 */
internal fun List<ActivityEventRecord>.foldPairLikes(blockedRelatedIds: Set<java.util.UUID>): List<ActivityEventRecord> = foldPairLikeRows(blockedRelatedIds).map { it.record }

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
