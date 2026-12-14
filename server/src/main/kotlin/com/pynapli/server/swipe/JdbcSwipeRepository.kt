package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.subscriptions.IncludedAllowance
import com.pynapli.server.subscriptions.listPremiumInventoryBalanceRecord
import com.pynapli.server.subscriptions.reconcileIncludedAllowances
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcSwipeRepository(
    private val dataSource: DataSource,
    // The pre-S2-3 cross-viewer window cache's settings. That cache is gone (S2-5 replaced it with the
    // viewer-free candidate pool below); accepted and ignored so existing callers keep compiling.
    @Suppress("UNUSED_PARAMETER")
    rankCacheTtl: Duration = Duration.ofSeconds(5),
    @Suppress("UNUSED_PARAMETER")
    rankCacheMaxEntries: Int = 128,
    @Suppress("UNUSED_PARAMETER")
    rankCacheWindow: Int = 128,
    // S2-5: the shared candidate pool. Off unless passed (production wires it from config,
    // SwipeDependencies), so a test opts in explicitly.
    candidatePoolCache: SwipeCandidatePoolCache = DisabledSwipeCandidatePoolCache,
    candidatePoolMaxRows: Int = 20_000,
    // MC-VO: who a view-once sender hides from, when an unmatch makes one of the pair leave a group
    // (leaveConversationInTransaction). Null: the spend counts every remaining member.
    private val contactBlockTokens: com.pynapli.server.contactblocks.ContactBlockTokens? = null,
) : SwipeRepository {
    private val deckQueryActions =
        JdbcSwipeDeckQueryActions(
            dataSource = dataSource,
            candidatePoolCache = candidatePoolCache,
            candidatePoolMaxRows = candidatePoolMaxRows,
        )
    private val deckSessionActions = JdbcSwipeDeckSessionActions(dataSource)
    private val actionActions = JdbcSwipeActionPersistenceActions(dataSource)

    override suspend fun queryDeck(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        coViewerUserId: UUID?,
        browseCenter: com.pynapli.server.location.BrowseCenter?,
        rotationDay: java.time.LocalDate?,
        relaxation: List<SwipeRelaxationStep>,
        candidateUserIds: Set<UUID>?,
        orderWindow: Int,
        expectedCellKey: String?,
        showEveryone: Boolean,
        likerPartnerHidesFrom: Set<UUID>,
    ): SwipeDeckResult =
        deckQueryActions.queryDeck(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            limit = limit,
            filters = filters,
            excludedTargetUserIds = excludedTargetUserIds,
            hiddenFromViewerIds = hiddenFromViewerIds,
            coViewerUserId = coViewerUserId,
            browseCenter = browseCenter,
            rotationDay = rotationDay,
            relaxation = relaxation,
            candidateUserIds = candidateUserIds,
            orderWindow = orderWindow,
            expectedCellKey = expectedCellKey,
            showEveryone = showEveryone,
            likerPartnerHidesFrom = likerPartnerHidesFrom,
        )

    override suspend fun hasPremiumInventory(
        userId: UUID,
        inventoryType: String,
        includedAllowance: IncludedAllowance?,
        now: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            includedAllowance?.let { connection.reconcileIncludedAllowances(userId, listOf(it), now) }
            (connection.listPremiumInventoryBalanceRecord(userId, inventoryType, now)?.quantity ?: 0) > 0
        }

    override suspend fun upsertDeckSession(
        session: SwipeDeckSessionRecord,
        cards: List<SwipeDeckSessionCardRecord>,
    ): Unit =
        deckSessionActions.upsertDeckSession(
            session = session,
            cards = cards,
        )

    override suspend fun findDeckSession(
        sessionId: UUID,
        viewerUserId: UUID,
    ): SwipeDeckSessionRecord? =
        deckSessionActions.findDeckSession(
            sessionId = sessionId,
            viewerUserId = viewerUserId,
        )

    override suspend fun findDeckSessionState(
        sessionId: UUID,
        viewerUserId: UUID,
    ): SwipeDeckSessionState? =
        deckSessionActions.findDeckSessionState(
            sessionId = sessionId,
            viewerUserId = viewerUserId,
        )

    override suspend fun listDeckSessionTargetIds(sessionId: UUID): Set<UUID> = deckSessionActions.listDeckSessionTargetIds(sessionId)

    override suspend fun isDeckCardActionable(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        now: Instant,
    ): Boolean =
        deckSessionActions.isDeckCardActionable(
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            viewerUserId = viewerUserId,
            targetUserId = targetUserId,
            now = now,
        )

    override suspend fun markDeckCardActionRecorded(
        sessionId: UUID,
        cardTokenHash: String,
        targetUserId: UUID,
        action: String,
        now: Instant,
    ): Unit =
        deckSessionActions.markDeckCardActionRecorded(
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            targetUserId = targetUserId,
            action = action,
            now = now,
        )

    override suspend fun isActionTargetEligible(
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
    ): Boolean =
        actionActions.isActionTargetEligible(
            viewerUserId = viewerUserId,
            targetUserId = targetUserId,
            radiusMeters = radiusMeters,
        )

    override suspend fun targetAcceptsPineappleLikeNotes(targetUserId: UUID): Boolean = actionActions.targetAcceptsPineappleLikeNotes(targetUserId)

    override suspend fun checkActionPreconditions(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
        now: Instant,
        browseCenter: com.pynapli.server.location.BrowseCenter?,
        likerPartnerHidesFrom: Set<UUID>,
    ): SwipeActionPreconditionCheck =
        actionActions.checkActionPreconditions(
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            viewerUserId = viewerUserId,
            targetUserId = targetUserId,
            radiusMeters = radiusMeters,
            now = now,
            browseCenter = browseCenter,
            likerPartnerHidesFrom = likerPartnerHidesFrom,
        )

    override suspend fun findSwipeActionById(
        actionId: UUID,
        actorUserId: UUID,
    ): SwipeActionRecord? =
        actionActions.findSwipeActionById(
            actionId = actionId,
            actorUserId = actorUserId,
        )

    override suspend fun findLatestRewindableAction(
        viewerUserId: UUID,
        radiusMeters: Int,
        likerPartnerHidesFrom: Set<UUID>,
    ): SwipeRewindCandidateRecord? =
        actionActions.findLatestRewindableAction(
            viewerUserId = viewerUserId,
            radiusMeters = radiusMeters,
            likerPartnerHidesFrom = likerPartnerHidesFrom,
        )

    override suspend fun recordSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        noteText: String?,
        consumedInventoryId: UUID?,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID,
    ): SwipeActionResult =
        actionActions.recordSwipeAction(
            actionId = actionId,
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            action = action,
            noteText = noteText,
            consumedInventoryId = consumedInventoryId,
            travelLocationId = travelLocationId,
            matchIdFactory = matchIdFactory,
        )

    override suspend fun likeBack(
        actionId: UUID,
        viewerUserId: UUID,
        targetUserId: UUID,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID,
        likeCap: SwipeLikeCap?,
        now: Instant,
    ): SwipeActionResult? = actionActions.likeBack(actionId, viewerUserId, targetUserId, travelLocationId, matchIdFactory, likeCap, now)

    override suspend fun likeBackWithPair(
        actionId: UUID,
        viewerUserId: UUID,
        targetUserId: UUID,
        travelLocationId: UUID?,
        pairPartner: PsyncPairPartner,
        likeCap: SwipeLikeCap?,
        now: Instant,
    ): SwipeActionResult? = actionActions.likeBack(actionId, viewerUserId, targetUserId, travelLocationId, UUID::randomUUID, likeCap, now, pairPartner = pairPartner)

    override suspend fun findPsyncPairPartner(
        viewerUserId: UUID,
        likedUserId: UUID,
    ): PsyncPairPartner? = actionActions.findPsyncPairPartner(viewerUserId, likedUserId)

    override suspend fun psyncSessionParticipants(sessionId: UUID): List<UUID> = actionActions.psyncSessionParticipants(sessionId)

    override suspend fun pairLikeBack(
        viewerUserId: UUID,
        sessionId: UUID,
        partnerUserIds: List<UUID>,
        travelLocationId: UUID?,
        likeCap: SwipeLikeCap?,
        now: Instant,
    ): PairLikeBackResult? = actionActions.pairLikeBack(viewerUserId, sessionId, partnerUserIds, travelLocationId, likeCap, now)

    override suspend fun recordSwipeActionAndMarkCardWithPair(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        sessionId: UUID,
        cardTokenHash: String,
        now: Instant,
        noteText: String?,
        travelLocationId: UUID?,
        spendInventory: SwipeInventorySpend?,
        includedAllowance: IncludedAllowance?,
        requireMatch: Boolean,
        likeCap: SwipeLikeCap?,
        pairPartner: PsyncPairPartner,
    ): SwipeActionResult =
        actionActions.recordSwipeActionAndMarkCard(
            actionId = actionId,
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            action = action,
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            now = now,
            noteText = noteText,
            travelLocationId = travelLocationId,
            spendInventory = spendInventory,
            includedAllowance = includedAllowance,
            matchIdFactory = UUID::randomUUID,
            requireMatch = requireMatch,
            likeCap = likeCap,
            pairPartner = pairPartner,
        )

    override suspend fun recordSwipeActionAndMarkCard(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        sessionId: UUID,
        cardTokenHash: String,
        now: Instant,
        noteText: String?,
        travelLocationId: UUID?,
        spendInventory: SwipeInventorySpend?,
        includedAllowance: IncludedAllowance?,
        matchIdFactory: () -> UUID,
        requireMatch: Boolean,
        likeCap: SwipeLikeCap?,
    ): SwipeActionResult =
        actionActions.recordSwipeActionAndMarkCard(
            actionId = actionId,
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            action = action,
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            now = now,
            noteText = noteText,
            travelLocationId = travelLocationId,
            spendInventory = spendInventory,
            includedAllowance = includedAllowance,
            matchIdFactory = matchIdFactory,
            requireMatch = requireMatch,
            likeCap = likeCap,
        )

    override suspend fun findLikeAllowance(
        actorUserId: UUID,
        cap: SwipeLikeCap,
        now: Instant,
    ): SwipeLikeAllowance = actionActions.findLikeAllowance(actorUserId, cap, now)

    override suspend fun rewindSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        session: SwipeDeckSessionRecord,
        card: SwipeDeckSessionCardRecord,
        rewoundAt: Instant,
    ): Boolean =
        actionActions.rewindSwipeAction(
            actionId = actionId,
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            session = session,
            card = card,
            rewoundAt = rewoundAt,
        )

    override suspend fun unmatch(
        viewerUserId: UUID,
        targetUserId: UUID,
        now: Instant,
    ): UnmatchOutcome =
        dataSource.withConnection { connection ->
            connection.unmatchTransaction(viewerUserId, targetUserId, now, contactBlockTokens)
        }

    override suspend fun unmatchInPsyncGroup(
        viewerUserId: UUID,
        targetUserId: UUID,
        conversationId: UUID,
        now: Instant,
    ): UnmatchOutcome? =
        dataSource.withConnection { connection ->
            connection.unmatchInPsyncGroupTransaction(viewerUserId, targetUserId, conversationId, now, contactBlockTokens)
        }

    override suspend fun listUnmatchedUserIds(userId: UUID): Set<UUID> = dataSource.withConnection { connection -> connection.listUnmatchedUserIds(userId) }

    override suspend fun markSideEffectsDelivered(
        ids: List<UUID>,
        now: Instant,
    ) {
        if (ids.isEmpty()) return
        dataSource.withConnection { connection -> connection.markMatchSideEffectsDelivered(ids, now) }
    }
}
