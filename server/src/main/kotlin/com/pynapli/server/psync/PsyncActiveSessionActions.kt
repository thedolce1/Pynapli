package com.pynapli.server.psync

import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.SwipeDeckTokenCodec
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import com.pynapli.shared.network.dto.PsyncNudgeResponseDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

private val logger = LoggerFactory.getLogger(PsyncActiveSessionActions::class.java)

internal class PsyncActiveSessionActions(
    private val repository: PsyncSessionRepository,
    private val deckCoordinator: PsyncDeckCoordinator,
    private val recapBuilder: PsyncRecapBuilder,
    private val events: PsyncSessionEvents,
    private val pineappleInventory: PsyncPineappleInventory?,
    private val pineappleRefunds: PsyncPineappleRefunds,
    private val rateLimitService: RateLimitService?,
    // M7 (P-1): a restricted member can't swipe in Psync, exactly as in solo Swipe.
    private val riskPolicyService: com.pynapli.server.safety.RiskPolicyService?,
    private val travelLocationRepository: com.pynapli.server.location.TravelLocationRepository?,
    private val subscriptionService: com.pynapli.server.subscriptions.SubscriptionService?,
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val sideEffectDelivery: MatchSideEffectDelivery,
    private val clock: Clock,
) {
    /**
     * PS-2: both-tap-Start gate. Marks the caller started; once EVERY participant has
     * started, generates the shared bounded deck and flips the session to `active`.
     */
    suspend fun start(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        // P-2: "Try again" after a deal that found nobody runs a full ranking each time. Past the cap the
        // tap is refused before it is recorded (the generic "Too many actions", never a time to wait).
        // Only empty deals are counted, so an ordinary Start is never held back by it.
        if (emptyDealCapReached(userId)) throw PsyncException("RATE_LIMITED")
        val started = repository.start(sessionId, userId, clock.instant()).updatedOrThrow()
        if (started.alreadyActive) {
            return started.session.toDto()
        }
        if (!started.allStarted) {
            events.emitDelta(sessionId, PsyncBroadcaster.PARTNER_STARTED, started.session.otherParticipantIds(userId))
            return started.session.toDto()
        }

        // Both agreed to a deck at a particular place. If the initiator has since turned Travel mode
        // on, off, or moved it, dealing now would show them somewhere neither agreed to: ask again.
        val location = travelLocationRepository.psyncLocationFor(started.session.initiatorUserId)
        if (location.travelLocationId != started.session.travelLocationId) {
            subscriptionService?.let { requirePsyncTravelAllowed(location, it.getCouplePolicy(started.session.initiatorUserId, started.session.allParticipantIds())) }
            repository.resetLocation(sessionId, location.travelLocationId, location.label, clock.instant()).toDtoOrThrow()
            events.emitDelta(sessionId, PsyncBroadcaster.SESSION_UPDATED, started.session.allParticipantIds())
            throw PsyncException("PSYNC_LOCATION_CHANGED")
        }

        val activated =
            try {
                deckCoordinator.activateWithGeneratedDeck(sessionId, started.session)
            } catch (failure: Exception) {
                val deckEmpty = (failure as? PsyncException)?.code == PSYNC_DECK_EMPTY
                // Also on cancellation (the caller went away mid-deal): left alone, both Start taps would
                // stand with no deal coming. Non-cancellable, so the undo runs before the cancellation
                // surfaces; if the deal committed after all, the undo finds the session active and does nothing.
                withContext(NonCancellable) {
                    undoStartsAfterFailedDeal(started.session, userId, deckEmpty = deckEmpty)
                    if (deckEmpty) countEmptyDeal(started.session)
                }
                throw failure
            }
        return when (activated) {
            is PsyncSessionRepository.MutateOutcome.Updated -> {
                events.emitDelta(sessionId, PsyncBroadcaster.SESSION_ACTIVE, activated.session.allParticipantIds())
                events.recordForBoth(activated.session, "psync_started")
                // P-3 (M5): the partner who tapped Start first may have left the app while waiting. The caller
                // tapped second and is looking at the deck already.
                activated.session.otherParticipantIds(userId).forEach { waiting ->
                    events.notifyPartner(sessionId, NotificationKind.PSYNC_DECK_READY, recipientUserId = waiting, actorUserId = userId)
                }
                activated.session.toDto()
            }
            else -> throw PsyncException("PSYNC_INVALID_STATE")
        }
    }

    /**
     * P-2 M3: both tapped Start and no deck came of it. Clear both Start taps (and say nobody matched,
     * when that was the reason) so neither partner waits on a deck that won't come, and tell the other
     * partner; the caller gets the error itself. Never replaces the original failure. Only for the setup
     * the deal was made from: a newer setup (suggested or moved since) is never marked or cleared.
     */
    private suspend fun undoStartsAfterFailedDeal(
        session: PsyncSession,
        userId: UUID,
        deckEmpty: Boolean,
    ) {
        val reset =
            runCatching { repository.resetAfterFailedDeal(session.id, session.setupVersion, deckEmpty, clock.instant()) }
                .onFailure { error -> logger.warn("Psync start reset after a failed deal failed", error) }
                .getOrNull()
        if (reset is PsyncSessionRepository.MutateOutcome.Updated) {
            events.emitDelta(session.id, PsyncBroadcaster.SESSION_UPDATED, session.otherParticipantIds(userId))
        }
    }

    /**
     * Whether [userId] has had too many empty deals lately ([RateLimitedAction.PSYNC_EMPTY_DEAL]). Read
     * without counting. Fails open: an unreachable limiter never stops a couple starting a session.
     */
    private suspend fun emptyDealCapReached(userId: UUID): Boolean {
        val limiter = rateLimitService ?: return false
        return try {
            !limiter.peek(userId, RateLimitedAction.PSYNC_EMPTY_DEAL).allowed
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("Psync empty-deal limit check failed", error)
            false
        }
    }

    /** Count one empty deal against both partners: either one's next Start tap is what deals again. */
    private suspend fun countEmptyDeal(session: PsyncSession) {
        val limiter = rateLimitService ?: return
        session.allParticipantIds().forEach { participant ->
            try {
                limiter.check(participant, RateLimitedAction.PSYNC_EMPTY_DEAL)
            } catch (error: Exception) {
                logger.warn("Psync empty-deal count failed", error)
            }
        }
    }

    /** The shared ordered deck for a participant; each card carries the viewer's OWN action only. */
    suspend fun getDeck(
        sessionId: UUID,
        userId: UUID,
    ): PsyncDeckResponseDto {
        val session = requireActiveParticipant(sessionId, userId, allowPaused = true)
        // P-1: the last card either partner still owed may have dropped since (a block, a report, the
        // target no longer eligible) while nobody can swipe again. Resolve it here so it can't wait for
        // the deadline; the SESSION_COMPLETED delta takes both partners to the recap.
        val drops = deckCoordinator.dropsFor(session)
        completeIfEveryoneFinished(session, drops, userId)
        return deckCoordinator.buildDeckResponse(session, userId, drops)
    }

    /** Record the caller's PRIVATE decision on a deck card. Idempotent; never reveals the partner. */
    suspend fun submitAction(
        sessionId: UUID,
        userId: UUID,
        request: SubmitPsyncActionRequestDto,
    ): PsyncActionResponseDto {
        if (request.action !in PSYNC_VALID_ACTIONS) throw PsyncException("PSYNC_INVALID_ACTION")
        // M7 (P-1): the solo Swipe action's risk and rate-limit checks (SwipeSubmitAction), before any
        // storage is read and before anything is spent.
        if (riskPolicyService?.isSocialActionRestricted(userId) == true) throw PsyncException("RISK_RESTRICTED")
        if (rateLimitService?.check(userId, RateLimitedAction.SWIPE_ACTION)?.allowed == false) {
            throw PsyncException("RATE_LIMITED")
        }
        val session = requireActiveParticipant(sessionId, userId, allowPaused = false)
        val card =
            repository.findCardByTokenHash(sessionId, deckTokenCodec.tokenHash(request.cardToken))
                ?: throw PsyncException("PSYNC_INVALID_CARD")
        // P-1: a card dropped for the couple (blocks, hides, reports, the target no longer passes Swipe's
        // eligibility rule, or, since P-5, the target hides from EITHER partner with "Hide from people you
        // know") is refused like a vanished card, before a Pineapple Like is spent. If it
        // was the last card anyone owed, resolve the session now: nobody could finish it otherwise.
        // One drop pass per submit: reused for the progress below (answers are re-read there, after the record).
        val drops = deckCoordinator.dropsFor(session)
        if (card.targetUserId in drops.invalidated) {
            completeIfEveryoneFinished(session, drops, userId)
            throw PsyncException("PSYNC_INVALID_CARD")
        }
        val spentInventoryId = spendPineappleLikeIfNew(sessionId, userId, card.targetUserId, request.action)
        // Non-cancellable: a request cancelled mid-write still commits the row, which then owns the
        // spend. Cancellation surfaces after the refund decision, never in place of the outcome.
        val outcome =
            withContext(NonCancellable) {
                val recorded =
                    try {
                        repository.recordAction(
                            sessionId = sessionId,
                            actorUserId = userId,
                            targetUserId = card.targetUserId,
                            action = request.action,
                            now = clock.instant(),
                            consumedInventoryId = spentInventoryId,
                        )
                    } catch (error: Throwable) {
                        // Nothing recorded the spend, so no sweep could ever find it: give it back now.
                        refundSpent(spentInventoryId)
                        throw error
                    }
                // Lost a race with a concurrent submit for the same card (that decision stands), or
                // the session ended before this swipe was written: give back what this call spent.
                if (!recorded.newlyRecorded) refundSpent(spentInventoryId)
                recorded
            }
        if (!outcome.sessionActive) throw PsyncException("PSYNC_INVALID_STATE")
        // P-3: the second like on this card, made just now: tell both partners ("You both liked"). Never for a
        // lone like, a pass or a replay (bothLiked is only set for a newly recorded like the partner matched).
        val bothLiked = outcome.newlyRecorded && outcome.bothLiked
        if (bothLiked) events.emitDelta(sessionId, PsyncBroadcaster.BOTH_LIKED, session.allParticipantIds())
        // No contact-hide note here: a Psync like is private until resolution delivers it, and a lone one never
        // is. announceResolved notes the pairs a completion actually delivered.

        // The shared deck leaves out the cards dropped for the couple (P-1: blocks, hides, reports,
        // ineligibility; P-5: people hiding from either partner), so each finishes when no card left on it is
        // unanswered, and the session completes once that holds for both.
        val progress = deckCoordinator.progressByParticipant(session, drops)
        val mine = progress[userId]
        val completed = progress.isNotEmpty() && progress.values.all { it.finished } && completeNow(session, userId)

        if (!completed && outcome.newlyRecorded && mine?.finished == true) {
            events.emitDelta(sessionId, PsyncBroadcaster.PARTNER_FINISHED, session.otherParticipantIds(userId))
            // P-3 (M5): push the partner still swiping (they may have put the phone down), never one who has
            // finished too. Idempotent per session and recipient.
            session.otherParticipantIds(userId).filter { progress[it]?.finished != true }.forEach { other ->
                events.notifyPartner(sessionId, NotificationKind.PSYNC_PARTNER_FINISHED, recipientUserId = other, actorUserId = userId)
            }
        }

        return PsyncActionResponseDto(
            recorded = outcome.newlyRecorded,
            // P-5 M8: answers on the cards still on the deck, so it never exceeds the deck size.
            actedCount = mine?.acted ?: outcome.actedCount,
            // The shared deck's size: the dealt size minus every dropped card, the same for both partners.
            deckSize = mine?.deckSize ?: session.deckSize,
            sessionCompleted = completed,
            bothLiked = bothLiked,
        )
    }

    /**
     * P-1: an active session in which every participant has answered every card still valid for them.
     * [userId] is the participant whose request found it finished (a deck read or a refused swipe): they are
     * in the app, so they are the one who completed it.
     */
    private suspend fun completeIfEveryoneFinished(
        session: PsyncSession,
        drops: PsyncDeckDrops,
        userId: UUID,
    ) {
        if (session.status != PSYNC_STATUS_ACTIVE) return
        val progress = deckCoordinator.progressByParticipant(session, drops)
        if (progress.isNotEmpty() && progress.values.all { it.finished }) completeNow(session, userId)
    }

    /** Resolve [session] as [userId] and announce it. True when this call completed it (or a racing one had). */
    private suspend fun completeNow(
        session: PsyncSession,
        userId: UUID,
    ): Boolean {
        val finish = resolveAs(session.id, userId)
        if (finish is PsyncSessionRepository.CompleteOutcome.Completed && finish.session.status == PSYNC_STATUS_COMPLETED) {
            announceResolved(finish, actingUserId = userId)
            return true
        }
        return false
    }

    suspend fun complete(
        sessionId: UUID,
        userId: UUID,
    ): PsyncRecapDto {
        val completed = resolveAs(sessionId, userId).completedOrThrow()
        announceResolved(completed, actingUserId = userId)
        return recapBuilder.buildRecap(completed.session, userId)
    }

    /**
     * End a started session early on behalf of [userId] (they left). What each partner already
     * decided still counts: likes are delivered and matches resolve, exactly as when the deck is
     * finished. Cards nobody reached are simply dropped, never treated as passes.
     */
    suspend fun endStarted(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        val completed = resolveAs(sessionId, userId).completedOrThrow()
        announceResolved(completed, actingUserId = userId)
        return completed.session.toDto()
    }

    /**
     * Resolve every started session whose deadline has passed (including ones whose partner link
     * ended). Returns how many were resolved. One failing session never blocks the rest.
     */
    suspend fun resolveOverdue(): Int = resolveEach(repository.listOverdueStartedSessions(clock.instant()))

    /**
     * P-6 M9: [resolveOverdue] for [userId]'s own sessions only, on the request path. The background sweep
     * (PsyncSessionExpiryWorker) resolves everyone else's.
     */
    suspend fun resolveOverdueFor(userId: UUID): Int = resolveEach(repository.listOverdueStartedSessionsForUser(userId, clock.instant()))

    /**
     * Resolve each overdue session and announce it. Only the call that actually completed it announces
     * (`newlyCompleted`): when the background sweep and a read race for the same session, the loser's
     * completion is an idempotent no-op and sends nothing, so every side effect fires once. Returns how many
     * this call completed.
     */
    private suspend fun resolveEach(overdueSessions: List<PsyncOverdueSession>): Int =
        overdueSessions.count { overdue ->
            runCatching {
                val outcome = resolveAs(overdue.sessionId, overdue.initiatorUserId)
                val completedHere = outcome is PsyncSessionRepository.CompleteOutcome.Completed && outcome.newlyCompleted
                // The deadline (or an unlink) resolved it: no partner's own action did.
                if (completedHere) announceResolved(outcome as PsyncSessionRepository.CompleteOutcome.Completed, actingUserId = null)
                completedHere
            }.getOrDefault(false)
        }

    /**
     * Every completion path, with contact hides for the couple's drop set (P-1 / P-5 M8): the frozen counts,
     * and resolution skips a target hiding from either partner.
     */
    private suspend fun resolveAs(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionRepository.CompleteOutcome =
        repository.complete(
            sessionId,
            userId,
            clock.instant(),
            hiddenFromFor = deckCoordinator::hiddenFrom,
        )

    /**
     * Post-commit fan-out for a resolved session. Every step is idempotent on a re-complete. [actingUserId]
     * is the partner whose own action completed it (their last swipe, "See results now", leaving, or a deck
     * read or refused swipe that found it finished); null when the deadline or an unlink resolved it.
     */
    private suspend fun announceResolved(
        completed: PsyncSessionRepository.CompleteOutcome.Completed,
        actingUserId: UUID?,
    ) {
        // Before delivery, as Swipe does it (SwipeSubmitAction).
        noteDeliveredActs(completed)
        // Matches and delivered likes: written to the match side-effect outbox in the completion
        // transaction, delivered here, and by the drainer if this never runs.
        val effects =
            completed.sideEffects
                ?: PsyncSideEffectPlans.forCompletion(completed.session.id, completed.resolvedMatches, completed.deliveredLikes)
        sideEffectDelivery.deliverNow(effects) { ids -> repository.markSideEffectsDelivered(ids, clock.instant()) }
        pineappleRefunds.sweep()
        events.emitDelta(completed.session.id, PsyncBroadcaster.SESSION_COMPLETED, completed.session.allParticipantIds())
        // Idempotent per (recipient, type, session).
        events.recordForBoth(completed.session, "psync_recap")
        // P-3 (M5): "Your Psync results are in", once per completion (and idempotent per session and recipient).
        // Never to the partner whose own action completed it (they are looking at the recap), and to nobody
        // when the partner link ended: so both on a deadline, the other partner on a user-triggered completion.
        // Nameless: the recap shows the matches.
        if (completed.newlyCompleted && completed.session.status == PSYNC_STATUS_COMPLETED && completed.partnerLinkActive) {
            val participants = completed.session.allParticipantIds()
            participants.filter { it != actingUserId }.forEach { recipient ->
                events.notifyPartner(
                    completed.session.id,
                    NotificationKind.PSYNC_RESULTS,
                    recipientUserId = recipient,
                    actorUserId = participants.firstOrNull { it != recipient },
                )
            }
        }
    }

    /**
     * "Hide from people you know": every actor/target pair this completion delivered (a like now in the
     * target's Likes You, or a match) is an act the target can see, so if the target hides from that actor (a
     * bind that raced the session) the pair becomes exempt from now on (ContactBlockVisibility.noteActToward).
     * Lone likes are never delivered, so never noted. A bind that commits after the completion needs nothing
     * from here: its interaction check reads the delivered `swipe_actions` row and match.
     *
     * Not crash-safe, by design: noteActToward takes the Swipe pair lock on its own connection, and the
     * completion transaction holds that lock until it commits, so calling it inside would wait on itself (and
     * the match side-effect drainer knows nothing of contact hides). If the process dies between the commit
     * and this step, a bind that landed before the completion stays bound although the target can see the
     * delivered like. That gap fails toward hiding, as Swipe's own post-commit call does. A failure for one
     * pair is logged and never stops the rest of the fan-out.
     */
    private suspend fun noteDeliveredActs(completed: PsyncSessionRepository.CompleteOutcome.Completed) {
        if (!completed.newlyCompleted) return
        val likePairs = completed.deliveredLikes.map { it.actorUserId to it.targetUserId }
        val matchPairs = completed.resolvedMatches.map { it.partnerUserId to it.targetUserId }
        val pairs = (likePairs + matchPairs).distinct()
        for ((actor, target) in pairs) {
            try {
                deckCoordinator.noteActToward(actorUserId = actor, targetUserId = target)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Psync contact-hide note after completion failed", error)
            }
        }
    }

    suspend fun getRecap(
        sessionId: UUID,
        userId: UUID,
    ): PsyncRecapDto {
        val session = repository.findById(sessionId) ?: throw PsyncException("PSYNC_SESSION_NOT_FOUND")
        if (session.participants.none { it.userId == userId }) throw PsyncException("PSYNC_SESSION_NOT_FOUND")
        if (session.status != PSYNC_STATUS_COMPLETED) throw PsyncException("PSYNC_INVALID_STATE")
        return recapBuilder.buildRecap(session, userId)
    }

    suspend fun pause(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        val dto = repository.transitionStatus(sessionId, userId, fromStatus = "active", toStatus = "paused").toDtoOrThrow()
        events.emitDelta(sessionId, PsyncBroadcaster.SESSION_PAUSED, dto.participantIds())
        return dto
    }

    suspend fun resume(
        sessionId: UUID,
        userId: UUID,
    ): PsyncSessionDto {
        val dto = repository.transitionStatus(sessionId, userId, fromStatus = "paused", toStatus = "active").toDtoOrThrow()
        events.emitDelta(sessionId, PsyncBroadcaster.SESSION_RESUMED, dto.participantIds())
        return dto
    }

    /**
     * PS-4b: nudge the other partner to keep swiping. Convenience-only realtime ping, rate
     * limited to a short cooldown; never reveals swipes.
     */
    suspend fun nudge(
        sessionId: UUID,
        userId: UUID,
    ): PsyncNudgeResponseDto {
        val session = requireActiveParticipant(sessionId, userId, allowPaused = true)
        if (rateLimitService?.check(userId, RateLimitedAction.PSYNC_NUDGE)?.allowed == false) {
            throw PsyncException("PSYNC_NUDGE_COOLDOWN")
        }
        events.emitDelta(sessionId, PsyncBroadcaster.NUDGE, session.otherParticipantIds(userId))
        return PsyncNudgeResponseDto(sent = true)
    }

    /**
     * A Pineapple Like spends one from the actor's inventory, as in the Swipe deck. A repeat of a
     * decision the actor already made on this card is an idempotent replay and spends nothing.
     */
    private suspend fun spendPineappleLikeIfNew(
        sessionId: UUID,
        userId: UUID,
        targetUserId: UUID,
        action: String,
    ): UUID? {
        val inventory = pineappleInventory ?: return null
        if (action != PSYNC_ACTION_PINEAPPLE_LIKE) return null
        val alreadyDecided = repository.listActionsForActor(sessionId, userId).any { it.targetUserId == targetUserId }
        if (alreadyDecided) return null
        return inventory.consume(userId) ?: throw PsyncException("PINEAPPLE_LIKE_INVENTORY_REQUIRED")
    }

    /**
     * Return a Pineapple Like this call spent but did not record. Runs even if the request was
     * cancelled, and a failed refund never replaces the error or outcome the caller gets.
     */
    private suspend fun refundSpent(inventoryId: UUID?) {
        val inventory = pineappleInventory ?: return
        if (inventoryId == null) return
        withContext(NonCancellable) {
            try {
                inventory.refund(inventoryId)
            } catch (refundError: Exception) {
                logger.warn("Psync Pineapple Like refund failed", refundError)
            }
        }
    }

    private suspend fun requireActiveParticipant(
        sessionId: UUID,
        userId: UUID,
        allowPaused: Boolean,
    ): PsyncSession {
        val read =
            repository.findById(sessionId, withDisplayNames = false)
                ?: throw PsyncException("PSYNC_SESSION_NOT_FOUND")
        if (read.participants.none { it.userId == userId }) throw PsyncException("PSYNC_SESSION_NOT_FOUND")
        // Rolling deploy: an old replica's auto-pause is released before anything else is decided.
        val session = repository.releaseIfLegacyAutoPaused(read, events)
        val live = session.status == PSYNC_STATUS_ACTIVE || (allowPaused && session.status == PSYNC_STATUS_PAUSED)
        if (!live) throw PsyncException("PSYNC_INVALID_STATE")
        // Past its deadline (or its partner link ended): no more swiping. Resolve it now so the
        // caller's refetch finds the recap. P-6 M9: only the caller's own overdue sessions, never everyone's.
        if (!session.expiresAt.isAfter(clock.instant())) {
            resolveOverdueFor(userId)
            throw PsyncException("PSYNC_INVALID_STATE")
        }
        return session
    }
}
