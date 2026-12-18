package com.pynapli.server.tonight.checkin

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.tonight.JdbcTonightFeedRepository
import com.pynapli.server.tonight.TONIGHT_MODE_TOGETHER
import com.pynapli.server.tonight.TonightCheckInHooks
import com.pynapli.server.tonight.TonightFeedMatch
import com.pynapli.server.tonight.TonightFeedRepository
import com.pynapli.server.tonight.TonightRowVisibility
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.server.tonight.TonightSessionRepository
import com.pynapli.server.tonight.toDto
import com.pynapli.server.tonight.venues.TonightVenueCrowd
import com.pynapli.shared.network.dto.CurrentTonightSessionDto
import com.pynapli.shared.network.dto.TonightCheckInDto
import com.pynapli.shared.network.dto.TonightCheckInRequestDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import com.pynapli.shared.network.dto.TonightVenueCrowdBuckets
import com.pynapli.shared.network.dto.UpdateTonightCheckInRequestDto
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.time.Clock
import java.util.Random
import java.util.UUID

/**
 * Tonight venue check-in authority (T4b, PLAYING_TONIGHT_SPEC "Venue check-in (T4)", founder decisions
 * 2026-11-30). A check-in is a short-lived attachment to a LIVE session, never a public signal:
 *  - only photo-verified, unrestricted, non-incognito members, not flagged for location spoofing, whose
 *    own cell (reported within the last 10 minutes) is within 1.5 km of an active venue can check in;
 *    a together session's partner approves (under the same gates);
 *  - others checked in at the same venue (photo-verified, past their own delay, still nearby by a fresh
 *    report) see each other in "Here now", through the feed's exclusions ([TonightRowVisibility]), a
 *    partner the viewer may not see dropping the whole row; rows carry no distance, zone or bubble,
 *    and anyone else gets the same empty answer;
 *  - a verified viewer sees at most an anonymous bucketed crowd per venue, the same for every viewer;
 *  - checking in places the session by city for the rest of the session (never set back), and never
 *    touches its verified-only choice;
 *  - the row is deleted (no history) on every end; the venue is never logged, pushed or exported
 *    beyond the member's own current check-in.
 */
class TonightCheckInService internal constructor(
    private val repository: TonightCheckInRepository,
    private val sessionRepository: TonightSessionRepository,
    private val feedRepository: TonightFeedRepository,
    private val rowVisibility: TonightRowVisibility,
    private val rateLimitService: RateLimitService?,
    private val notificationPublisher: NotificationPublisher?,
    private val riskPolicyService: RiskPolicyService?,
    private val clock: Clock = Clock.systemUTC(),
    private val random: Random = SecureRandom(),
) : TonightCheckInHooks,
    TonightVenueCrowd {
    private val logger = LoggerFactory.getLogger(TonightCheckInService::class.java)
    private val crowdSnapshot = TonightCrowdSnapshot(random)

    suspend fun checkIn(
        userId: UUID,
        request: TonightCheckInRequestDto,
    ): CurrentTonightSessionDto {
        val venueId = parseId(request.venueId) ?: throw TonightSessionException(VENUE_NOT_FOUND)
        val delay = TonightCheckInRules.visibilityDelay(request.delay, random) ?: throw TonightSessionException(INVALID_DELAY)
        requireEligible(userId)
        val now = clock.instant()
        val session = repository.liveSessionFor(userId, now) ?: throw TonightSessionException(NO_LIVE_SESSION)
        // Fast path; the insert re-checks under the session lock.
        if (repository.findForSession(session.sessionId) != null) throw TonightSessionException(ALREADY_ACTIVE)
        val freshSince = now.minus(TonightCheckInRules.LOCATION_FRESHNESS)
        requireReach(repository.venueReach(userId, venueId, TonightCheckInRules.CHECK_IN_RADIUS_METERS, freshSince))
        requirePubliclyPlaced(session.sessionId, venueId)
        // Spent only once everything else passed; keyed by member, never by venue. The cooldown first,
        // so an attempt it refuses never costs one of the day's check-ins.
        // Its own code, so the app can say "recently" rather than "a lot today" (emulator walk 2026-12-01).
        spend(userId, RateLimitedAction.TONIGHT_CHECK_IN_COOLDOWN, refusal = COOLDOWN)
        spend(userId, RateLimitedAction.TONIGHT_CHECK_IN)

        val together = session.mode == TONIGHT_MODE_TOGETHER && session.participantUserIds.size > 1
        val outcome =
            repository.insert(
                NewTonightCheckIn(
                    sessionId = session.sessionId,
                    venueId = venueId,
                    ownerUserId = userId,
                    status = if (together) TonightCheckInRules.STATUS_PENDING_PARTNER else TonightCheckInRules.STATUS_LIVE,
                    checkedInAt = now,
                    visibleFrom = now.plus(delay),
                    hardExpiresAt = TonightCheckInRules.hardExpiresAt(now),
                    radiusMeters = TonightCheckInRules.CHECK_IN_RADIUS_METERS,
                    locationFreshSince = freshSince,
                ),
            )
        when (outcome) {
            TonightCheckInInsertOutcome.Inserted -> Unit
            TonightCheckInInsertOutcome.NoLiveSession -> throw TonightSessionException(NO_LIVE_SESSION)
            TonightCheckInInsertOutcome.AlreadyActive -> throw TonightSessionException(ALREADY_ACTIVE)
            TonightCheckInInsertOutcome.VenueNotFound -> throw TonightSessionException(VENUE_NOT_FOUND)
            TonightCheckInInsertOutcome.TooFar -> throw TonightSessionException(TOO_FAR)
            TonightCheckInInsertOutcome.LocationStale -> throw TonightSessionException(LOCATION_STALE)
        }
        if (together) {
            session.participantUserIds
                .filter { it != userId }
                .forEach { partner ->
                    tell(partner, userId, session.sessionId, NotificationKind.TONIGHT_CHECK_IN_PROPOSED, now.toEpochMilli())
                }
        }
        return current(userId)
    }

    /** Ends the caller's check-in at once (either partner, pending or live). Never limited; idempotent. */
    suspend fun checkOut(userId: UUID): CurrentTonightSessionDto {
        repository.checkOut(userId)
        return current(userId)
    }

    /** The partner approves a pending check-in, under the same gates as checking in. */
    suspend fun approve(userId: UUID): CurrentTonightSessionDto {
        val now = clock.instant()
        val pending = repository.findPendingForPartner(userId, now) ?: throw TonightSessionException(CHECK_IN_NOT_FOUND)
        requireEligible(userId)
        requireReach(
            repository.venueReach(
                userId,
                pending.venueId,
                TonightCheckInRules.CHECK_IN_RADIUS_METERS,
                now.minus(TonightCheckInRules.LOCATION_FRESHNESS),
            ),
        )
        requirePubliclyPlaced(pending.sessionId, pending.venueId)
        if (!repository.approve(pending.sessionId, userId, now)) throw TonightSessionException(CHECK_IN_NOT_FOUND)
        return current(userId)
    }

    /** The partner declines a pending check-in: deleted, and the proposer gets a neutral push. */
    suspend fun decline(userId: UUID): CurrentTonightSessionDto {
        val gone = repository.decline(userId) ?: throw TonightSessionException(CHECK_IN_NOT_FOUND)
        tell(gone.ownerUserId, userId, gone.sessionId, NotificationKind.TONIGHT_CHECK_IN_DECLINED, gone.checkedInAt.toEpochMilli())
        return current(userId)
    }

    /** Shows or hides the venue in the linked partner's safety view. Without a check-in: no change. */
    suspend fun update(
        userId: UUID,
        request: UpdateTonightCheckInRequestDto,
    ): CurrentTonightSessionDto {
        repository.setShareWithPartner(userId, request.shareVenueWithPartner)
        return current(userId)
    }

    /**
     * "Here now". The limit is spent first, so it never depends on co-presence; after that, anyone who
     * is not checked in (live, past their own delay, still nearby by a fresh report, photo-verified, on a
     * session the roster would list) at that venue gets exactly the same empty response, whatever the
     * venue id or body. A row whose owner OR partner the viewer may not see is dropped whole.
     */
    suspend fun roster(
        userId: UUID,
        rawVenueId: String?,
    ): TonightFeedResponseDto {
        spend(userId, RateLimitedAction.TONIGHT_VENUE_ROSTER)
        val venueId = rawVenueId?.let(::parseId) ?: return EMPTY_ROSTER
        val now = clock.instant()
        val freshSince = now.minus(TonightCheckInRules.LOCATION_FRESHNESS)
        val ownSessionId =
            repository.rosterGate(userId, venueId, now, TonightCheckInRules.PRESENCE_RADIUS_METERS, freshSince)
                ?: return EMPTY_ROSTER
        val viewerMatch = feedRepository.viewerMatchContext(userId, now)
        if (!viewerMatch.viewerPhotoVerified) return EMPTY_ROSTER
        // Both partners' exclusions: neither partner's phone may show someone hidden from the other.
        val ownParticipants = repository.liveSessionFor(userId, now)?.participantUserIds ?: listOf(userId)
        val exclusions = rowVisibility.exclusionsForAll(ownParticipants + userId)
        val rows =
            rowVisibility
                .visible(
                    feedRepository.feedAtVenues(
                        viewerUserId = userId,
                        venueIds = listOf(venueId),
                        limit = TonightCheckInRules.ROSTER_LIMIT,
                        now = now,
                        match = TonightFeedMatch(apply = true, viewer = viewerMatch, hiddenFromViewerIds = exclusions.hiddenFromViewerIds),
                        presenceRadiusMeters = TonightCheckInRules.PRESENCE_RADIUS_METERS,
                        locationFreshSince = freshSince,
                    ),
                    exclusions,
                    dropOnExcludedPartner = true,
                ).filter { it.sessionId != ownSessionId }
        if (rows.isEmpty()) return EMPTY_ROSTER
        // No location at all: no distance, zone or bubble key, and no bubbles.
        return TonightFeedResponseDto(items = rowVisibility.toItems(rows, exclusions, emptyMap(), withLocation = false, images = rowVisibility.imagesFor(rows)))
    }

    /**
     * T4a nearby list's crowd: per venue, how many sessions are checked in there and listable (past their
     * delay, every participant there by a fresh report, photo-verified, not incognito or restricted, the
     * owner passing the roster's listing gates), bucketed, never below 3. ANONYMOUS and the same for
     * every viewer: no viewer exclusions, no viewer match, the viewer's own session counted like any
     * other, so hiding, blocking or comparing accounts can never move it. Served from a per-venue
     * snapshot refreshed at a jittered 10-20 minutes ([TonightCrowdSnapshot]), so a member leaving (or
     * pausing, going incognito...) never moves it at once: arrivals already wait for their delay, and
     * now exits wait too. Photo-verified, non-incognito, unrestricted viewers only; everyone else gets
     * none.
     */
    override suspend fun crowdFor(
        viewerUserId: UUID,
        venueIds: List<UUID>,
    ): Map<UUID, String> {
        if (venueIds.isEmpty()) return emptyMap()
        val viewer = repository.memberState(viewerUserId)
        if (!viewer.photoVerified || viewer.incognito) return emptyMap()
        if (riskPolicyService?.isSocialActionRestricted(viewerUserId) == true) return emptyMap()
        val now = clock.instant()
        return crowdSnapshot.read(venueIds, now) { stale ->
            repository
                .crowdCounts(
                    venueIds = stale,
                    now = now,
                    radiusMeters = TonightCheckInRules.PRESENCE_RADIUS_METERS,
                    locationFreshSince = now.minus(TonightCheckInRules.LOCATION_FRESHNESS),
                ).mapNotNull { (venueId, count) -> TonightVenueCrowdBuckets.of(count)?.let { venueId to it } }
                .toMap()
        }
    }

    /**
     * Maintenance tick (TonightSessionExpiryWorker, under its job lock): deletes every check-in that must
     * end, and tells the proposer of a dropped pending one, neutrally. Logs counts only.
     */
    suspend fun sweep(): Int {
        val now = clock.instant()
        val gone =
            repository.sweep(
                now = now,
                radiusMeters = TonightCheckInRules.PRESENCE_RADIUS_METERS,
                pendingTtl = TonightCheckInRules.PENDING_PARTNER_TTL,
                locationStaleBefore = now.minus(TonightCheckInRules.LOCATION_STALE_AFTER),
            )
        gone
            .filter { it.status == TonightCheckInRules.STATUS_PENDING_PARTNER }
            .forEach { ended ->
                tell(ended.ownerUserId, null, ended.sessionId, NotificationKind.TONIGHT_CHECK_IN_DECLINED, ended.checkedInAt.toEpochMilli())
            }
        if (gone.isNotEmpty()) logger.info("Tonight venue check-in sweep removed {} check-in(s)", gone.size)
        return gone.size
    }

    override suspend fun checkInFor(
        sessionId: UUID,
        viewerUserId: UUID,
    ): TonightCheckInDto? {
        val record = repository.findForSession(sessionId) ?: return null
        return TonightCheckInDto(
            venueId = record.venueId.toString(),
            venueName = record.venueName,
            venueCityName = record.venueCityName,
            status = record.status,
            visibleFrom = record.visibleFrom.toString(),
            hardExpiresAt = minOf(record.hardExpiresAt, record.sessionExpiresAt).toString(),
            shareVenueWithPartner = record.shareVenueWithPartner,
            needsYourApproval = record.status == TonightCheckInRules.STATUS_PENDING_PARTNER && record.ownerUserId != viewerUserId,
        )
    }

    override suspend fun checkOutAll(userId: UUID) {
        repository.checkOut(userId)
    }

    /** The caller's own current session with its check-in (participants only ever get this). */
    private suspend fun current(userId: UUID): CurrentTonightSessionDto {
        val session = sessionRepository.findCurrentForUser(userId, clock.instant()) ?: return CurrentTonightSessionDto(session = null)
        return CurrentTonightSessionDto(session = session.toDto().copy(checkIn = checkInFor(session.id, userId)))
    }

    private suspend fun requireEligible(userId: UUID) {
        val member = repository.memberState(userId)
        if (!member.photoVerified) throw TonightSessionException(VERIFICATION_REQUIRED)
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) throw TonightSessionException(RISK_RESTRICTED)
        if (member.incognito) throw TonightSessionException(UNAVAILABLE)
        // TRUST_AND_SAFETY_SPEC "Location Spoofing": the tier an impossible-travel signal raises (friction
        // and up) also turns Travel mode off; a check-in rests on the same location, so it is off too.
        if (riskPolicyService?.isTravelRestricted(userId) == true) throw TonightSessionException(UNAVAILABLE)
    }

    /**
     * The session must already be placed by city near the venue for everyone else (public point within
     * the feed's venue placement distance, no Travel point), so the check-in changes nothing anyone sees.
     * The public cell trails the device by a few minutes after arriving: "try again in a few minutes".
     */
    private suspend fun requirePubliclyPlaced(
        sessionId: UUID,
        venueId: UUID,
    ) {
        if (!repository.publiclyPlacedNear(sessionId, venueId, JdbcTonightFeedRepository.VENUE_CITY_PLACEMENT_METERS)) {
            throw TonightSessionException(LOCATION_STALE)
        }
    }

    private fun requireReach(reach: TonightVenueReach) {
        when (reach) {
            TonightVenueReach.NOT_FOUND -> throw TonightSessionException(VENUE_NOT_FOUND)
            TonightVenueReach.LOCATION_STALE -> throw TonightSessionException(LOCATION_STALE)
            TonightVenueReach.TOO_FAR -> throw TonightSessionException(TOO_FAR)
            TonightVenueReach.IN_REACH -> Unit
        }
    }

    /** Fail closed: a limiter failure propagates (the mutation callers' rule). Never used to leave. */
    private suspend fun spend(
        userId: UUID,
        action: String,
        refusal: String = RATE_LIMITED,
    ) {
        val service = rateLimitService ?: return
        if (!service.check(userId, action).allowed) throw TonightSessionException(refusal)
    }

    /** A partner-only, neutral push: opens Playing Tonight; never the venue, never anyone at it. */
    private suspend fun tell(
        recipient: UUID,
        actor: UUID?,
        sessionId: UUID,
        kind: String,
        proposalKey: Long,
    ) {
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = recipient,
                actorUserId = actor,
                kind = kind,
                subjectId = sessionId,
                // Unique per proposal, so a second proposal in the same session is never deduped.
                idempotencyKey = "$kind:$sessionId:$proposalKey:$recipient",
                payload = mapOf("target" to "tonight"),
            ),
        )
    }

    private fun parseId(raw: String): UUID? = runCatching { UUID.fromString(raw.trim()) }.getOrNull()

    private companion object {
        const val VENUE_NOT_FOUND = "TONIGHT_VENUE_NOT_FOUND"
        const val INVALID_DELAY = "INVALID_TONIGHT_CHECK_IN_DELAY"
        const val VERIFICATION_REQUIRED = "TONIGHT_CHECK_IN_VERIFICATION_REQUIRED"
        const val UNAVAILABLE = "TONIGHT_CHECK_IN_UNAVAILABLE"
        const val TOO_FAR = "TONIGHT_VENUE_TOO_FAR"
        const val LOCATION_STALE = "TONIGHT_CHECK_IN_LOCATION_STALE"
        const val ALREADY_ACTIVE = "TONIGHT_CHECK_IN_ALREADY_ACTIVE"
        const val NO_LIVE_SESSION = "TONIGHT_CHECK_IN_NO_LIVE_SESSION"
        const val CHECK_IN_NOT_FOUND = "TONIGHT_CHECK_IN_NOT_FOUND"
        const val RISK_RESTRICTED = "RISK_RESTRICTED"
        const val RATE_LIMITED = "RATE_LIMITED"
        const val COOLDOWN = "TONIGHT_CHECK_IN_COOLDOWN"

        /** The one empty roster: identical whether nobody is there or the caller may not look. */
        val EMPTY_ROSTER = TonightFeedResponseDto()
    }
}
