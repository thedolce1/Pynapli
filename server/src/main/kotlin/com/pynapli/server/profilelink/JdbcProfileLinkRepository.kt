package com.pynapli.server.profilelink

import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcProfileLinkRepository(
    dataSource: DataSource,
) : ProfileLinkRepository {
    private val readActions = JdbcProfileLinkReadActions(dataSource)
    private val mutationActions = JdbcProfileLinkMutationActions(dataSource)

    override suspend fun getSummary(viewerUserId: UUID): ProfileLinksSummaryRecord = readActions.getSummary(viewerUserId)

    override suspend fun isLinkableUser(userId: UUID): Boolean = readActions.isLinkableUser(userId)

    override suspend fun hasActiveLink(userId: UUID): Boolean = readActions.hasActiveLink(userId)

    override suspend fun getPendingInvitationForRecipient(
        recipientUserId: UUID,
        linkId: UUID,
    ): PendingProfileLinkInvitationRecord? =
        readActions.getPendingInvitationForRecipient(
            recipientUserId = recipientUserId,
            linkId = linkId,
        )

    override suspend fun findPendingBetween(
        userIdA: UUID,
        userIdB: UUID,
    ): PendingProfileLinkInvitationRecord? =
        readActions.findPendingBetween(
            userIdA = userIdA,
            userIdB = userIdB,
        )

    override suspend fun findRecentUnlinkForEitherUser(
        userIdA: UUID,
        userIdB: UUID,
        since: Instant,
    ): ProfileLinkCooldownRecord? =
        readActions.findRecentUnlinkForEitherUser(
            userIdA = userIdA,
            userIdB = userIdB,
            since = since,
        )

    override suspend fun hasRecentDeclinedInvite(
        requesterUserId: UUID,
        targetUserId: UUID,
        since: Instant,
    ): Boolean = readActions.hasRecentDeclinedInvite(requesterUserId, targetUserId, since)

    override suspend fun createInvitation(
        requesterUserId: UUID,
        targetUserId: UUID,
        maxPendingOutgoing: Int,
        linkIdFactory: () -> UUID,
    ): ProfileLinkRecord =
        mutationActions.createInvitation(
            requesterUserId = requesterUserId,
            targetUserId = targetUserId,
            linkIdFactory = linkIdFactory,
            maxPendingOutgoing = maxPendingOutgoing,
        )

    override suspend fun countLivePendingOutgoing(
        requesterUserId: UUID,
        excludingTargetUserId: UUID,
    ): Int = mutationActions.countLivePendingOutgoing(requesterUserId, excludingTargetUserId)

    override suspend fun acceptInvitation(
        recipientUserId: UUID,
        linkId: UUID,
        reciprocalLinkIdFactory: () -> UUID,
    ): ProfileLinkAcceptOutcome =
        mutationActions.acceptInvitation(
            recipientUserId = recipientUserId,
            linkId = linkId,
            reciprocalLinkIdFactory = reciprocalLinkIdFactory,
        )

    override suspend fun declineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
    ): Boolean =
        mutationActions.declineInvitation(
            recipientUserId = recipientUserId,
            linkId = linkId,
        )

    override suspend fun systemDeclineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
    ): Boolean =
        mutationActions.declineInvitation(
            recipientUserId = recipientUserId,
            linkId = linkId,
            byRecipient = false,
        )

    override suspend fun unlinkCurrent(userId: UUID): Boolean = mutationActions.unlinkCurrent(userId)

    override suspend fun recentUnlinkTimes(
        userId: UUID,
        since: Instant,
    ): List<Instant> = readActions.recentUnlinkTimes(userId, since)

    override suspend fun linkReadiness(userId: UUID): ProfileLinkReadiness = readActions.linkReadiness(userId)

    override suspend fun accountsShareDevice(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = readActions.accountsShareDevice(userIdA, userIdB)

    override suspend fun markDeviceOverlap(
        userIdA: UUID,
        userIdB: UUID,
    ) = mutationActions.markDeviceOverlap(userIdA, userIdB)

    override suspend fun distinctPartnersActivatedSince(
        userId: UUID,
        since: Instant,
    ): Int = readActions.distinctPartnersActivatedSince(userId, since)
}
