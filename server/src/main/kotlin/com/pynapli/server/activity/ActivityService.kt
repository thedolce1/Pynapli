package com.pynapli.server.activity

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaService
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.activity.ActivityBadgeRules
import com.pynapli.shared.network.dto.ActivityFeedResponseDto
import com.pynapli.shared.network.dto.ActivitySummaryDto
import com.pynapli.shared.network.dto.DismissActivityEventResponseDto
import com.pynapli.shared.network.dto.MarkActivitySeenResponseDto
import com.pynapli.shared.network.dto.RequestAlbumAccessResponseDto
import com.pynapli.shared.network.dto.RespondAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SendFlirtResponseDto
import java.util.UUID

class ActivityService(
    repository: ActivityRepository,
    mediaService: MediaService? = null,
    mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    blockRepository: BlockRepository? = null,
    notificationPublisher: NotificationPublisher? = null,
    rateLimitService: RateLimitService? = null,
    riskPolicyService: RiskPolicyService? = null,
    subscriptionService: SubscriptionService? = null,
    activityBroadcaster: ActivityBroadcaster? = null,
    cursorCodec: ActivityCursorCodec = ActivityCursorCodec("pynapli-local-dev-activity-cursor-secret"),
    // "Hide from people you know": realtime deltas an actor causes never reach someone they hide from,
    // and that person can't flirt with or request the album of the actor by a stale id. The feed and
    // counts apply the rule in SQL (JdbcActivityRepository's contact block tokens).
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G2-2: actor photos on rows use the Grid thumbnail when ready, with stable cache keys.
    mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
    // G3-C: reaching people in another city is Select (DestinationReachPolicy).
    destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // Unmatch (S2-1): an unmatched pair can't flirt or request albums; late side effects stay out.
    unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
    // AC-8 (A21): the actor's online dot, through the Grid's presence gate (core.presenceVisibility). Without both,
    // nobody shows online.
    presenceService: com.pynapli.server.presence.PresenceService? = null,
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
    // SEC-5 review: Activity dots only for actors the recipient may follow (JdbcGridPresenceWatchScope).
    presenceFollowScope: com.pynapli.server.presence.GridPresenceWatchScope? = null,
) {
    private val seenBroadcaster: ActivityBroadcaster? = activityBroadcaster

    private val signalActions =
        ActivitySignalActions(
            repository = repository,
            mediaService = mediaService,
            blockRepository = blockRepository,
            notificationPublisher = notificationPublisher,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            activityBroadcaster = activityBroadcaster,
            contactBlockVisibility = contactBlockVisibility,
            destinationReachPolicy = destinationReachPolicy,
            unmatchLookup = unmatchLookup,
        )
    private val feedActions =
        ActivityFeedActions(
            repository = repository,
            mediaAssetUrlResolver = mediaAssetUrlResolver,
            blockRepository = blockRepository,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            cursorCodec = cursorCodec,
            contactBlockVisibility = contactBlockVisibility,
            mediaImages = mediaImages,
            presenceService = presenceService,
            presenceVisibility = presenceVisibility,
            presenceFollowScope = presenceFollowScope,
        )
    private val managementActions =
        ActivityManagementActions(
            repository = repository,
            mediaService = mediaService,
        )

    suspend fun recordProfileView(
        viewerUserId: UUID,
        targetUserId: UUID,
    ) {
        signalActions.recordProfileView(
            viewerUserId = viewerUserId,
            targetUserId = targetUserId,
        )
    }

    suspend fun sendFlirt(
        senderUserId: UUID,
        targetUserId: UUID,
        source: String? = null,
    ): SendFlirtResponseDto =
        signalActions.sendFlirt(
            senderUserId = senderUserId,
            targetUserId = targetUserId,
            source = source,
        )

    suspend fun requestAlbumAccess(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): RequestAlbumAccessResponseDto =
        signalActions.requestAlbumAccess(
            requesterUserId = requesterUserId,
            targetUserId = targetUserId,
        )

    /**
     * [pairUserId]/[pairSessionId]: a like the actor made together with their linked partner in a
     * Psync session, where the partner liked the same person; the feed shows the two as one.
     */
    suspend fun recordSwipeInterest(
        actorUserId: UUID,
        targetUserId: UUID,
        eventType: String,
        pairUserId: UUID? = null,
        pairSessionId: UUID? = null,
    ): Boolean =
        // True when the like may be shown to the target (no block, unmatch or risk hold): the like push
        // follows the same gate (MatchSideEffectDelivery).
        signalActions.recordSwipeInterest(
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            eventType = eventType,
            metadataJson =
                if (pairUserId != null && pairSessionId != null) {
                    "{\"pairUserId\":\"$pairUserId\",\"pairSessionId\":\"$pairSessionId\"}"
                } else {
                    "{}"
                },
        )

    suspend fun recordMatch(
        userA: UUID,
        userB: UUID,
        matchId: UUID,
    ) {
        signalActions.recordMatch(
            userA = userA,
            userB = userB,
            matchId = matchId,
        )
    }

    suspend fun recordPartnerChatInvite(
        inviterUserId: UUID,
        inviteeUserId: UUID,
        conversationId: UUID,
    ) {
        signalActions.recordPartnerChatInvite(
            inviterUserId = inviterUserId,
            inviteeUserId = inviteeUserId,
            conversationId = conversationId,
        )
    }

    /** True only when the partner's Requests row was written (see ActivitySignalActions.recordTonightInvite). */
    suspend fun recordTonightInvite(
        proposerUserId: UUID,
        partnerUserId: UUID,
        sessionId: UUID,
    ): Boolean =
        signalActions.recordTonightInvite(
            proposerUserId = proposerUserId,
            partnerUserId = partnerUserId,
            sessionId = sessionId,
        )

    suspend fun recordPsyncSessionEvent(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
        sessionId: UUID,
    ) {
        signalActions.recordPsyncSessionEvent(
            recipientUserId = recipientUserId,
            actorUserId = actorUserId,
            eventType = eventType,
            sessionId = sessionId,
        )
    }

    suspend fun respondToAlbumAccessRequest(
        ownerUserId: UUID,
        eventId: UUID,
        approve: Boolean,
    ): RespondAlbumAccessResponseDto =
        managementActions
            .respondToAlbumAccessRequest(
                ownerUserId = ownerUserId,
                eventId = eventId,
                approve = approve,
                onGranted = { requesterUserId -> signalActions.recordAlbumGranted(ownerUserId, requesterUserId) },
            ).also { publishSeen(ownerUserId) }

    suspend fun dismissActivityEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): DismissActivityEventResponseDto =
        managementActions
            .dismissActivityEvent(
                recipientUserId = recipientUserId,
                eventId = eventId,
            ).also { publishSeen(recipientUserId) }

    /** AC-2 badges: on a capped plan the counts are clamped so they never tell how many gated people acted. */
    suspend fun getActivitySummary(recipientUserId: UUID): ActivitySummaryDto =
        managementActions.getActivitySummary(
            recipientUserId = recipientUserId,
            cap = feedActions.summaryRevealCap(recipientUserId),
        )

    suspend fun markActivityEventsSeen(
        recipientUserId: UUID,
        eventIdTexts: List<String>,
    ): MarkActivitySeenResponseDto =
        managementActions
            .markActivityEventsSeen(
                recipientUserId = recipientUserId,
                eventIdTexts = eventIdTexts,
            ).also { response -> if (response.markedCount > 0) publishSeen(recipientUserId) }

    /**
     * AC-2 badges (A5): POST /v1/activity/seen {tab, through}, the tab watermark (ActivityManagementActions). The
     * response never counts (markedCount = 0: a count would tell a capped member how many gated rows it cleared); the
     * internal count only decides whether the member's other devices hear a "seen" delta.
     */
    suspend fun markActivityTabSeen(
        recipientUserId: UUID,
        tabText: String,
        throughText: String?,
    ): MarkActivitySeenResponseDto {
        val marked =
            managementActions.markActivityTabSeen(
                recipientUserId = recipientUserId,
                tabText = tabText,
                throughText = throughText,
            )
        if (marked > 0) publishSeen(recipientUserId)
        return MarkActivitySeenResponseDto(markedCount = 0)
    }

    /**
     * AC-2 badges: the member's badge changed on one device (seen, dismiss, album answer), so their other devices'
     * Activity sockets get a content-free "seen" delta (no ids, no counts) and refetch the summary. Never a banner.
     * Seen and dismiss publish only when a row actually changed, so a no-op open stays silent.
     */
    private suspend fun publishSeen(recipientUserId: UUID) {
        seenBroadcaster.publishActivityDelta(recipientUserId, ActivityBadgeRules.SEEN_DELTA_TYPE)
    }

    suspend fun listActivity(
        recipientUserId: UUID,
        limit: Int = ACTIVITY_DEFAULT_LIMIT,
        tabText: String? = null,
        cursorText: String? = null,
    ): ActivityFeedResponseDto =
        feedActions.listActivity(
            recipientUserId = recipientUserId,
            limit = limit,
            tabText = tabText,
            cursorText = cursorText,
        )

    companion object {
        const val ACTIVITY_SOURCE_PLAYING_TONIGHT = ACTIVITY_SOURCE_PLAYING_TONIGHT_VALUE
    }
}
