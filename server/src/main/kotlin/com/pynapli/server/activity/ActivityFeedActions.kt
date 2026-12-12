package com.pynapli.server.activity

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceVisibility
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.ActivityFeedResponseDto
import kotlinx.coroutines.CancellationException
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
    // AC-8 (A21): the online dot on rows and tiles, through the Grid's presence gate. Both or nobody shows online.
    private val presenceService: PresenceService? = null,
    private val presenceVisibility: PresenceVisibility? = null,
    // SEC-5 review: a row's dot only for an actor the recipient may follow (reach, a visible tie, a favorite);
    // anyone else's presence is unknown. Null: no scope (unit tests); production supplies it.
    private val presenceFollowScope: com.pynapli.server.presence.GridPresenceWatchScope? = null,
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
        // AC-2 badges (A5): the tab watermark is the database clock, read once before any row is read,
        // never a stored row's time (that would time gated, blocked and hidden actors). A row not on this page arrived
        // after it, so it has a later time and stays unseen when the member echoes it back; the next open marks it. First page only.
        val seenThrough = if (cursor == null) repository.databaseNow() else null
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
        // AC-2 (A2): on a capped plan the revealed rows are the newest N interest rows of the tab COUNTING every
        // row the recipient themself removed (dismissed, unmatched, an actor they blocked or hid), so no action of
        // theirs ever reveals the next liker or viewer. Recomputed on every page (it never depends on the
        // cursor); null when nothing is capped. Like back reads this same feed, so it follows the same window.
        val revealWindow =
            if (policy.fullActivityReveal) {
                null
            } else {
                readRevealWindow(recipientUserId, tab, policy.activityRevealLimit)
            }

        // A capped Flirts or Views page never shows more than the window, so it reads no more than that.
        // All mixes in rows that always show.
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
                    // A gated interest row is never read, so a page never anchors on one, never counts one and
                    // never stops at one (All pages on through its requests and matches).
                    gatedEventTypes = if (revealWindow == null) emptySet() else tab.interestEventTypes,
                    revealedEventIds = revealWindow?.eventIds.orEmpty(),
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
        // The read already holds only window rows; this is the backstop.
        val shown =
            if (revealWindow == null) {
                folded
            } else {
                folded.filter { row ->
                    row.record.type !in tab.interestEventTypes ||
                        (visible[row.firstIndex].eventId in revealWindow.eventIds && visible[row.lastIndex].eventId in revealWindow.eventIds)
                }
            }
        // A page is never more than pageLimit rows. Rows are taken in order, so every event before the first
        // row left out is consumed (a taken row's own event or a taken couple card's folded partner).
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
        val nextCursor =
            if (hasMoreVisibleInFetchedPage && anchorIndex >= 0) {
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
        // "More waiting" (at most one), never how many or where: the window read found interest rows past the
        // window. Decided once from the window, never from a page. Flirts and Views say it on their last page;
        // All, which pages on through other rows, on its first page only.
        val gatedPage = if (tab == ActivityFeedTab.ALL) cursor == null else nextCursor == null
        val hasGated = revealWindow?.hasMore == true && gatedPage
        val rows = revealedRows.map { it.record }
        val images = mediaImages.forAssetsOrOriginals(mediaAssetUrlResolver, rows.map { it.actorProfilePhotoMediaAssetId })
        // A21: only for the rows served, which are already past blocks, "hide from people you know", risk and the reveal.
        val onlineActorIds = onlineActorIdsFor(recipientUserId, rows.map { it.actorUserId })
        return ActivityFeedResponseDto(
            items = rows.map { it.toDto(mediaAssetUrlResolver, images).copy(actorOnline = it.actorUserId in onlineActorIds) },
            nextCursor = nextCursor,
            entitlementTier = policy.tier,
            revealLimit = if (policy.fullActivityReveal) null else policy.activityRevealLimit,
            hasGated = hasGated,
            // AC-7 (A12): older clients read the same flag as 0 or 1.
            gatedCount = if (hasGated) 1 else 0,
            // AC-2 badges (A5): echoed back when the member opens the tab; marks every row of it up to here seen,
            // gated rows included, so opening Flirts on a capped plan clears the badge.
            seenThrough = seenThrough?.toString(),
        )
    }

    /**
     * AC-8 (A21): which of [actorIds] show online: online in Redis now AND past the Grid's presence gate
     * ([PresenceVisibility] for the Grid: active, profile visible, Grid-visible, not incognito, not hidden while
     * travelling, not quarantined), so Activity never shows a dot the Grid would hide (as onlineSwipeUserIdsFor does for
     * Swipe). Fails closed: no presence service or gate, or any error, shows nobody online.
     */
    private suspend fun onlineActorIdsFor(
        recipientUserId: UUID,
        actorIds: Collection<UUID>,
    ): Set<UUID> {
        val service = presenceService ?: return emptySet()
        val gate = presenceVisibility ?: return emptySet()
        val distinct = actorIds.distinct()
        if (distinct.isEmpty()) return emptySet()
        return try {
            // SEC-5 review: the follow scope first, so presence is read only for actors the recipient may follow.
            val followable = presenceFollowScope?.followableAmong(recipientUserId, distinct.toSet()) ?: distinct.toSet()
            val online = if (followable.isEmpty()) emptySet() else service.onlineUserIds(followable)
            if (online.isEmpty()) emptySet() else online intersect gate.broadcastableAmong(online)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptySet()
        }
    }

    /**
     * AC-2 badges (capped counts): what a capped plan's summary may count. Null when the plan reveals everything.
     * The Flirts reveal window (the same policy and window the feed reads), so an unseen flirt or like counts
     * when it is revealed, and every gated one together counts at most once (ActivityManagementActions).
     */
    suspend fun summaryRevealCap(recipientUserId: UUID): SummaryRevealCap? {
        val policy = subscriptionService?.getPolicy(recipientUserId) ?: return null
        if (policy.fullActivityReveal) return null
        val window = readRevealWindow(recipientUserId, ActivityFeedTab.FLIRTS, policy.activityRevealLimit)
        return SummaryRevealCap(revealedEventIds = window.eventIds, revealLimit = policy.activityRevealLimit)
    }

    /**
     * AC-2 (A2): the events a capped plan reveals on [tab]: the newest [revealLimit] rows of its interest types
     * (ActivityFeedTab.interestEventTypes), read by JdbcActivityFeedSql.REVEAL_WINDOW_QUERY, so a row the
     * recipient themself removed (dismissed, unmatched, an actor they blocked or hid) keeps its slot and is
     * simply never shown. Only what the recipient doesn't control leaves the window: an actor who blocked them
     * or hides from them, risk suppression (checked here as on the feed), a deleted actor, retention. Folded
     * as a couple card with no block set, so the recipient's own blocks never change it. [RevealWindow.hasMore]:
     * interest rows past the window exist (the gate).
     */
    private suspend fun readRevealWindow(
        recipientUserId: UUID,
        tab: ActivityFeedTab,
        revealLimit: Int,
    ): RevealWindow {
        val limit = revealLimit.coerceAtLeast(0)
        val read =
            repository.listActivity(
                ActivityFeedQuery(
                    recipientUserId = recipientUserId,
                    eventTypes = tab.interestEventTypes,
                    limit = limit * 2 + 1,
                    cursor = null,
                    revealWindow = true,
                ),
            )
        val events =
            if (riskPolicyService == null) {
                read
            } else {
                buildList {
                    for (event in read) {
                        if (!riskPolicyService.shouldSuppressPassiveActivity(event.actorUserId)) add(event)
                    }
                }
            }
        val rows = events.foldPairLikeRows(emptySet())
        val eventIds = rows.take(limit).flatMapTo(HashSet()) { row -> listOf(events[row.firstIndex].eventId, events[row.lastIndex].eventId) }
        return RevealWindow(eventIds = eventIds, hasMore = rows.size > limit)
    }
}

/** AC-2 badges: a capped plan's Flirts reveal window ([revealedEventIds]) and reveal limit, for the summary's counts. */
internal data class SummaryRevealCap(
    val revealedEventIds: Set<UUID>,
    val revealLimit: Int,
)

/** AC-2: a capped plan's reveal window: the events it reveals, and whether interest rows past it exist. */
private data class RevealWindow(
    val eventIds: Set<UUID>,
    val hasMore: Boolean,
)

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
                    !consumed[other] && this[other].isFoldedPartnerOf(event)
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
 * The event a couple card's [lead] folds in: the like of the lead's partner (actor = the lead's pairUserId) made
 * in the same Psync session. AC-2 badges (A7): seen and dismiss on the card's (lead) id reach this event too;
 * JdbcActivityMutationSql.FOLDED_PARTNER_OF_LEAD is its SQL twin (keyed on the stored metadata).
 */
internal fun ActivityEventRecord.isFoldedPartnerOf(lead: ActivityEventRecord): Boolean =
    lead.pairUserId != null &&
        lead.pairSessionId != null &&
        actorUserId == lead.pairUserId &&
        pairSessionId == lead.pairSessionId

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
