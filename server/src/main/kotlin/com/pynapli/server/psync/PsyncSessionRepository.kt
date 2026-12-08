package com.pynapli.server.psync

import java.time.Instant
import java.util.UUID

/**
 * Storage for Psync sessions. Multi-row writes (create, accept, deny, suggest, leave)
 * run in one transaction; the mutations lock the session row (FOR UPDATE) so the
 * "all participants approved?" check is atomic. The service enforces all product rules;
 * this layer only persists/reads.
 */
interface PsyncSessionRepository {
    /**
     * The user's single ACTIVE linked partner (status='active', unlinked_at IS NULL,
     * either direction), returned with the link row id, or null if none.
     */
    suspend fun findActiveLink(userId: UUID): ActiveLink?

    /**
     * RT-3 (red team C1): the linked partner still stands as half of a couple
     * ([com.pynapli.server.discovery.MemberKindSql.partnerStands]: active, not deleted, not
     * quarantined/terminated; their visibility, pause and incognito don't matter). Starting Psync needs
     * it. True in fakes.
     */
    suspend fun partnerStands(partnerUserId: UUID): Boolean = true

    /**
     * Sessions the couple [userA] and [userB] took part in together that actually started (a deck was
     * dealt) at or after [since], whichever of them started it (F3: the limit is per couple). Counted by
     * the two people, not the link row, so unlinking and linking again doesn't reset the allowance.
     * Invites that were declined, cancelled or expired before starting don't count.
     */
    suspend fun countStartedCoupleSessionsSince(
        userA: UUID,
        userB: UUID,
        since: Instant,
    ): Int = 0

    /** True if a non-terminal Psync session already exists for [linkId]. */
    suspend fun hasNonTerminalSessionForLink(linkId: UUID): Boolean

    /**
     * Insert a session + its participant rows in one transaction. Returns it loaded, or null (and
     * inserts nothing) if the session's link already has a non-terminal session: creates for one
     * link are serialised, so two partners creating at once yield exactly one session.
     */
    suspend fun insertSession(
        session: PsyncSession,
        participants: List<PsyncSessionParticipant>,
    ): PsyncSession?

    /**
     * Atomically set [userId]'s consent=accepted/approved=true on [sessionId] and, if every
     * participant is then approved, flip the session to 'ready'. Locks the session row.
     */
    suspend fun accept(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): MutateOutcome

    /**
     * Atomically set [userId]'s consent=denied and cancel the session. Locks the session row.
     */
    suspend fun deny(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): MutateOutcome

    /**
     * Atomically replace the session filters (and the deck size, when [deckSize] is given), set
     * status='configuring', clear an earlier empty deal (P-2 M3), and reset all participants
     * approved=false EXCEPT the suggester (approved=true, consent=accepted). Locks the session row.
     */
    suspend fun suggestFilters(
        sessionId: UUID,
        userId: UUID,
        filtersJson: String,
        now: Instant,
        deckSize: Int? = null,
    ): MutateOutcome

    /**
     * Cancel a session [userId] participates in that has not started yet. Locks the row and decides
     * under the lock: a started (active or paused) session is left alone and reported as
     * [MutateOutcome.AlreadyStarted], so the caller resolves it instead (P-2 L2).
     */
    suspend fun leave(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): MutateOutcome

    /** Load a session (with participants) by id. */
    suspend fun findById(
        sessionId: UUID,
        withDisplayNames: Boolean = false,
    ): PsyncSession?

    /**
     * The user's current non-terminal session (status NOT terminal AND expires_at > [now])
     * with participant display names joined, or null.
     */
    suspend fun findCurrentForUser(
        userId: UUID,
        now: Instant,
    ): PsyncSession?

    /**
     * Sweep stale non-terminal sessions to 'expired'. Returns the swept sessions + participants. Only the
     * transaction that flips a session returns it, so its side effects fire once whoever sweeps it.
     */
    suspend fun expireStale(now: Instant): List<PsyncExpiredSession>

    /**
     * P-6 M9: [expireStale] for the sessions [userId] takes part in only, so a read closes out the caller's
     * own lapsed sessions without sweeping everyone's. The same rule and the same once-only flip: a session
     * the background sweep (or another read) has already expired is never returned again. Abstract on
     * purpose, so a read can't silently stop expiring.
     */
    suspend fun expireStaleForUser(
        userId: UUID,
        now: Instant,
    ): List<PsyncExpiredSession>

    /**
     * Started (active or paused) sessions whose deadline has passed, each with a participant to
     * resolve it as. A partner link ending moves a started session's deadline to now, so those
     * show up here too.
     */
    suspend fun listOverdueStartedSessions(now: Instant): List<PsyncOverdueSession> = emptyList()

    /**
     * P-6 M9: [listOverdueStartedSessions] for the sessions [userId] takes part in only. Abstract on
     * purpose, so a read can't silently stop resolving the caller's overdue session.
     */
    suspend fun listOverdueStartedSessionsForUser(
        userId: UUID,
        now: Instant,
    ): List<PsyncOverdueSession>

    /** The initiator's location moved before the deck started: record it and ask both again. */
    suspend fun resetLocation(
        sessionId: UUID,
        travelLocationId: UUID?,
        locationLabel: String?,
        now: Instant,
    ): MutateOutcome = MutateOutcome.InvalidState

    /**
     * P-2 M3: both partners tapped Start but no deck could be dealt. If the session is still `ready`
     * on the setup the deal was made from ([setupVersion], [PsyncSession.setupVersion]), clear both Start
     * taps (approvals stand) and, when [deckEmpty], record that nobody matched this setup.
     * [MutateOutcome.InvalidState] when it has moved on (another status, or a newer setup). Locks the row.
     */
    suspend fun resetAfterFailedDeal(
        sessionId: UUID,
        setupVersion: Int,
        deckEmpty: Boolean,
        now: Instant,
    ): MutateOutcome = MutateOutcome.InvalidState

    /**
     * P-2 rolling deploy: if [sessionId] is paused by the retired auto-pause (`auto_paused_user_id` set,
     * written by a replica still on the old code), make it active again and clear the column, as V159
     * did. Returns its participants when it did, empty otherwise. See [releaseIfLegacyAutoPaused].
     */
    suspend fun releaseLegacyAutoPause(sessionId: UUID): List<UUID> = emptyList()

    // ---- PS-2: shared deck + private swipes --------------------------------------------

    /**
     * Mark [userId]'s participant row `started=true` on a `ready` session (locks the row).
     * Reports back whether ALL participants are now started (the both-tap gate) and the
     * reloaded session. Does NOT generate the deck or flip status — the service computes
     * the deck (calling the swipe ranker + safety repos) then calls [activateWithDeck].
     * If the session is already `active`, returns it untouched with allStarted=true.
     */
    suspend fun start(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): StartOutcome

    /**
     * Atomically flip a `ready` session to `active`, set started_at/deck_session_id, set the
     * deadline to [psyncSessionDeadline] of [now] (P-2 M1) and the deck size to the cards dealt
     * (P-2 L1), and persist the shared ordered [cards] (locks the row). Idempotent against races: if the
     * session is already `active` (deck already persisted) this is a no-op that returns the
     * current session. Used by the service after it has generated the deck.
     */
    suspend fun activateWithDeck(
        sessionId: UUID,
        deckSessionId: UUID,
        cards: List<PsyncSessionCard>,
        now: Instant,
        // P-2: the setup the deck was dealt from; a newer one (suggested and re-approved meanwhile) is
        // refused so a deck never goes live on filters or a size the couple no longer agreed. Null: unchecked.
        setupVersion: Int? = null,
    ): MutateOutcome

    /**
     * Of [targetUserIds], those either partner has already settled with: a live swipe decision
     * (like, pass or Pineapple Like), an existing match, or a safety report. They never belong in
     * a shared deck. The ranker only knows the initiator's history; this covers both partners.
     */
    suspend fun alreadySettledTargets(
        partnerUserIds: List<UUID>,
        targetUserIds: List<UUID>,
    ): Set<UUID> = emptySet()

    /**
     * P-4 M12: the targets [userA] and [userB] BOTH answered (like, Pineapple Like or pass) in the same
     * earlier Psync session, the later of the two decisions at or after [since]. Whatever link row the
     * session was on: it is the two people. A decision only one of them made is never in it. Abstract on
     * purpose, so a deck can't forget the rule by omission.
     */
    suspend fun coupleAnsweredTargets(
        userA: UUID,
        userB: UUID,
        since: Instant,
    ): Set<UUID>

    /**
     * P-4 L4 "In common": [targetUserIds]' own tags, exactly what the profile peek shows anyone (lifestyle,
     * experience, logistics, intents; never boundaries). Read on every deck read, so a Psync card's In common
     * is the target's current profile, not the dealt snapshot. Abstract on purpose.
     */
    suspend fun peekTagsAmong(targetUserIds: List<UUID>): Map<UUID, PsyncPeekTags>

    /**
     * Of [candidateIds], those that pass the partner filters and "No single men" for every one of
     * [viewers] (PartnerFilterSql.matchingCandidateIds: the partner gate repeated per viewer),
     * [hiddenFromViewerIds] being the union of the people hiding from any of them. Psync passes both
     * session partners. Abstract on purpose, with no allow-all default, so nothing can fail open.
     */
    suspend fun partnerFilterMatches(
        viewers: List<UUID>,
        candidateIds: List<UUID>,
        filters: com.pynapli.server.discovery.DiscoveryFilters,
        hiddenFromViewerIds: Set<UUID>,
    ): Set<UUID>

    /**
     * Of [targetUserIds], those whose Playing tonight pill every one of [viewers] may see right now
     * (TonightBadgeSql, verified-only for all of them). A Psync deck card is a stored snapshot, so the
     * deck read re-checks it: a pause or an end drops the pill at once (S2-4b review). Abstract on
     * purpose, with no default, so a stale pill can't survive by omission.
     */
    suspend fun liveTonightTargets(
        viewers: List<UUID>,
        targetUserIds: List<UUID>,
    ): Set<UUID>

    /**
     * P-1: of [targetUserIds], the dealt cards no longer valid for the couple [partnerUserIds]: the target
     * fails Swipe's eligibility rule, or either partner blocks, is blocked by, hid or reported them
     * (psyncInvalidTargets). Abstract on purpose, with no default, so nothing can fail open.
     */
    suspend fun invalidDeckTargets(
        partnerUserIds: List<UUID>,
        targetUserIds: List<UUID>,
    ): Set<UUID>

    /**
     * P-5 L9a: of [ownerUserIds] (deck targets whose dealt card carries a partner mini), each owner's current
     * linked partner when that partner may be shown to EVERY one of [viewers] now
     * (CoupleVerifiedFilterSql.partnerShownToViewer: the partner is active and visible, no block either way,
     * not hidden by the viewer, and the owner's partner_visibility allows the viewer). An owner who is no
     * longer linked, or whose partner fails for any viewer, is absent. Contact hides are the caller's.
     * Abstract on purpose, with no default, so a mini can't survive by omission.
     */
    suspend fun linkedPartnersShownToAll(
        viewers: List<UUID>,
        ownerUserIds: List<UUID>,
    ): Map<UUID, UUID>

    /**
     * P-5 L8: of [targetUserIds] (an ended session's listed together matches), those [viewerUserId]'s recap no
     * longer lists, read per viewer like that viewer's own Matches: the target is globally gone (Swipe's
     * eligibility rule, the deck's: banned, suspended, deleted, quarantined, hidden, incognito, off Swipe), or
     * the VIEWER's own relationship with them ended (a block either way, a profile hide either way, the
     * viewer's report, an unmatch). The other partner's relationships are never read. Contact hides are the
     * caller's. Abstract on purpose, with no default, so nothing can fail open.
     */
    suspend fun recapGoneForViewer(
        viewerUserId: UUID,
        targetUserIds: List<UUID>,
    ): Set<UUID>

    /** The shared ordered deck cards for a session (position ascending). */
    suspend fun listDeckCards(sessionId: UUID): List<PsyncSessionCard>

    /** Only [actorUserId]'s own recorded actions for [sessionId], keyed by target user id. */
    suspend fun listActionsForActor(
        sessionId: UUID,
        actorUserId: UUID,
    ): List<PsyncSessionAction>

    /**
     * P-3: the deck targets [viewerUserId] liked in [sessionId] that their partner liked too (like or
     * Pineapple Like, both sides). Viewer-scoped: decided in SQL, so a partner's other decisions (a lone
     * like, a pass) never leave the database. Abstract on purpose, so nothing can fail open.
     */
    suspend fun bothLikedTargets(
        sessionId: UUID,
        viewerUserId: UUID,
    ): Set<UUID>

    /** A single deck card matched by its token hash within [sessionId], or null. */
    suspend fun findCardByTokenHash(
        sessionId: UUID,
        cardTokenHash: String,
    ): PsyncSessionCard?

    /**
     * Insert [actorUserId]'s private decision on [targetUserId] in [sessionId] idempotently
     * (ON CONFLICT DO NOTHING — first decision wins). Returns [newlyRecorded]=false if a
     * decision already existed, plus the actor's current acted count. Locks the session row and
     * writes nothing unless it is still `active` and before its deadline.
     */
    suspend fun recordAction(
        sessionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        now: Instant,
        actionIdFactory: () -> UUID = UUID::randomUUID,
        // The premium_inventory row a Pineapple Like spent, or null for a like/pass.
        consumedInventoryId: UUID? = null,
    ): RecordActionOutcome

    /**
     * Claim the Pineapple Likes that were spent in sessions that have ended but were never
     * delivered to the target as a swipe like, and return the inventory rows to refund (one entry
     * per like). Each is claimed exactly once.
     */
    suspend fun claimUndeliveredPineappleRefunds(): List<UUID> = emptyList()

    /** Count of [actorUserId]'s own recorded decisions in [sessionId]. */
    suspend fun countActionsForActor(
        sessionId: UUID,
        actorUserId: UUID,
    ): Int

    /** Transition a session [userId] participates in between statuses (locks the row). */
    suspend fun transitionStatus(
        sessionId: UUID,
        userId: UUID,
        fromStatus: String,
        toStatus: String,
    ): MutateOutcome

    // ---- PS-3: match resolution + recap -------------------------------------------------

    /**
     * Finish a session [userId] participates in: resolve every deck target (P-3: only likes both
     * partners made are delivered, resolveMatches), persist the canonical `matches` rows +
     * `psync_session_matches` provenance for together matches, set status='completed' and ended_at,
     * all under a `FOR UPDATE` lock. Requires the session to be `active` or `paused`; if it is already
     * `completed` this is an idempotent no-op (no re-resolution) that returns the current session.
     * [hiddenFromFor] gives the people hiding from a participant: P-5 M8 adds them, for either partner, to
     * the couple's drop set, which resolution skips and the frozen counts leave out (V157, V163).
     * P-5 L9b: when the session's partner link is no longer active, nothing is resolved (no like delivered,
     * no match); the session still completes and its counts are frozen.
     */
    suspend fun complete(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
        matchIdFactory: () -> UUID = UUID::randomUUID,
        hiddenFromFor: suspend (UUID) -> Set<UUID> = { emptySet() },
    ): CompleteOutcome

    /** Marks match side-effect outbox rows delivered by the fast path. No-op without an outbox. */
    suspend fun markSideEffectsDelivered(
        ids: List<UUID>,
        now: Instant,
    ) = Unit

    /** Resolved match outcomes for a session (display names joined). */
    suspend fun listSessionMatches(sessionId: UUID): List<PsyncSessionMatch>

    /** Number of cards in the shared deck (profiles reviewed). */
    suspend fun countDeckCards(sessionId: UUID): Int

    /** Number of deck targets liked (like/pineapple_like) by BOTH partners. */
    suspend fun countBothLiked(sessionId: UUID): Int

    /** Whether [userId] opted to share their Psync solo matches with their linked partner. */
    suspend fun isSoloShareEnabled(userId: UUID): Boolean

    /** The active linked partner of a user, with the link row id. */
    data class ActiveLink(
        val linkId: UUID,
        val partnerUserId: UUID,
    )

    /** Outcome of accept/deny/suggest/leave mutations. */
    sealed interface MutateOutcome {
        data class Updated(
            val session: PsyncSession,
        ) : MutateOutcome

        object SessionNotFound : MutateOutcome

        object NotParticipant : MutateOutcome

        object InvalidState : MutateOutcome

        /** [leave] found the session already started: nothing was changed; resolve it instead. */
        object AlreadyStarted : MutateOutcome
    }

    /** Outcome of [start]: the reloaded session + whether the deck should now be generated. */
    sealed interface StartOutcome {
        /**
         * The both-tap gate state after marking the caller started. [allStarted] true means
         * every participant has started and the service should generate + persist the deck.
         * [alreadyActive] true means the session was already `active` (idempotent start).
         */
        data class Updated(
            val session: PsyncSession,
            val allStarted: Boolean,
            val alreadyActive: Boolean,
        ) : StartOutcome

        object SessionNotFound : StartOutcome

        object NotParticipant : StartOutcome

        object InvalidState : StartOutcome
    }

    /**
     * Outcome of [recordAction]: idempotent insert result + the actor's acted count.
     * [sessionActive] false means the session was no longer active (or past its deadline) once its
     * row was locked, so nothing was written.
     */
    data class RecordActionOutcome(
        val newlyRecorded: Boolean,
        val actedCount: Int,
        val sessionActive: Boolean = true,
        // P-3: this newly recorded like is the second like on the card: the partner had liked it too
        // (read under the session lock). Never true for a pass, a replay, or a like the partner hasn't matched.
        val bothLiked: Boolean = false,
    )

    /**
     * Outcome of [complete]. [Completed.resolvedMatches] is the set of canonical matches created
     * by THIS completion (empty on an idempotent re-complete), which the service replays into the
     * Activity/notification/realtime pipeline post-commit.
     */
    sealed interface CompleteOutcome {
        data class Completed(
            val session: PsyncSession,
            val resolvedMatches: List<PsyncResolvedMatch>,
            // Likes this completion delivered to targets who have not liked back yet (empty on an
            // idempotent re-complete), replayed post-commit into the targets' Likes You.
            val deliveredLikes: List<PsyncDeliveredLike> = emptyList(),
            /**
             * What this completion wrote to the match side-effect outbox in its own transaction (empty
             * on an idempotent re-complete). Null for a repository without an outbox (test fakes):
             * the service plans the same effects from [resolvedMatches] and [deliveredLikes].
             */
            val sideEffects: List<com.pynapli.server.swipe.MatchSideEffect>? = null,
            // P-3: this call resolved the session (false on an idempotent re-complete), so the "results are
            // in" push goes out once per completion even before its idempotency key is checked.
            val newlyCompleted: Boolean = true,
            // P-3: the couple was still linked when this resolved. False when an unlink ended the session:
            // nobody gets the "results are in" push then.
            val partnerLinkActive: Boolean = true,
        ) : CompleteOutcome

        object SessionNotFound : CompleteOutcome

        object NotParticipant : CompleteOutcome

        object InvalidState : CompleteOutcome
    }
}
