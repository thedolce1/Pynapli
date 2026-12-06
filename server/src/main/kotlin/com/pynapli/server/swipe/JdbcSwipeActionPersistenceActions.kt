package com.pynapli.server.swipe

import com.pynapli.server.db.withConnection
import com.pynapli.server.subscriptions.IncludedAllowance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSwipeActionPersistenceActions(
    private val dataSource: DataSource,
) {
    suspend fun isActionTargetEligible(
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (viewerUserId == targetUserId) return@withContext false
            dataSource.connection.use { connection ->
                connection.isSwipeActionTargetEligible(
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    radiusMeters = radiusMeters,
                )
            }
        }

    suspend fun targetAcceptsPineappleLikeNotes(targetUserId: UUID): Boolean = dataSource.withConnection { connection -> connection.targetAcceptsPineappleLikeNotes(targetUserId) }

    suspend fun checkActionPreconditions(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
        now: Instant,
        browseCenter: com.pynapli.server.location.BrowseCenter? = null,
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeActionPreconditionCheck =
        withContext(Dispatchers.IO) {
            if (viewerUserId == targetUserId) {
                return@withContext SwipeActionPreconditionCheck(deckCardActionable = false, targetEligible = false, targetAcceptsNotes = false)
            }
            dataSource.connection.use { connection ->
                connection.checkSwipeActionPreconditions(
                    sessionId = sessionId,
                    cardTokenHash = cardTokenHash,
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    radiusMeters = radiusMeters,
                    now = now,
                    browseCenter = browseCenter,
                    likerPartnerHidesFrom = likerPartnerHidesFrom,
                )
            }
        }

    suspend fun findSwipeActionById(
        actionId: UUID,
        actorUserId: UUID,
    ): SwipeActionRecord? =
        dataSource.withConnection { connection ->
            connection.findSwipeActionById(actionId, actorUserId)
        }

    suspend fun findLatestRewindableAction(
        viewerUserId: UUID,
        radiusMeters: Int,
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeRewindCandidateRecord? =
        dataSource.withConnection { connection ->
            connection.findLatestRewindableAction(viewerUserId, radiusMeters, likerPartnerHidesFrom)
        }

    suspend fun recordSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        noteText: String?,
        consumedInventoryId: UUID?,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID,
    ): SwipeActionResult =
        dataSource.withConnection { connection ->
            connection.recordSwipeActionTransaction(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                action = action,
                noteText = noteText,
                consumedInventoryId = consumedInventoryId,
                travelLocationId = travelLocationId,
                matchIdFactory = matchIdFactory,
            )
        }

    suspend fun likeBack(
        actionId: UUID,
        viewerUserId: UUID,
        targetUserId: UUID,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID,
        likeCap: SwipeLikeCap?,
        now: Instant,
        pairPartner: PsyncPairPartner? = null,
    ): SwipeActionResult? =
        dataSource.withConnection { connection ->
            connection.likeBackTransaction(
                actionId,
                viewerUserId,
                targetUserId,
                travelLocationId,
                matchIdFactory,
                now = now,
                likeCap = likeCap,
                pairPartner = pairPartner,
            )
        }

    suspend fun findPsyncPairPartner(
        viewerUserId: UUID,
        likedUserId: UUID,
    ): PsyncPairPartner? = dataSource.withConnection { connection -> connection.findPsyncPairPartner(viewerUserId, likedUserId) }

    suspend fun psyncSessionParticipants(sessionId: UUID): List<UUID> =
        dataSource.withConnection { connection -> connection.psyncSessionParticipantIds(sessionId) }

    suspend fun pairLikeBack(
        viewerUserId: UUID,
        sessionId: UUID,
        partnerUserIds: List<UUID>,
        travelLocationId: UUID?,
        likeCap: SwipeLikeCap?,
        now: Instant,
    ): PairLikeBackResult? =
        dataSource.withConnection { connection ->
            connection.pairLikeBackTransaction(
                viewerUserId = viewerUserId,
                sessionId = sessionId,
                partnerUserIds = partnerUserIds,
                travelLocationId = travelLocationId,
                matchIdFactory = UUID::randomUUID,
                now = now,
                likeCap = likeCap,
            )
        }

    suspend fun recordSwipeActionAndMarkCard(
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
        likeCap: SwipeLikeCap? = null,
        pairPartner: PsyncPairPartner? = null,
    ): SwipeActionResult =
        dataSource.withConnection { connection ->
            connection.recordSwipeActionTransaction(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                action = action,
                noteText = noteText,
                consumedInventoryId = null,
                travelLocationId = travelLocationId,
                matchIdFactory = matchIdFactory,
                spendInventory = spendInventory,
                includedAllowance = includedAllowance,
                now = now,
                requireMatch = requireMatch,
                likeCap = likeCap,
                pairPartner = pairPartner,
            ) {
                markDeckCardActionRecorded(
                    sessionId = sessionId,
                    cardTokenHash = cardTokenHash,
                    targetUserId = targetUserId,
                    action = action,
                    now = now,
                )
            }
        }

    suspend fun findLikeAllowance(
        actorUserId: UUID,
        cap: SwipeLikeCap,
        now: Instant,
    ): SwipeLikeAllowance = dataSource.withConnection { connection -> connection.findSwipeLikeAllowance(actorUserId, cap, now) }

    suspend fun rewindSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        session: SwipeDeckSessionRecord,
        card: SwipeDeckSessionCardRecord,
        rewoundAt: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection.rewindSwipeActionTransaction(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                session = session,
                card = card,
                rewoundAt = rewoundAt,
            )
        }
}
