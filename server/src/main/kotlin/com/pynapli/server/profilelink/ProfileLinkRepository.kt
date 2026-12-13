package com.pynapli.server.profilelink

import java.time.Instant
import java.util.UUID

interface ProfileLinkRepository {
    suspend fun getSummary(viewerUserId: UUID): ProfileLinksSummaryRecord

    suspend fun isLinkableUser(userId: UUID): Boolean

    suspend fun hasActiveLink(userId: UUID): Boolean

    suspend fun getPendingInvitationForRecipient(
        recipientUserId: UUID,
        linkId: UUID,
    ): PendingProfileLinkInvitationRecord?

    suspend fun findPendingBetween(
        userIdA: UUID,
        userIdB: UUID,
    ): PendingProfileLinkInvitationRecord?

    suspend fun findRecentUnlinkForEitherUser(
        userIdA: UUID,
        userIdB: UUID,
        since: Instant,
    ): ProfileLinkCooldownRecord?

    /**
     * RT-1 (red team R6): [targetUserId] declined [requesterUserId]'s invite (the requester→target row is
     * `declined`) at or after [since]. RT-3 review: only a decline the target made themselves
     * (`declined_by_user_id`, V170), never a system decline. False in fakes that don't track declines.
     */
    suspend fun hasRecentDeclinedInvite(
        requesterUserId: UUID,
        targetUserId: UUID,
        since: Instant,
    ): Boolean = false

    suspend fun createInvitation(
        requesterUserId: UUID,
        targetUserId: UUID,
        // SEC-5 (#43): refuse with PROFILE_LINK_PENDING_LIMIT when the requester already has this many pending
        // invites to other people sent in the last PENDING_INVITE_WINDOW_DAYS, checked in the insert's
        // transaction. Declared before linkIdFactory so trailing-lambda callers keep binding the factory.
        maxPendingOutgoing: Int = Int.MAX_VALUE,
        linkIdFactory: () -> UUID = UUID::randomUUID,
    ): ProfileLinkRecord

    /**
     * SEC-5 review #4: the requester's pending invites to anyone but [excludingTargetUserId] that have not
     * expired (PENDING_INVITE_WINDOW_DAYS), read-only, so the cap can be refused before anything about the
     * target is looked at. The insert still re-checks it under its lock. 0 in fakes that don't track it.
     */
    suspend fun countLivePendingOutgoing(
        requesterUserId: UUID,
        excludingTargetUserId: UUID,
    ): Int = 0

    suspend fun acceptInvitation(
        recipientUserId: UUID,
        linkId: UUID,
        reciprocalLinkIdFactory: () -> UUID = UUID::randomUUID,
    ): ProfileLinkAcceptOutcome

    suspend fun declineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
    ): Boolean

    /**
     * RT-3 review: declines the invite for a system cause (an accept refused for an inviter-side reason),
     * not as the recipient's own answer, so RT-1's 7-day re-invite rule doesn't bind the inviter. The
     * default is the ordinary decline, for fakes.
     */
    suspend fun systemDeclineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
    ): Boolean = declineInvitation(recipientUserId, linkId)

    suspend fun unlinkCurrent(userId: UUID): Boolean

    /**
     * RT-3 (C4): when [userId]'s links that were actually active ended, at or after [since], newest first
     * (`profile_link_unlinks`, V169: every unlink, a relink of the same pair included). The default reads
     * the single latest unlink, so fakes keep a flat first-step cooldown.
     */
    suspend fun recentUnlinkTimes(
        userId: UUID,
        since: Instant,
    ): List<Instant> = listOfNotNull(findRecentUnlinkForEitherUser(userId, userId, since)?.unlinkedAt)

    /**
     * RT-3 (C1 / R3): what activating a link needs from [userId]'s account: active and undeleted, at least
     * one approved profile photo, a declared gender. Fakes that don't model profiles are always ready.
     */
    suspend fun linkReadiness(userId: UUID): ProfileLinkReadiness = ProfileLinkReadiness.READY

    /**
     * RT-3 (C2): the two accounts share a device: a signup device hash (`account_device_links`) or a
     * session device id (`user_sessions`), compared in SQL only. False in fakes.
     */
    suspend fun accountsShareDevice(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = false

    /** RT-3 (C2): stamps `device_overlap` on both directed rows of the pair's active link. */
    suspend fun markDeviceOverlap(
        userIdA: UUID,
        userIdB: UUID,
    ) = Unit

    /**
     * RT-3 (C4): how many distinct partners [userId] has had a link with since [since]: links that ended
     * in the window (`profile_link_unlinks`, which survives a partner's deletion; each deleted partner
     * counts once per row) plus the current active one. Zero in fakes.
     */
    suspend fun distinctPartnersActivatedSince(
        userId: UUID,
        since: Instant,
    ): Int = 0
}

/** RT-3: an account's own fitness to activate a partner link. */
data class ProfileLinkReadiness(
    val active: Boolean,
    val hasApprovedPhoto: Boolean,
    val hasGender: Boolean,
) {
    val ready: Boolean get() = active && hasApprovedPhoto && hasGender

    companion object {
        val READY = ProfileLinkReadiness(active = true, hasApprovedPhoto = true, hasGender = true)
    }
}

data class ProfileLinksSummaryRecord(
    val current: ProfileLinkRecord?,
    val incomingInvites: List<ProfileLinkRecord>,
    val outgoingInvites: List<ProfileLinkRecord>,
)

data class ProfileLinkRecord(
    val linkId: UUID,
    val otherUserId: UUID,
    val otherDisplayName: String?,
    val otherPhotoMediaAssetId: UUID?,
    val status: String,
    val direction: String,
    val createdAt: Instant,
    val acceptedAt: Instant?,
    val unlinkedAt: Instant?,
)

data class PendingProfileLinkInvitationRecord(
    val linkId: UUID,
    val requesterUserId: UUID,
    val recipientUserId: UUID,
)

data class ProfileLinkCooldownRecord(
    val userId: UUID,
    val linkedUserId: UUID,
    val unlinkedAt: Instant,
)

enum class ProfileLinkAcceptOutcome {
    Accepted,
    NotFound,
    AlreadyLinked,

    /** SEC-7: a block, unmatch or hide between the pair; the invite has been system-declined. */
    Unavailable,
}
