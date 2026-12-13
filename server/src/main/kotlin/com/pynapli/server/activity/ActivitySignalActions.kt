package com.pynapli.server.activity

import com.pynapli.server.media.MediaException
import com.pynapli.server.media.MediaService
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.RequestAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SendFlirtResponseDto
import java.util.UUID

internal class ActivitySignalActions(
    private val repository: ActivityRepository,
    private val mediaService: MediaService?,
    private val blockRepository: BlockRepository?,
    private val notificationPublisher: NotificationPublisher?,
    private val rateLimitService: RateLimitService?,
    private val riskPolicyService: RiskPolicyService?,
    private val activityBroadcaster: ActivityBroadcaster?,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G3-C: Sparks and album requests toward another city need Select; views from a browser are not
    // recorded there (DestinationReachPolicy).
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // Unmatch (S2-1, founder decision 2026-12-01): an unmatched pair can't flirt with or request each
    // other's album (the same neutral refusal as a block); they still see each other on the Grid.
    private val unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
) {
    private suspend fun isUnmatched(
        a: UUID,
        b: UUID,
    ): Boolean = unmatchLookup?.isUnmatched(a, b) == true

    /**
     * The realtime refresh hint for [recipientUserId], unless [actorUserId] hides from them ("Hide from
     * people you know"). The row is written either way (the actor's own view never changes); the
     * recipient's reads leave it out, and so does this hint.
     */
    private suspend fun publishDelta(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
    ) {
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId = recipientUserId, otherUserId = actorUserId) == true) return
        activityBroadcaster.publishActivityDelta(recipientUserId, eventType)
    }

    /**
     * G3-C: someone in another city needs Select (DestinationReachPolicy); refusals are capped. Only
     * ties the actor can see count: a Spark or view they received is not one (it would reveal the paid
     * Activity list), so replying to a far Spark with a Spark needs Select too.
     */
    private suspend fun requireWithinReach(
        actorUserId: UUID,
        targetUserId: UUID,
    ) {
        when (destinationReachPolicy?.decide(actorUserId, targetUserId)) {
            com.pynapli.server.location.DestinationReachDecision.SELECT_REQUIRED -> throw ActivityException("DESTINATION_SELECT_REQUIRED")
            com.pynapli.server.location.DestinationReachDecision.RATE_LIMITED -> throw ActivityException("RATE_LIMITED")
            else -> Unit
        }
    }

    /** True when [targetUserId] hides from [actorUserId]: the actor can't reach them by a stale id. */
    private suspend fun targetHidesFrom(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean = contactBlockVisibility?.isHiddenFrom(viewerUserId = actorUserId, otherUserId = targetUserId) == true

    suspend fun recordProfileView(
        viewerUserId: UUID,
        targetUserId: UUID,
    ) {
        if (viewerUserId == targetUserId) return
        if (blockRepository?.isBlockedEitherWay(viewerUserId, targetUserId) == true) return
        // Backstop (the profile fetch already answers PROFILE_NOT_FOUND): no view of someone hiding from the viewer.
        if (targetHidesFrom(viewerUserId, targetUserId)) return
        if (riskPolicyService?.shouldSuppressPassiveActivity(viewerUserId) == true) return
        // G3-C: opening a profile while browsing another city never announces the browser there
        // (Viewed Me, its push). Any plan; a Travel-mode viewer is already in reach where they travel.
        if (destinationReachPolicy?.isBeyondRealReach(viewerUserId, targetUserId) == true) return
        if (rateLimitService?.check(viewerUserId, RateLimitedAction.PROFILE_VIEW)?.allowed == false) return
        if (!repository.recordProfileView(viewerUserId, targetUserId)) return
        publishDelta(recipientUserId = targetUserId, actorUserId = viewerUserId, eventType = "profile_view")
        // AC-1: who viewed is a paid Viewed Me reveal, so the push carries no viewer (ANONYMOUS_ACTOR_KINDS);
        // the actor stays on the server's notification row only (throttle, contact hide).
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = targetUserId,
                actorUserId = viewerUserId,
                kind = NotificationKind.PROFILE_VIEW,
                subjectId = null,
                idempotencyKey = "profile_view:$targetUserId:$viewerUserId",
                payload = activityNotificationPayload(eventType = "profile_view"),
            ),
        )
    }

    suspend fun sendFlirt(
        senderUserId: UUID,
        targetUserId: UUID,
        source: String? = null,
    ): SendFlirtResponseDto {
        if (senderUserId == targetUserId) throw ActivityException("INVALID_FLIRT_TARGET")
        if (riskPolicyService?.isSocialActionRestricted(senderUserId) == true) {
            throw ActivityException("RISK_RESTRICTED")
        }
        if (blockRepository?.isBlockedEitherWay(senderUserId, targetUserId) == true) {
            throw ActivityException("FLIRT_NOT_ALLOWED")
        }
        if (targetHidesFrom(senderUserId, targetUserId)) throw ActivityException("FLIRT_NOT_ALLOWED")
        if (isUnmatched(senderUserId, targetUserId)) throw ActivityException("FLIRT_NOT_ALLOWED")
        // RT-1 (R11): "Who can like me" gates a flirt as it gates a like, with this endpoint's one refusal.
        if (!repository.likesFromAdmits(senderUserId, targetUserId)) throw ActivityException("FLIRT_NOT_ALLOWED")
        if (rateLimitService?.check(senderUserId, RateLimitedAction.FLIRT)?.allowed == false) {
            throw ActivityException("RATE_LIMITED")
        }
        // G3-C: after every other refusal, so the only extra thing it can say is what the Grid says.
        requireWithinReach(senderUserId, targetUserId)
        // Only the deliberate Playing Tonight origin is recognised; anything else is dropped to
        // null so an arbitrary client-supplied label can never leak into the recipient's feed.
        val normalizedSource = source?.takeIf { it == ACTIVITY_SOURCE_PLAYING_TONIGHT_VALUE }
        if (!repository.recordFlirt(senderUserId, targetUserId, normalizedSource)) {
            throw ActivityException("FLIRT_NOT_ALLOWED")
        }
        contactBlockVisibility?.noteActToward(senderUserId, targetUserId)
        publishDelta(recipientUserId = targetUserId, actorUserId = senderUserId, eventType = "flirt")
        // AC-1: who flirted is a paid Flirts reveal, so the push carries no sender (ANONYMOUS_ACTOR_KINDS).
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = targetUserId,
                actorUserId = senderUserId,
                kind = NotificationKind.FLIRT,
                subjectId = null,
                idempotencyKey = "flirt:$senderUserId:$targetUserId",
                payload = activityNotificationPayload(eventType = "flirt"),
            ),
        )
        return SendFlirtResponseDto(sent = true)
    }

    suspend fun requestAlbumAccess(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): RequestAlbumAccessResponseDto {
        if (requesterUserId == targetUserId) throw ActivityException("INVALID_ALBUM_REQUEST_TARGET")
        if (riskPolicyService?.isSocialActionRestricted(requesterUserId) == true) {
            throw ActivityException("RISK_RESTRICTED")
        }
        if (blockRepository?.isBlockedEitherWay(requesterUserId, targetUserId) == true) {
            throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        }
        if (targetHidesFrom(requesterUserId, targetUserId)) throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        if (isUnmatched(requesterUserId, targetUserId)) throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        // RT-1 (R11): "Who can like me" gates an album request as it gates a like, with this endpoint's one refusal.
        if (!repository.likesFromAdmits(requesterUserId, targetUserId)) throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        if (rateLimitService?.check(requesterUserId, RateLimitedAction.ALBUM_REQUEST)?.allowed == false) {
            throw ActivityException("RATE_LIMITED")
        }
        requireWithinReach(requesterUserId, targetUserId)
        if (!repository.recordAlbumRequest(requesterUserId, targetUserId)) {
            throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        }
        val mediaRequested =
            runCatching {
                mediaService?.requestPrivateAlbumAccess(
                    requesterUserId = requesterUserId,
                    ownerUserId = targetUserId,
                ) ?: true
            }.getOrElse { error ->
                if (error is MediaException) throw ActivityException(error.code)
                throw error
            }
        if (!mediaRequested) throw ActivityException("ALBUM_REQUEST_NOT_ALLOWED")
        contactBlockVisibility?.noteActToward(requesterUserId, targetUserId)
        publishDelta(recipientUserId = targetUserId, actorUserId = requesterUserId, eventType = "album_request")
        // AC-1: the requester is shown in Requests, never on the push (ANONYMOUS_ACTOR_KINDS).
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = targetUserId,
                actorUserId = requesterUserId,
                kind = NotificationKind.ALBUM_REQUEST,
                subjectId = null,
                idempotencyKey = "album_request:$requesterUserId:$targetUserId",
                payload = activityNotificationPayload(eventType = "album_request"),
            ),
        )
        return RequestAlbumAccessResponseDto(requested = true)
    }

    suspend fun recordSwipeInterest(
        actorUserId: UUID,
        targetUserId: UUID,
        eventType: String,
        metadataJson: String = "{}",
    ): Boolean {
        if (actorUserId == targetUserId) return false
        if (eventType !in ACTIVITY_SWIPE_INTEREST_EVENT_TYPES) throw ActivityException("INVALID_ACTIVITY_EVENT_TYPE")
        if (blockRepository?.isBlockedEitherWay(actorUserId, targetUserId) == true) return false
        if (isUnmatched(actorUserId, targetUserId)) return false
        if (riskPolicyService?.isSocialActionRestricted(actorUserId) == true) return false
        if (repository.recordSwipeInterest(actorUserId, targetUserId, eventType, metadataJson)) {
            publishDelta(recipientUserId = targetUserId, actorUserId = actorUserId, eventType = eventType)
        }
        // S2-6a: the like may be shown (a repeat row is still a like the recipient has): its push may go.
        return true
    }

    suspend fun recordMatch(
        userA: UUID,
        userB: UUID,
        matchId: UUID,
    ) {
        if (userA == userB) return
        if (blockRepository?.isBlockedEitherWay(userA, userB) == true) return
        // A match side effect delivered after an unmatch never puts the match back in Activity.
        if (isUnmatched(userA, userB)) return
        if (repository.recordMatch(recipientUserId = userA, actorUserId = userB, matchId = matchId)) {
            publishDelta(recipientUserId = userA, actorUserId = userB, eventType = "match")
        }
        if (repository.recordMatch(recipientUserId = userB, actorUserId = userA, matchId = matchId)) {
            publishDelta(recipientUserId = userB, actorUserId = userA, eventType = "match")
        }
    }

    suspend fun recordPartnerChatInvite(
        inviterUserId: UUID,
        inviteeUserId: UUID,
        conversationId: UUID,
    ) {
        if (inviterUserId == inviteeUserId) return
        if (blockRepository?.isBlockedEitherWay(inviterUserId, inviteeUserId) == true) return
        if (riskPolicyService?.isSocialActionRestricted(inviterUserId) == true) return
        if (repository.recordPartnerChatInvite(inviterUserId, inviteeUserId, conversationId)) {
            publishDelta(recipientUserId = inviteeUserId, actorUserId = inviterUserId, eventType = "partner_chat_invite")
        }
    }

    /**
     * ACTIVITY_SPEC "Private Album Grant": the owner approved a request, so tell the requester they
     * can now see the album. A denial stays silent on purpose: nobody is told they were turned down.
     */
    suspend fun recordAlbumGranted(
        ownerUserId: UUID,
        requesterUserId: UUID,
    ) {
        if (ownerUserId == requesterUserId) return
        if (blockRepository?.isBlockedEitherWay(ownerUserId, requesterUserId) == true) return
        if (!repository.recordAlbumGranted(ownerUserId, requesterUserId)) return
        publishDelta(recipientUserId = requesterUserId, actorUserId = ownerUserId, eventType = "album_granted")
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = requesterUserId,
                actorUserId = ownerUserId,
                kind = NotificationKind.ALBUM_GRANTED,
                subjectId = ownerUserId,
                idempotencyKey = "album_granted:$ownerUserId:$requesterUserId:${System.currentTimeMillis() / ALBUM_GRANT_PUSH_WINDOW_MILLIS}",
                payload =
                    activityNotificationPayload(
                        eventType = "album_granted",
                        extra = mapOf("ownerUserId" to ownerUserId.toString()),
                    ),
            ),
        )
    }

    /**
     * AC-6 (plan AC-9, founder Q2): the partner's one Requests row for a together proposal (never paywalled; served
     * only until answered). The push is sent separately by the Tonight proposal, as before. True only when the row was
     * written (and its delta published): the proposal marks its push banner-covered only then.
     */
    suspend fun recordTonightInvite(
        proposerUserId: UUID,
        partnerUserId: UUID,
        sessionId: UUID,
    ): Boolean {
        if (proposerUserId == partnerUserId) return false
        if (blockRepository?.isBlockedEitherWay(proposerUserId, partnerUserId) == true) return false
        val written = repository.recordTonightInvite(recipientUserId = partnerUserId, actorUserId = proposerUserId, sessionId = sessionId)
        if (written) {
            publishDelta(recipientUserId = partnerUserId, actorUserId = proposerUserId, eventType = "tonight_invite")
        }
        return written
    }

    suspend fun recordPsyncSessionEvent(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
        sessionId: UUID,
    ) {
        if (recipientUserId == actorUserId) return
        if (blockRepository?.isBlockedEitherWay(recipientUserId, actorUserId) == true) return
        if (repository.recordPsyncSessionEvent(recipientUserId, actorUserId, eventType, sessionId)) {
            publishDelta(recipientUserId = recipientUserId, actorUserId = actorUserId, eventType = eventType)
        }
    }
}

// One album-shared push per owner -> requester per day, however often access is toggled.
private const val ALBUM_GRANT_PUSH_WINDOW_MILLIS = 24L * 60 * 60 * 1000
