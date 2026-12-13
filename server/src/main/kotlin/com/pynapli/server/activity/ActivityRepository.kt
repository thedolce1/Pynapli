package com.pynapli.server.activity

import java.time.Instant
import java.util.UUID

interface ActivityRepository {
    suspend fun recordProfileView(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean

    suspend fun recordFlirt(
        senderUserId: UUID,
        targetUserId: UUID,
        source: String? = null,
    ): Boolean

    suspend fun recordAlbumRequest(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): Boolean

    /**
     * RT-1 (red team R11): the target's "Who can like me" admits [actorUserId], read exactly as a Swipe like
     * reads it (SwipeMutualMatchSql.likesFromAdmitsSql), or the pair has matched (a match is consent both
     * ways). Gates flirts and private album requests. True in test fakes.
     */
    suspend fun likesFromAdmits(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean = true

    suspend fun recordSwipeInterest(
        actorUserId: UUID,
        targetUserId: UUID,
        eventType: String,
        metadataJson: String = "{}",
    ): Boolean

    suspend fun recordMatch(
        recipientUserId: UUID,
        actorUserId: UUID,
        matchId: UUID,
    ): Boolean

    suspend fun recordPartnerChatInvite(
        inviterUserId: UUID,
        inviteeUserId: UUID,
        conversationId: UUID,
    ): Boolean

    /** The owner granted the requester access to their private album. True if a card was written. */
    suspend fun recordAlbumGranted(
        ownerUserId: UUID,
        requesterUserId: UUID,
    ): Boolean = false

    /**
     * AC-6 (plan AC-9, founder Q2): a linked partner's Playing Tonight proposal, one Requests row for the partner
     * [recipientUserId] (actor = the proposer). Idempotent per (recipient, sessionId). True if a row was written.
     */
    suspend fun recordTonightInvite(
        recipientUserId: UUID,
        actorUserId: UUID,
        sessionId: UUID,
    ): Boolean = false

    /**
     * Record a Psync session card (psync_invite/psync_recap) for [recipientUserId].
     * Idempotent per (recipient, eventType, sessionId). Returns true if a new row was inserted.
     */
    suspend fun recordPsyncSessionEvent(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
        sessionId: UUID,
    ): Boolean = false

    suspend fun getAlbumRequestEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): AlbumRequestEventRecord?

    suspend fun listActivity(query: ActivityFeedQuery): List<ActivityEventRecord>

    suspend fun getActivitySummary(recipientUserId: UUID): ActivitySummaryRecord

    /**
     * AC-2 badges (capped counts): the summary, also counting the unseen flirts and likes inside a capped plan's
     * reveal window ([revealedEventIds]; ActivitySummaryRecord.revealedFlirtCount/revealedLikeCount). Default for
     * fakes: no row is revealed.
     */
    suspend fun getActivitySummary(
        recipientUserId: UUID,
        revealedEventIds: Set<UUID>,
    ): ActivitySummaryRecord = getActivitySummary(recipientUserId)

    /** The id form of seen; a couple card's lead id also marks its folded partner (A7). Counts only [eventIds]. */
    suspend fun markActivityEventsSeen(
        recipientUserId: UUID,
        eventIds: Set<UUID>,
    ): Int

    /**
     * AC-2 badges (A5), the tab watermark: every row of [eventTypes] that occurred at or before [through] (clamped
     * to now) is marked seen, gated rows included. Returns the rows marked, server-internal only (the API never
     * echoes it; it decides whether other devices hear a "seen" delta). No-op default for fakes that don't model it.
     */
    suspend fun markActivityTabSeen(
        recipientUserId: UUID,
        eventTypes: Set<String>,
        through: Instant,
    ): Int = 0

    /**
     * AC-2 badges (A5): the feed's seenThrough, the database clock, read once before
     * the page's list read. Rows are stamped with the same clock (their transaction's start), so a row arriving
     * after the read has a later time and stays unseen. Never derived from stored rows: a row-derived value
     * would time gated, blocked or hidden actors' activity.
     */
    suspend fun databaseNow(): Instant = Instant.now()

    suspend fun dismissActivityEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): Boolean
}

data class ActivityFeedQuery(
    val recipientUserId: UUID,
    val eventTypes: Set<String>,
    val limit: Int,
    val cursor: ActivityCursorAnchor?,
    // AC-2 (A2): read the capped plan's reveal window instead of the feed (JdbcActivityFeedSql.REVEAL_WINDOW_QUERY):
    // every row the recipient themself removed is read too (dismissed, hidden by an unmatch, an actor they
    // blocked or hid), so none of them frees a slot. Only the reveal window sets it.
    val revealWindow: Boolean = false,
    // AC-2: on a capped plan, rows of these types are listed only when their id is in [revealedEventIds] (the
    // reveal window), so a gated like, flirt or view is never read, anchored on or counted by a page.
    val gatedEventTypes: Set<String> = emptySet(),
    val revealedEventIds: Set<UUID> = emptySet(),
)

data class ActivityCursorAnchor(
    val occurredAt: Instant,
    val eventId: UUID,
    val seenCount: Int,
    // P-3b R3: events past the anchor already shown on an earlier page (a couple card's folded partner),
    // left out of the next page so they never come back as a row of their own.
    val consumedEventIds: Set<UUID> = emptySet(),
)

data class ActivityEventRecord(
    val eventId: UUID,
    val type: String,
    val actorUserId: UUID,
    val actorDisplayName: String,
    val actorProfilePhotoMediaAssetId: UUID?,
    val count: Int,
    val occurredAt: Instant,
    val seen: Boolean,
    val showDistance: Boolean,
    val distanceMeters: Double?,
    val albumRequestStatus: String?,
    val matchId: String?,
    val conversationId: String?,
    val source: String? = null,
    // The Psync session a psync_* item is about, so the client can open that session.
    val psyncSessionId: String? = null,
    // A like made together in Psync: the actor's linked partner, who liked the recipient too.
    val pairUserId: UUID? = null,
    val pairDisplayName: String? = null,
    val pairSessionId: String? = null,
    // pineapple_like: the note the sender added, if any.
    val noteText: String? = null,
    // P-3b R4 (likes only, null otherwise): the like can still be answered (live, pair never unmatched),
    // and the pair already matched.
    val likeLive: Boolean? = null,
    val likeMatched: Boolean? = null,
) {
    /** P-3b: a like row's Like back state: answerable (live and not matched), matched, or neither (lapsed). */
    val likeAnswerable: Boolean? get() = likeLive?.let { live -> live && likeMatched != true }
}

fun ActivityEventRecord.toCursorAnchor(
    seenCount: Int,
    consumedEventIds: Set<UUID> = emptySet(),
): ActivityCursorAnchor =
    ActivityCursorAnchor(
        occurredAt = occurredAt,
        eventId = eventId,
        seenCount = seenCount,
        consumedEventIds = consumedEventIds,
    )

data class AlbumRequestEventRecord(
    val eventId: UUID,
    val ownerUserId: UUID,
    val requesterUserId: UUID,
)

data class ActivitySummaryRecord(
    val profileViewCount: Int,
    val flirtCount: Int,
    val likeCount: Int,
    val albumRequestCount: Int,
    val partnerInviteCount: Int,
    val latestBadgeOccurredAt: Instant?,
    // AC-2 badges (A16): a still-open Psync invite and an album grant badge too (ActivityBadgeRules).
    val psyncInviteCount: Int = 0,
    val albumGrantedCount: Int = 0,
    // AC-2 badges (capped counts): the unseen flirts and likes inside the reveal window the summary was asked about.
    val revealedFlirtCount: Int = 0,
    val revealedLikeCount: Int = 0,
    // AC-8 (A15): the newest unseen badge row on the Flirts and on the Requests tab (server-internal: the summary says
    // only which tab is newer, ActivitySummaryDto.latestBadgeTab).
    val latestFlirtsBadgeAt: Instant? = null,
    val latestRequestsBadgeAt: Instant? = null,
) {
    /** AC-8 (A15): the client tab holding the newest unseen badge row ("flirts" on a tie), or null when nothing is unseen. */
    val latestBadgeTab: String?
        get() {
            val flirts = latestFlirtsBadgeAt
            val requests = latestRequestsBadgeAt
            return when {
                flirts == null && requests == null -> null
                requests == null -> ActivityFeedTab.FLIRTS.value
                flirts == null -> ActivityFeedTab.REQUESTS.value
                flirts >= requests -> ActivityFeedTab.FLIRTS.value
                else -> ActivityFeedTab.REQUESTS.value
            }
        }

    // Matches are not in the badge: Activity has no Matches tab (they live in the Messages
    // new-matches rail), so no client loads a match row to mark it seen and it would never clear.
    // One term per JdbcActivitySummarySql.BADGE_COUNT_COLUMNS entry.
    val badgeCount: Int
        get() = flirtCount + likeCount + albumRequestCount + partnerInviteCount + psyncInviteCount + albumGrantedCount
}
