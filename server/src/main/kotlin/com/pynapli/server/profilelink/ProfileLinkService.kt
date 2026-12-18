package com.pynapli.server.profilelink

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.media.MediaImageSet
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.CreateProfileLinkInvitationRequestDto
import com.pynapli.shared.network.dto.ProfileLinkDto
import com.pynapli.shared.network.dto.ProfileLinksSummaryDto
import java.time.Clock
import java.time.Duration
import java.util.UUID

class ProfileLinkService(
    private val repository: ProfileLinkRepository,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val blockRepository: BlockRepository? = null,
    private val notificationPublisher: NotificationPublisher? = null,
    private val riskPolicyService: RiskPolicyService? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val linkActivationCooldown: Duration = LINK_ACTIVATION_COOLDOWN,
    // "Hide from people you know": an invite from someone hiding from the viewer is never shown to the
    // viewer and can't be answered by them; the sender sees it pending, as if unanswered.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // RT-1 (R6): an unmatched pair (either direction) can't invite each other to link.
    private val unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
    // RT-2 (R2): after an unlink, both people's plans are re-read and a Travel row the plan no longer
    // holds (a partner's subscription was the only thing paying for it) is ended. Readers already
    // ignore it from the moment the link ends (pynapli_travel_held, V166); this ends it for good.
    private val onUnlinked: suspend (Collection<UUID>) -> Unit = {},
    // RT-3 (C2, C4): risk signals raised after a link activates (device overlap, partner hopping).
    private val linkRiskSignalPublisher: com.pynapli.server.safety.LinkRiskSignalPublisher? = null,
    // SEC-5 (#43): an invite reaches only someone the requester could start contact with: within their
    // reach or tied to them (a match, a thread, a profile link; DestinationReachPolicy), Select exempt as
    // for every first contact. A far stranger reads the same neutral refusal as a block.
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // SEC-5 (#43): a per-user daily invite budget next to the hourly route limit.
    private val rateLimitService: com.pynapli.server.safety.RateLimitService? = null,
    private val maxPendingOutgoingInvites: Int = MAX_PENDING_OUTGOING_INVITES,
    // SEC-5 (#43): a target who hid the requester gets no invite (and no push), under the neutral refusal.
    private val hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    // The other person's public profile photo is a 38 dp avatar: the Grid thumbnail when ready.
    private val mediaImages: MediaImageResolver? = null,
) {
    /** The member's own view of their links. */
    suspend fun getSummary(viewerUserId: UUID): ProfileLinksSummaryDto {
        val summary = repository.getSummary(viewerUserId)
        // Invites from someone hiding from the viewer, and any they sent before removing the address.
        val rules = contactBlockVisibility?.rulesFor(viewerUserId) ?: return summary.toDto()
        if (rules.isEmpty) return summary.toDto()
        return summary.copy(incomingInvites = summary.incomingInvites.filterNot { rules.hidesAct(it.otherUserId, it.createdAt) }).toDto()
    }

    /** Support and moderation tooling: everything, unfiltered (contact blocks never hide from staff). */
    suspend fun getSummaryForAdmin(userId: UUID): ProfileLinksSummaryDto = repository.getSummary(userId).toDto()

    suspend fun createInvitation(
        requesterUserId: UUID,
        request: CreateProfileLinkInvitationRequestDto,
    ): ProfileLinksSummaryDto {
        // Inviting a partner is an outbound social action (TRUST_AND_SAFETY_SPEC). RT-3 (R3): accepting is
        // restricted too (acceptInvitation); declining stays open to everyone.
        if (riskPolicyService?.isSocialActionRestricted(requesterUserId) == true) {
            throw ProfileLinkException("RISK_RESTRICTED")
        }
        val targetUserId = request.targetUserId.toUuidOrThrow()
        // SEC-5 (#43): read-only first, so a refused invite (over budget or at the pending cap) never
        // spends the day; the budget is spent once the invite has been written. A crash between the
        // two only under-counts by one. Review #4: both are about the requester alone and run BEFORE any
        // check of the target, so at the cap or out of budget every target gets the same answer and a
        // refusal can't tell an invitable target from one that isn't.
        if (rateLimitService?.peek(requesterUserId, com.pynapli.server.safety.RateLimitedAction.PROFILE_LINK_INVITE_DAILY)?.allowed == false) {
            throw ProfileLinkException(PROFILE_LINK_RATE_LIMITED)
        }
        if (repository.countLivePendingOutgoing(requesterUserId, excludingTargetUserId = targetUserId) >= maxPendingOutgoingInvites) {
            throw ProfileLinkException(PROFILE_LINK_PENDING_LIMIT)
        }
        validateCanRequestLink(requesterUserId, targetUserId)

        val invitation = repository.createInvitation(requesterUserId, targetUserId, maxPendingOutgoing = maxPendingOutgoingInvites)
        runCatching { rateLimitService?.check(requesterUserId, com.pynapli.server.safety.RateLimitedAction.PROFILE_LINK_INVITE_DAILY) }
        // An invite the target sees: if they hide from the requester (a bind that raced it), the pair is
        // exempt from now on.
        contactBlockVisibility?.noteActToward(requesterUserId, targetUserId)
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = targetUserId,
                actorUserId = requesterUserId,
                kind = NotificationKind.PROFILE_LINK_INVITE,
                subjectId = invitation.linkId,
                idempotencyKey = "profile_link_invite:${invitation.linkId}:$targetUserId",
                // Opens the linked-partner panel, where the invite is accepted or declined.
                payload = mapOf("target" to "partner", "linkId" to invitation.linkId.toString()),
            ),
        )
        return getSummary(requesterUserId)
    }

    suspend fun acceptInvitation(
        viewerUserId: UUID,
        linkIdValue: String,
    ): ProfileLinksSummaryDto {
        val linkId = linkIdValue.toUuidOrThrow()
        val invitation =
            repository
                .getPendingInvitationForRecipient(viewerUserId, linkId)
                ?.takeUnless { contactBlockVisibility?.isHiddenFrom(viewerUserId, it.requesterUserId) == true }
                ?: throw ProfileLinkException("PROFILE_LINK_INVITE_NOT_FOUND")

        val inviterUserId = invitation.requesterUserId

        // RT-3: the acceptor's own state first, told plainly (it is about them), so a restricted or
        // incomplete acceptor can never probe the inviter's state or end the invite.
        if (riskPolicyService?.isSocialActionRestricted(viewerUserId) == true) {
            throw ProfileLinkException("RISK_RESTRICTED")
        }
        requireOwnLinkReadiness(viewerUserId)
        // SEC-7 (#8): a block either way gets the same neutral refusal as every inviter-side cause, never a
        // block-specific code (the acceptor would learn they were blocked). A block also declines the
        // invite when it is made; this catches one that raced it. Re-checked under the row lock below.
        if (blockRepository?.isBlockedEitherWay(inviterUserId, viewerUserId) == true) {
            repository.systemDeclineInvitation(viewerUserId, linkId)
            throw ProfileLinkException(LINK_ACCEPT_NOT_AVAILABLE)
        }
        if (repository.hasActiveLink(inviterUserId) || repository.hasActiveLink(viewerUserId)) {
            throw ProfileLinkException("PROFILE_LINK_ALREADY_LINKED")
        }
        if (inLinkCooldown(viewerUserId)) throw ProfileLinkException("PROFILE_LINK_COOLDOWN")

        // RT-3 (R3, C1, C4): then the inviter's, re-checked now rather than trusted from invite time. Any
        // refusal here is one neutral code that names nothing about the inviter (risk tier, photo, gender,
        // account state, a recent unlink), and the invite is declined, whatever the reason, so the
        // refusal and what follows it look the same for every cause.
        if (!inviterCanActivate(inviterUserId)) {
            // A system decline: RT-1's 7-day re-invite rule doesn't apply, so an inviter who fixes the
            // cause (re-adds a photo, say) can invite again at once.
            repository.systemDeclineInvitation(viewerUserId, linkId)
            throw ProfileLinkException(LINK_ACCEPT_NOT_AVAILABLE)
        }

        when (repository.acceptInvitation(viewerUserId, linkId)) {
            ProfileLinkAcceptOutcome.Accepted -> Unit
            ProfileLinkAcceptOutcome.NotFound -> throw ProfileLinkException("PROFILE_LINK_INVITE_NOT_FOUND")
            ProfileLinkAcceptOutcome.AlreadyLinked -> throw ProfileLinkException("PROFILE_LINK_ALREADY_LINKED")
            ProfileLinkAcceptOutcome.Unavailable -> throw ProfileLinkException(LINK_ACCEPT_NOT_AVAILABLE)
        }
        // Signal-only, never undoing the link: a failure here must not fail the accept.
        runCatching { raiseActivationSignals(inviterUserId, viewerUserId) }
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = invitation.requesterUserId,
                actorUserId = viewerUserId,
                kind = NotificationKind.PROFILE_LINK_ACCEPTED,
                subjectId = linkId,
                idempotencyKey = "profile_link_accepted:$linkId:${invitation.requesterUserId}",
                payload = mapOf("target" to "partner", "linkId" to linkId.toString()),
            ),
        )

        return getSummary(viewerUserId)
    }

    suspend fun declineInvitation(
        viewerUserId: UUID,
        linkIdValue: String,
    ): ProfileLinksSummaryDto {
        val linkId = linkIdValue.toUuidOrThrow()
        // A hidden sender's invite can't be declined either: the sender would see the answer.
        if (contactBlockVisibility != null) {
            val invitation = repository.getPendingInvitationForRecipient(viewerUserId, linkId)
            if (invitation != null && contactBlockVisibility.isHiddenFrom(viewerUserId, invitation.requesterUserId)) {
                throw ProfileLinkException("PROFILE_LINK_INVITE_NOT_FOUND")
            }
        }
        if (!repository.declineInvitation(viewerUserId, linkId)) {
            throw ProfileLinkException("PROFILE_LINK_INVITE_NOT_FOUND")
        }
        return getSummary(viewerUserId)
    }

    suspend fun unlinkCurrent(viewerUserId: UUID): ProfileLinksSummaryDto {
        val partnerUserId = repository.getSummary(viewerUserId).current?.otherUserId
        if (!repository.unlinkCurrent(viewerUserId)) {
            throw ProfileLinkException("PROFILE_LINK_NOT_FOUND")
        }
        // Best effort: the read gate already holds, and the Travel sweep catches anything missed here.
        runCatching { onUnlinked(listOfNotNull(viewerUserId, partnerUserId)) }
        return getSummary(viewerUserId)
    }

    /**
     * RT-1 (red team R6): an invite's refusals never say anything about the target. What the requester
     * already knows of themselves is told plainly (self, their own link, their own recent unlink); every
     * refusal that depends on the target (missing or not linkable, the target hiding from the requester, a block either way,
     * an unmatch either way, already linked, a recent unlink, a decline of this requester in the last 7
     * days) is one code, LINK_INVITE_NOT_AVAILABLE, with one status and one neutral message.
     */
    private suspend fun validateCanRequestLink(
        requesterUserId: UUID,
        targetUserId: UUID,
    ) {
        if (requesterUserId == targetUserId) throw ProfileLinkException("PROFILE_LINK_SELF_FORBIDDEN")
        if (repository.hasActiveLink(requesterUserId)) throw ProfileLinkException("PROFILE_LINK_ALREADY_LINKED")
        // RT-3 (C4): the requester's own escalating cooldown (7, 14, then 30 days); the count is never told.
        if (inLinkCooldown(requesterUserId)) throw ProfileLinkException("PROFILE_LINK_COOLDOWN")
        // RT-3 (C1): the requester's own photo and gender, told specifically (it is about them). The
        // target's are checked when they accept, where they are told what to add.
        requireOwnLinkReadiness(requesterUserId)
        if (!targetAvailableForInvite(requesterUserId, targetUserId)) {
            throw ProfileLinkException(LINK_INVITE_NOT_AVAILABLE)
        }
        repository.findPendingBetween(requesterUserId, targetUserId)?.let {
            throw ProfileLinkException("PROFILE_LINK_INVITE_EXISTS")
        }
    }

    private suspend fun targetAvailableForInvite(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        repository.isLinkableUser(targetUserId) &&
            // The target hiding from the requester. Not the other way round on purpose: a hider's own invite
            // must behave exactly as if nothing were bound (it is kept out of the target's summary instead),
            // or the refusal would tell the hider this account owns an address they added.
            contactBlockVisibility?.isHiddenFrom(requesterUserId, targetUserId) != true &&
            blockRepository?.isBlockedEitherWay(requesterUserId, targetUserId) != true &&
            unmatchLookup?.isUnmatched(requesterUserId, targetUserId) != true &&
            destinationReachPolicy?.requiresSelect(requesterUserId, targetUserId) != true &&
            hiddenProfileRepository?.listHiddenProfileIds(targetUserId)?.contains(requesterUserId) != true &&
            !repository.hasActiveLink(targetUserId) &&
            !inLinkCooldown(targetUserId) &&
            !repository.hasRecentDeclinedInvite(requesterUserId, targetUserId, clock.instant().minus(LINK_DECLINE_COOLDOWN))

    /**
     * RT-3 (C4, partner hopping): [userId] is still cooling down from their latest unlink. Only links that
     * were actually active count (R4). The wait grows with the unlinks in the last 90 days: the first
     * [linkActivationCooldown] (7 days), the second 14, the third and later 30, counted from the latest.
     */
    private suspend fun inLinkCooldown(userId: UUID): Boolean {
        val now = clock.instant()
        val unlinks = repository.recentUnlinkTimes(userId, now.minus(UNLINK_COUNT_WINDOW))
        val latest = unlinks.maxOrNull() ?: return false
        val wait =
            when (unlinks.size) {
                1 -> linkActivationCooldown
                2 -> SECOND_UNLINK_COOLDOWN
                else -> REPEAT_UNLINK_COOLDOWN
            }
        return latest.plus(wait).isAfter(now)
    }

    /**
     * RT-3 (C1): the caller's own photo and gender, each with its own code and copy. The caller is signed
     * in, so their account is active; that part of [ProfileLinkReadiness] matters only for the inviter.
     */
    private suspend fun requireOwnLinkReadiness(userId: UUID) {
        val readiness = repository.linkReadiness(userId)
        if (!readiness.hasApprovedPhoto) throw ProfileLinkException("PROFILE_LINK_PHOTO_REQUIRED")
        if (!readiness.hasGender) throw ProfileLinkException("PROFILE_LINK_GENDER_REQUIRED")
    }

    /**
     * RT-3 (R3, C1, C4): the inviter can still activate a link: not restricted (quarantine / terminate,
     * the tiers that block inviting), active with an approved photo and a declared gender, and not
     * cooling down from an unlink.
     */
    private suspend fun inviterCanActivate(inviterUserId: UUID): Boolean =
        riskPolicyService?.isSocialActionRestricted(inviterUserId) != true &&
            repository.linkReadiness(inviterUserId).ready &&
            !inLinkCooldown(inviterUserId)

    /**
     * RT-3 (C2, C4), after the link is active: a shared device is flagged on the link row and raised as
     * `link_device_overlap` on both accounts (never blocking: couples share phones); three or more
     * distinct partners in 90 days raise `partner_hopping` for that account.
     */
    private suspend fun raiseActivationSignals(
        inviterUserId: UUID,
        acceptorUserId: UUID,
    ) {
        if (repository.accountsShareDevice(inviterUserId, acceptorUserId)) {
            repository.markDeviceOverlap(inviterUserId, acceptorUserId)
            linkRiskSignalPublisher?.recordLinkDeviceOverlap(inviterUserId, acceptorUserId)
            linkRiskSignalPublisher?.recordLinkDeviceOverlap(acceptorUserId, inviterUserId)
        }
        val since = clock.instant().minus(PARTNER_HOPPING_WINDOW)
        for (userId in listOf(inviterUserId, acceptorUserId)) {
            val partners = repository.distinctPartnersActivatedSince(userId, since)
            if (partners >= PARTNER_HOPPING_THRESHOLD) {
                linkRiskSignalPublisher?.recordPartnerHopping(userId, partners, PARTNER_HOPPING_WINDOW.toDays())
            }
        }
    }

    private suspend fun ProfileLinksSummaryRecord.toDto(): ProfileLinksSummaryDto {
        val links = listOfNotNull(current) + incomingInvites + outgoingInvites
        val images = mediaImages.forAssetsOrOriginals(mediaAssetUrlResolver, links.map { it.otherPhotoMediaAssetId })
        return ProfileLinksSummaryDto(
            current = current?.toDto(images),
            incomingInvites = incomingInvites.map { it.toDto(images) },
            outgoingInvites = outgoingInvites.map { it.toDto(images) },
        )
    }

    private fun ProfileLinkRecord.toDto(images: MediaImageSet): ProfileLinkDto =
        ProfileLinkDto(
            linkId = linkId.toString(),
            otherUserId = otherUserId.toString(),
            otherDisplayName = otherDisplayName,
            otherPhotoUrl = images.tile(otherPhotoMediaAssetId)?.url,
            status = status,
            direction = direction,
            createdAt = createdAt.toString(),
            acceptedAt = acceptedAt?.toString(),
            unlinkedAt = unlinkedAt?.toString(),
        )

    private fun String.toUuidOrThrow(): UUID =
        runCatching { UUID.fromString(this) }.getOrElse {
            throw ProfileLinkException("INVALID_PROFILE_LINK_TARGET")
        }
}

class ProfileLinkException(
    val code: String,
) : RuntimeException(code)

private val LINK_ACTIVATION_COOLDOWN: Duration = Duration.ofDays(7)

/** RT-1 (R6): after a decline, the same requester can't invite the same person again for this long. */
private val LINK_DECLINE_COOLDOWN: Duration = Duration.ofDays(7)

/** RT-1 (R6): the one refusal of an invite for anything about the target. */
const val LINK_INVITE_NOT_AVAILABLE = "LINK_INVITE_NOT_AVAILABLE"

/**
 * SEC-5 (#43): pending outgoing invites a requester may hold at once. A partner can always invite them
 * instead: incoming invites never count.
 */
const val MAX_PENDING_OUTGOING_INVITES = 3

/**
 * SEC-5 (#43, review #10): an invite unanswered this long (since it was sent or re-sent) has expired, everywhere:
 * the target no longer sees it or can accept it, it leaves the sender's outgoing list and pending cap, and
 * the pair can invite each other again at once (the expired row is ended as a system decline). There is no
 * withdraw action, so expiry is what frees a mistaken invite (SEC-7 kept it that way: a block, an unmatch or
 * hiding the target also ends it at accept time, and a block ends it at once).
 */
const val PENDING_INVITE_WINDOW_DAYS = 7

/** SQL: a pending invite row that has not expired ([PENDING_INVITE_WINDOW_DAYS]); [prefix] is a table alias plus dot. */
internal fun livePendingInviteSql(prefix: String = ""): String =
    "${prefix}status = 'pending' AND ${prefix}unlinked_at IS NULL " +
        "AND ${prefix}updated_at > now() - make_interval(days => $PENDING_INVITE_WINDOW_DAYS)"

/** SEC-5 (#43): about the requester only (their own pending invites), so told plainly. */
const val PROFILE_LINK_PENDING_LIMIT = "PROFILE_LINK_PENDING_LIMIT"
const val PROFILE_LINK_RATE_LIMITED = "RATE_LIMITED"

/** RT-3 (R3, C1): the one refusal of an accept for anything about the inviter. */
const val LINK_ACCEPT_NOT_AVAILABLE = "LINK_ACCEPT_NOT_AVAILABLE"

/** RT-3 (C4): unlinks within this window count toward the escalating cooldown. */
private val UNLINK_COUNT_WINDOW: Duration = Duration.ofDays(90)
private val SECOND_UNLINK_COOLDOWN: Duration = Duration.ofDays(14)
private val REPEAT_UNLINK_COOLDOWN: Duration = Duration.ofDays(30)

/** RT-3 (C4): `partner_hopping` at this many distinct partners activated within the window. */
private const val PARTNER_HOPPING_THRESHOLD = 3
private val PARTNER_HOPPING_WINDOW: Duration = Duration.ofDays(90)
