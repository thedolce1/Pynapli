package com.pynapli.server.tonight

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.CurrentTonightSessionDto
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.TonightSessionDto
import java.time.Clock
import java.util.UUID

/**
 * Playing Tonight session product authority (PLAYING_TONIGHT_SPEC). Solo sessions go live
 * immediately; linked-together sessions require BOTH partners to approve before they go
 * live. Either partner can end one; declining/ending/block-report are never paywalled.
 * The repository handles storage; this service enforces every rule.
 */
class TonightSessionService(
    private val repository: TonightSessionRepository,
    subscriptionService: SubscriptionService?,
    private val notificationPublisher: NotificationPublisher? = null,
    presenceService: PresenceService? = null,
    riskPolicyService: RiskPolicyService? = null,
    private val clock: Clock = Clock.systemUTC(),
    // T4b venue check-in: shown on the participant's own session, dropped on quick exit.
    private val checkInHooks: TonightCheckInHooks? = null,
    // AC-6 (plan AC-9, founder Q2): a together proposal is also one Requests row for the partner.
    activityService: com.pynapli.server.activity.ActivityService? = null,
) {
    private val proposalCoordinator =
        TonightProposalCoordinator(
            repository = repository,
            subscriptionService = subscriptionService,
            notificationPublisher = notificationPublisher,
            riskPolicyService = riskPolicyService,
            clock = clock,
            activityService = activityService,
        )
    private val reminderSender = TonightReminderSender(repository, notificationPublisher, clock)
    private val presenceReconciler = TonightPresenceReconciler(repository, presenceService, clock)

    suspend fun propose(
        userId: UUID,
        request: ProposeTonightSessionRequestDto,
    ): TonightSessionDto = proposalCoordinator.propose(userId, request)

    suspend fun approve(
        sessionId: UUID,
        userId: UUID,
    ): TonightSessionDto {
        // Approving makes the approver publicly live too — same outbound-social
        // restriction as proposing. Declining stays unrestricted.
        if (proposalCoordinator.isSocialActionRestricted(userId)) {
            throw TonightSessionException("RISK_RESTRICTED")
        }
        val now = clock.instant()
        return when (val outcome = repository.approveParticipant(sessionId, userId, now)) {
            is TonightSessionRepository.ApproveOutcome.Updated ->
                outcome.session.toDto().also { session ->
                    // The proposer was left on "Waiting for your partner" with no way to know.
                    // T2: approving a session planned for later makes it 'scheduled': accepted all the same.
                    if (session.status == TONIGHT_STATUS_ACTIVE || session.status == TONIGHT_STATUS_SCHEDULED) {
                        tellOthers(session, userId, NotificationKind.TONIGHT_ACCEPTED)
                    }
                }
            TonightSessionRepository.ApproveOutcome.SessionNotFound ->
                throw TonightSessionException("TONIGHT_SESSION_NOT_FOUND")
            TonightSessionRepository.ApproveOutcome.NotParticipant ->
                throw TonightSessionException("TONIGHT_NOT_PARTICIPANT")
            TonightSessionRepository.ApproveOutcome.NotPending ->
                throw TonightSessionException("TONIGHT_NOT_PENDING")
            TonightSessionRepository.ApproveOutcome.NoLinkedPartner ->
                throw TonightSessionException("TONIGHT_NO_LINKED_PARTNER")
            TonightSessionRepository.ApproveOutcome.AlreadyActive ->
                throw TonightSessionException("TONIGHT_ALREADY_ACTIVE")
        }
    }

    suspend fun decline(
        sessionId: UUID,
        userId: UUID,
    ): TonightSessionDto {
        val now = clock.instant()
        return when (val outcome = repository.declineParticipant(sessionId, userId, now)) {
            is TonightSessionRepository.MutateOutcome.Updated ->
                outcome.session.toDto().also { tellOthers(it, userId, NotificationKind.TONIGHT_DECLINED) }
            TonightSessionRepository.MutateOutcome.SessionNotFound ->
                throw TonightSessionException("TONIGHT_SESSION_NOT_FOUND")
            TonightSessionRepository.MutateOutcome.NotParticipant ->
                throw TonightSessionException("TONIGHT_NOT_PARTICIPANT")
            TonightSessionRepository.MutateOutcome.NotPending ->
                throw TonightSessionException("TONIGHT_NOT_PENDING")
        }
    }

    suspend fun end(
        sessionId: UUID,
        userId: UUID,
    ): TonightSessionDto {
        val now = clock.instant()
        return when (val outcome = repository.endSession(sessionId, userId, now)) {
            is TonightSessionRepository.MutateOutcome.Updated ->
                outcome.session.toDto().also { session ->
                    // Their partner would otherwise think they were still live together.
                    if (session.mode == "together") tellOthers(session, userId, NotificationKind.TONIGHT_ENDED)
                }
            // Not-a-participant and wrong-status both surface as not-found: an ender should
            // never learn a session exists if they cannot act on it.
            TonightSessionRepository.MutateOutcome.SessionNotFound,
            TonightSessionRepository.MutateOutcome.NotParticipant,
            TonightSessionRepository.MutateOutcome.NotPending,
            -> throw TonightSessionException("TONIGHT_SESSION_NOT_FOUND")
        }
    }

    /** Push [kind] to every participant except the one who acted; opens Playing Tonight. */
    private suspend fun tellOthers(
        session: TonightSessionDto,
        actorUserId: UUID,
        kind: String,
    ) {
        val publisher = notificationPublisher ?: return
        session.participants
            .map { UUID.fromString(it.userId) }
            .filter { it != actorUserId }
            .forEach { recipient ->
                publisher.enqueue(
                    NotificationEventDraft(
                        recipientUserId = recipient,
                        actorUserId = actorUserId,
                        kind = kind,
                        subjectId = UUID.fromString(session.id),
                        idempotencyKey = "$kind:${session.id}:$recipient",
                        payload = mapOf("target" to "tonight", "sessionId" to session.id),
                    ),
                )
            }
    }

    /**
     * Quick exit (TRUST_AND_SAFETY_SPEC "Safety check-in"): for an uncomfortable moment. Ends whatever
     * session the member is in (live or still proposed), which takes them off the feed and map at once,
     * without needing a session id and without a confirmation step. Idempotent: nothing to end answers
     * the same "no session". A safety check-in the member armed keeps running.
     */
    suspend fun quickExit(userId: UUID): CurrentTonightSessionDto {
        try {
            val now = clock.instant()
            val session = repository.findCurrentForUser(userId, now)
            if (session != null) {
                // T4b: ending the session first drops its venue check-in in the same transaction (V141).
                runCatching { end(session.id, userId) }
                    .onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        // Already ended by the partner or the expiry sweep in the meantime: same outcome.
                        if (error !is TonightSessionException) throw error
                    }
            }
        } finally {
            // T4b backstop: off any venue whatever happened above (no session, a failed end, an error).
            // Best effort, and never masks the original error.
            runCatching { checkInHooks?.checkOutAll(userId) }
        }
        return CurrentTonightSessionDto(session = null)
    }

    suspend fun current(userId: UUID): CurrentTonightSessionDto {
        val now = clock.instant()
        val session = repository.findCurrentForUser(userId, now) ?: return CurrentTonightSessionDto(session = null)
        // T2: the worker ticks every few minutes; a member looking at their own session at its start
        // time sees it live at once (the same idempotent flip the worker makes).
        if (session.status == TONIGHT_STATUS_SCHEDULED && !session.effectiveStart.isAfter(now)) {
            repository.activateDueScheduled(now, onlySessionId = session.id)
            val live = repository.findCurrentForUser(userId, now) ?: return CurrentTonightSessionDto(session = null)
            return CurrentTonightSessionDto(session = live.toDtoFor(userId))
        }
        return CurrentTonightSessionDto(session = session.toDtoFor(userId))
    }

    /** The participant's own view: T4b adds the session's venue check-in (participants only). */
    private suspend fun TonightSession.toDtoFor(userId: UUID): TonightSessionDto {
        val dto = toDto()
        val checkIn = checkInHooks?.checkInFor(id, userId) ?: return dto
        return dto.copy(checkIn = checkIn)
    }

    /** For a future expiry-sweep worker. Returns rows swept to 'expired'. */
    suspend fun expireStale(): Int = repository.expireStale(clock.instant())

    /**
     * T2 "Plan later tonight": flip every scheduled session whose start has come to 'active'.
     * Idempotent (the repository only flips `status = 'scheduled' AND starts_at <= now`). There is no
     * "you're live" push kind today (the existing kinds are invite / accepted / declined / ended /
     * reminder), so activation sends none; the owner sees it live in the app. Returns sessions flipped.
     */
    suspend fun activateScheduled(): Int = repository.activateDueScheduled(clock.instant()).size

    /**
     * Atomically claim active sessions expiring within the 15-minute lead window (each at most
     * once — the repository stamps reminder_sent_at) and enqueue a TONIGHT_REMINDER to every
     * participant. Notifications are best-effort. Returns the number of sessions reminded.
     */
    suspend fun sendExpiryReminders(): Int = reminderSender.sendExpiryReminders()

    /**
     * Presence-driven pause/end for linked-together sessions (PLAYING_TONIGHT_SPEC Edge Cases:
     * "Partner goes offline: pause linked-together session briefly, then end if not restored").
     *
     * Applies ONLY to mode='together', status='active', not-yet-expired sessions. Solo sessions are
     * never paused/ended by presence.
     */
    suspend fun reconcilePresence(): TonightReconcileSummary = presenceReconciler.reconcilePresence()
}

class TonightSessionException(
    val code: String,
) : RuntimeException(code)

/** Counts from one [TonightSessionService.reconcilePresence] pass. */
data class TonightReconcileSummary(
    val paused: Int = 0,
    val resumed: Int = 0,
    val ended: Int = 0,
) {
    val changed: Boolean get() = paused > 0 || resumed > 0 || ended > 0
}
