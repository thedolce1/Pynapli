package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.subscriptions.IncludedAllowance
import java.time.Instant
import java.util.UUID

interface SwipeRepository {
    suspend fun queryDeck(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters = DiscoveryFilters(),
        excludedTargetUserIds: Set<UUID> = emptySet(),
        // People hiding from the viewer (contact blocks; empty for a Psync deck). The partner rule
        // (linkedOnly) never counts one of them as a partner shown to the viewer.
        hiddenFromViewerIds: Set<UUID> = emptySet(),
        // A Psync deck's other partner: partner minis and the Linked / verified-couples rules must hold
        // for both partners (PSYNC_SPEC). Null for an ordinary deck.
        coViewerUserId: UUID? = null,
        // G3-C "Browse a city": deal from this destination cell instead of the viewer's own centre.
        browseCenter: com.pynapli.server.location.BrowseCenter? = null,
        // S2-3: the UTC day the deck order rotates on (the deck session's day); null = today.
        rotationDay: java.time.LocalDate? = null,
        // S2-3 review S2: the relaxation rungs (SwipeDeckRelaxation.steps) ranked in ONE query; each card
        // carries the first rung it passes (`relaxLevel`, 0 = the viewer's own filters). Empty = strict.
        relaxation: List<SwipeRelaxationStep> = emptyList(),
        // S2-3 review S3: rank only these ids (a later page of a deck session: its stored natural order).
        candidateUserIds: Set<UUID>? = null,
        // S2-3 review S3: how many unboosted ids of natural order to return as the session's stored list.
        orderWindow: Int = limit,
        // S2-3 review: the stored order's keyed cell; when the viewer's cell differs, return no cards (and
        // the current cell key) without ranking, so the caller ranks the whole radius once.
        expectedCellKey: String? = null,
        // S2-4a mutual match: true = "Everyone" (drops "Matches you"). "Who can like me" always applies,
        // and the viewer's kinds and looking-for are derived by the implementation, never passed in.
        showEveryone: Boolean = false,
        // S2-4a "Who can like me": ids the reversed partner gate treats as hidden from the viewer's partner.
        // Callers pass empty by design: contact blocks are never read for this gate (see SwipeDeckQueryAction).
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeDeckResult

    /**
     * Whether [userId] holds a unit of [inventoryType] to spend now, from the same rows the record
     * transaction spends (this period's included allowance granted first, as the spend does). Read
     * before the reach decision so an empty inventory is answered the same for every target (reach-tie
     * privacy review 2026-12-02). Default: true (the record's own spend decides).
     */
    suspend fun hasPremiumInventory(
        userId: UUID,
        inventoryType: String,
        includedAllowance: com.pynapli.server.subscriptions.IncludedAllowance?,
        now: java.time.Instant,
    ): Boolean = true

    suspend fun upsertDeckSession(
        session: SwipeDeckSessionRecord,
        cards: List<SwipeDeckSessionCardRecord>,
    )

    suspend fun findDeckSession(
        sessionId: UUID,
        viewerUserId: UUID,
    ): SwipeDeckSessionRecord?

    suspend fun listDeckSessionTargetIds(sessionId: UUID): Set<UUID>

    suspend fun findDeckSessionState(
        sessionId: UUID,
        viewerUserId: UUID,
    ): SwipeDeckSessionState? =
        findDeckSession(sessionId, viewerUserId)?.let { session ->
            SwipeDeckSessionState(
                session = session,
                targetUserIds = listDeckSessionTargetIds(session.sessionId),
            )
        }

    suspend fun isDeckCardActionable(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        now: Instant,
    ): Boolean

    suspend fun markDeckCardActionRecorded(
        sessionId: UUID,
        cardTokenHash: String,
        targetUserId: UUID,
        action: String,
        now: Instant,
    )

    /**
     * Whether [viewerUserId] may act on [targetUserId] right now. Contract (audit #23): every
     * implementation must refuse blocks in either direction, the viewer's hides, an unmatched pair,
     * an inactive / deleted / quarantined / terminated / undiscoverable target and a target the
     * viewer already has a live decision on. The default [checkActionPreconditions] relies on it.
     */
    suspend fun isActionTargetEligible(
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
    ): Boolean

    /**
     * Whether [targetUserId] accepts notes with Pineapple Likes ("Allow notes with Pineapple Likes",
     * stored as discovery_settings.allow_intro_notes). Never decides whether the like itself lands.
     */
    suspend fun targetAcceptsPineappleLikeNotes(targetUserId: UUID): Boolean

    /**
     * One-shot precondition gate for action submit. Combines the deck-card actionability
     * check and the target eligibility check that submitAction used to call separately.
     * Implementations should include block/privacy/visibility exclusions in targetEligible, and
     * report the target's Pineapple Like note setting in targetAcceptsNotes.
     * The default impl delegates to the existing two methods so test fakes do not have
     * to change; JdbcSwipeRepository overrides with a single SQL round-trip.
     */
    suspend fun checkActionPreconditions(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
        now: Instant,
        // G3-C: the deck's browse centre, so a destination card stays actionable (a pass; a like then
        // meets DestinationReachPolicy). Ignored by this default.
        browseCenter: com.pynapli.server.location.BrowseCenter? = null,
        // S2-4a "Who can like me" (targetAdmitsLike): whom the viewer's linked partner hides from, for the
        // reversed partner gate (as the deck). Ignored by this default.
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeActionPreconditionCheck =
        SwipeActionPreconditionCheck(
            deckCardActionable =
                isDeckCardActionable(
                    sessionId = sessionId,
                    cardTokenHash = cardTokenHash,
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    now = now,
                ),
            targetEligible =
                isActionTargetEligible(
                    viewerUserId = viewerUserId,
                    targetUserId = targetUserId,
                    radiusMeters = radiusMeters,
                ),
            targetAcceptsNotes = targetAcceptsPineappleLikeNotes(targetUserId),
        )

    suspend fun findSwipeActionById(
        actionId: UUID,
        actorUserId: UUID,
    ): SwipeActionRecord?

    suspend fun findLatestRewindableAction(
        viewerUserId: UUID,
        radiusMeters: Int,
        // S2-4a "Who can like me": whom the viewer's linked partner hides from (the reversed partner gate,
        // as the deck), so a rewind never re-deals someone the deck would not deal.
        likerPartnerHidesFrom: Set<UUID> = emptySet(),
    ): SwipeRewindCandidateRecord?

    /**
     * Inserts the swipe action if the actor has not already decided on this target.
     * If the action is `like` and the target had already liked the actor, also inserts a match
     * row in canonical order and returns it.
     */
    suspend fun recordSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        noteText: String? = null,
        consumedInventoryId: UUID? = null,
        /**
         * `travel_locations.id` of the actor's active travel row at the moment
         * this action was recorded, or null if the action was taken outside
         * travel mode. Persisted so the match-creation query can enforce the
         * 24h Like tail (SWIPE_IMPLEMENTATION_SPEC L353): a travel-mode Like
         * only counts for matching while the session is active or within 24h
         * after it ends.
         */
        travelLocationId: UUID? = null,
        matchIdFactory: () -> UUID = UUID::randomUUID,
    ): SwipeActionResult

    /**
     * See likeBackTransaction. Null when the target has no live like toward the viewer. With [likeCap]
     * (S2-6a review, Free) a new like-back counts against it; used up, nothing is recorded and the
     * result has `likeCapReached = true`.
     */
    suspend fun likeBack(
        actionId: UUID,
        viewerUserId: UUID,
        targetUserId: UUID,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID = UUID::randomUUID,
        likeCap: SwipeLikeCap? = null,
        now: java.time.Instant = java.time.Instant.now(),
    ): SwipeActionResult? = null

    /**
     * P-3b R2: [likeBack] for a liker whose like came from a Psync couple ([pairPartner], from
     * [findPsyncPairPartner]): both pair locks are taken up front, and a together-open viewer matches the
     * other partner too (SwipeActionResult.pairMatch). This default ignores the couple.
     */
    suspend fun likeBackWithPair(
        actionId: UUID,
        viewerUserId: UUID,
        targetUserId: UUID,
        travelLocationId: UUID?,
        pairPartner: PsyncPairPartner,
        likeCap: SwipeLikeCap? = null,
        now: java.time.Instant = java.time.Instant.now(),
    ): SwipeActionResult? = likeBack(actionId, viewerUserId, targetUserId, travelLocationId, likeCap = likeCap, now = now)

    /**
     * P-3b: unlocked read. [likedUserId]'s live like on [viewerUserId] came from a Psync session: that
     * session and its other participant. Null otherwise (and in this default).
     */
    suspend fun findPsyncPairPartner(
        viewerUserId: UUID,
        likedUserId: UUID,
    ): PsyncPairPartner? = null

    /** P-3b: the participants of Psync session [sessionId]; empty when there is no such session (and in this default). */
    suspend fun psyncSessionParticipants(sessionId: UUID): List<UUID> = emptyList()

    /** P-3b R1: see pairLikeBackTransaction. Null when nobody on the card can be answered (and in this default). */
    suspend fun pairLikeBack(
        viewerUserId: UUID,
        sessionId: UUID,
        partnerUserIds: List<UUID>,
        travelLocationId: UUID?,
        likeCap: SwipeLikeCap?,
        now: java.time.Instant,
    ): PairLikeBackResult? = null

    /**
     * P-3b R2: [recordSwipeActionAndMarkCard] for a target whose live like came from a Psync couple
     * ([pairPartner]): both pair locks are taken up front, and a match with the target makes the other
     * partner's match too when the actor is together-open. This default ignores the couple.
     */
    suspend fun recordSwipeActionAndMarkCardWithPair(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        sessionId: UUID,
        cardTokenHash: String,
        now: Instant,
        noteText: String?,
        travelLocationId: UUID?,
        spendInventory: SwipeInventorySpend?,
        includedAllowance: IncludedAllowance?,
        requireMatch: Boolean,
        likeCap: SwipeLikeCap?,
        pairPartner: PsyncPairPartner,
    ): SwipeActionResult =
        recordSwipeActionAndMarkCard(
            actionId = actionId,
            actorUserId = actorUserId,
            targetUserId = targetUserId,
            action = action,
            sessionId = sessionId,
            cardTokenHash = cardTokenHash,
            now = now,
            noteText = noteText,
            travelLocationId = travelLocationId,
            spendInventory = spendInventory,
            includedAllowance = includedAllowance,
            requireMatch = requireMatch,
            likeCap = likeCap,
        )

    /**
     * Records a dealt-card swipe and marks the card actioned. With [spendInventory], one unit of
     * that paid inventory is spent in the same transaction as the insert: a replay of an
     * [actionId] that already landed spends nothing, a swipe that does not land (already decided
     * on this person, or an error) gives the unit back, and with nothing left the result has
     * `inventoryUnavailable = true` and nothing is recorded. With [includedAllowance], the plan's
     * included units for the current period are granted or withheld first, in that transaction.
     */
    suspend fun recordSwipeActionAndMarkCard(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        sessionId: UUID,
        cardTokenHash: String,
        now: Instant,
        noteText: String? = null,
        travelLocationId: UUID? = null,
        spendInventory: SwipeInventorySpend? = null,
        // What the actor's plan includes of [spendInventory] this period: granted (once per period)
        // or withheld in the same transaction, just before the spend, so included units go first.
        includedAllowance: IncludedAllowance? = null,
        matchIdFactory: () -> UUID = UUID::randomUUID,
        // Reach: record only if this like matches, in the same transaction (recordSwipeActionTransaction).
        requireMatch: Boolean = false,
        // S2-6a: the actor's like cap (Free), counted in the record transaction for an accepted LIKE only;
        // used up, nothing is recorded and the result has `likeCapReached = true`. This default keeps no
        // window and meters nothing (only test fakes without a database use it).
        likeCap: SwipeLikeCap? = null,
    ): SwipeActionResult {
        // This default has no inventory to spend from; a repository that sells paid swipes must
        // override it and spend inside its own transaction.
        require(spendInventory == null) { "This SwipeRepository can't spend paid inventory" }
        // Nor a transaction to undo a like that did not match.
        require(!requireMatch) { "This SwipeRepository can't record a like on condition that it matches" }
        val result =
            recordSwipeAction(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                action = action,
                noteText = noteText,
                travelLocationId = travelLocationId,
                matchIdFactory = matchIdFactory,
            )
        if (result.recorded) {
            markDeckCardActionRecorded(
                sessionId = sessionId,
                cardTokenHash = cardTokenHash,
                targetUserId = targetUserId,
                action = action,
                now = now,
            )
        }
        return result
    }

    /**
     * S2-6a: what is left of [actorUserId]'s like window under [cap] at [now]. This default keeps no
     * window: a full allowance.
     */
    suspend fun findLikeAllowance(
        actorUserId: UUID,
        cap: SwipeLikeCap,
        now: Instant,
    ): SwipeLikeAllowance = SwipeLikeAllowance(remaining = cap.limit)

    /**
     * Reverses a previously-recorded swipe action. If the action consumed a
     * Pineapple Like (`consumed_inventory_id IS NOT NULL`) the implementation
     * MUST refund the matching `premium_inventory` row atomically inside the
     * same transaction as the action's rewound_at update — `SwipeService.rewind`
     * relies on this to keep inventory accounting consistent. RT-4 (R7): except a
     * Pineapple Like that carried a note, which was delivered when recorded and is
     * never refunded.
     */
    suspend fun rewindSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        session: SwipeDeckSessionRecord,
        card: SwipeDeckSessionCardRecord,
        rewoundAt: Instant,
    ): Boolean

    /**
     * RT-4 (R7): whether [actorUserId] rewound a Pineapple Like with a note to [targetUserId] at or after
     * [since] (the note cooldown). False by default, for fakes.
     */
    suspend fun hasRewoundPineappleNoteSince(
        actorUserId: UUID,
        targetUserId: UUID,
        since: Instant,
    ): Boolean = false

    /**
     * Unmatch (S2-1): ends the match between the two, silently and for good (JdbcSwipeUnmatchSql).
     * The default changes nothing and reports no match, so a repository that can't unmatch never
     * pretends it did.
     */
    suspend fun unmatch(
        viewerUserId: UUID,
        targetUserId: UUID,
        now: Instant,
    ): UnmatchOutcome = UnmatchOutcome.NO_MATCH

    /**
     * P-8: Unmatch from a Psync couple group (JdbcSwipeUnmatchSql.unmatchInPsyncGroupTransaction): the target
     * unmatches both partners atomically, a partner the target only. Null when [conversationId] is not a psync
     * group the viewer is in with [targetUserId] as their counterpart (the caller then unmatches per pair).
     * The default (test fakes) knows no psync group.
     */
    suspend fun unmatchInPsyncGroup(
        viewerUserId: UUID,
        targetUserId: UUID,
        conversationId: UUID,
        now: Instant,
    ): UnmatchOutcome? = null

    /**
     * Everyone [userId] unmatched or was unmatched by (S2-1): never dealt to them in Swipe or Psync again.
     * The default (test fakes) knows of no unmatch.
     */
    suspend fun listUnmatchedUserIds(userId: UUID): Set<UUID> = emptySet()

    /** Marks outbox rows delivered by the request's fast path. No-op for a repository without an outbox. */
    suspend fun markSideEffectsDelivered(
        ids: List<UUID>,
        now: Instant,
    ) = Unit
}

data class SwipeDeckResult(
    val viewerHadLocation: Boolean,
    /** In natural order: the page window (`limit` unboosted) and the boosted that may take a boost slot. */
    val cards: List<SwipeCardRecord>,
    /** S2-3 review S3: the natural order of the first `orderWindow` unboosted ids and the boosted. */
    val naturalOrder: List<SwipeDeckNaturalEntry> = emptyList(),
    /** True when [naturalOrder] holds everyone this rank could deal (nothing was cut by the window). */
    val naturalOrderComplete: Boolean = true,
    /**
     * The viewer's cell (or browsed cell) the order was ranked from, keyed (`SwipeRankingKey`, never a
     * readable location); a stored order is for one cell.
     */
    val viewerCellKey: String? = null,
)

/** S2-3 review S3: one id of a deck session's stored natural order. */
data class SwipeDeckNaturalEntry(
    val userId: UUID,
    val boosted: Boolean,
    /**
     * S2-3b review: stored only because it held a live Pineapple Like, past the order window. A later
     * page deals it only while it is still a front Pineapple card; otherwise it waits for the next
     * whole-radius rank to place it naturally (SwipeDeckQueryAction.rankStoredOrder).
     */
    val pineappleOnly: Boolean = false,
)

data class SwipeActionPreconditionCheck(
    val deckCardActionable: Boolean,
    val targetEligible: Boolean,
    val viewerTravelLocationId: UUID? = null,
    /** The target accepts notes with Pineapple Likes. */
    val targetAcceptsNotes: Boolean,
    /** The dealt card exists but a swipe was already recorded on it (a second device raced this one). */
    val deckCardAlreadyUsed: Boolean = false,
    /**
     * S2-4a "Who can like me": the target admits the viewer's kinds as that target may know them (a linked
     * viewer is a couple only when their partner is shown to the target). No exemption for a target who
     * already likes the viewer (that like is answered from Likes You). Read for likes and Pineapple Likes
     * only. Defaults true for fakes that predate it.
     */
    val targetAdmitsLike: Boolean = true,
)

data class SwipeDeckSessionState(
    val session: SwipeDeckSessionRecord,
    val targetUserIds: Set<UUID>,
)

data class SwipeDeckSessionRecord(
    val sessionId: UUID,
    val deckSessionToken: String,
    val deckSessionTokenHash: String,
    val viewerUserId: UUID,
    val scopeHash: String,
    val radiusMeters: Int,
    val pageLimit: Int,
    val filterPayload: String,
    val generatedAt: Instant,
    val expiresAt: Instant,
    /**
     * S2-3 review S3: the deck's natural order as ranked for page 1 (JSON, SwipeDeckNaturalOrder), so
     * later pages re-rank only these ids. Null = keep what is stored (an upsert never clears it).
     */
    val naturalOrder: String? = null,
)

data class SwipeDeckSessionCardRecord(
    val cardId: UUID,
    val sessionId: UUID,
    val viewerUserId: UUID,
    val targetUserId: UUID,
    val cardTokenHash: String,
    val position: Int,
    val dealtAt: Instant,
    // The linked partner whose mini was on the card as dealt (V144); null when none was shown.
    val shownPartnerUserId: UUID? = null,
)

data class SwipeCardRecord(
    val userId: UUID,
    val displayName: String,
    val displayAge: Int?,
    val thumbnailMediaAssetId: UUID?,
    val showDistance: Boolean,
    val distanceMeters: Double,
    val linkedPartnerUserId: UUID? = null,
    val linkedPartnerDisplayName: String? = null,
    val linkedPartnerThumbnailMediaAssetId: UUID? = null,
    val bio: String? = null,
    val thumbnailMediaAssetIds: List<UUID> = emptyList(),
    val verified: Boolean = false,
    /** The visible linked partner is photo-verified; with [verified] it makes the couple badge. */
    val linkedPartnerVerified: Boolean = false,
    /**
     * The visible linked partner's own declared age and gender key, for the partner mini's marks (as on
     * the Grid). Filled only by the same gated partner row as [linkedPartnerUserId]; every place that
     * strips the partner strips these too.
     */
    val linkedPartnerAge: Int? = null,
    val linkedPartnerGender: String? = null,
    /**
     * Target has an active travel_locations row. Surfaced as a "Visiting" pill
     * on the swipe card (SWIPE_IMPLEMENTATION_SPEC L348) so the viewer knows
     * the person is browsing their area in passport mode, not local.
     */
    val visiting: Boolean = false,
    /**
     * S2-3: dealt by a relaxation step (the deck ran thin), so this person is outside at least one of
     * the viewer's soft filters. On the card as `outsideYourFilters`.
     */
    val outsideYourFilters: Boolean = false,
    /** S2-3 placement metadata (SwipeDeckPlacement): boosted. Never on the card. */
    val boosted: Boolean = false,
    /**
     * S2-3b (SwipeDeckPineapple): when this person's live Pineapple Like on the viewer was sent, on the
     * viewer's own filters only; null for everyone else. Places the card at the front of the page and
     * shows on the card as `pineappleLike` (the time itself never leaves the server).
     */
    val pineappleLikedAt: java.time.Instant? = null,
    /** S2-3b: that Pineapple Like's note, shown on the card as `pineappleNote`. Never logged. */
    val pineappleNote: String? = null,
    /**
     * S2-4b identity and "In common" fields (SwipeCardIdentity, hydrated per viewer for the page; never
     * pooled): gender key, Fresh, the Tonight pill, announced visiting dates, and the peek's tags. Tags
     * are never logged.
     */
    val gender: String? = null,
    val fresh: Boolean = false,
    val tonightActive: Boolean = false,
    val visitingFrom: java.time.LocalDate? = null,
    val visitingUntil: java.time.LocalDate? = null,
    val lifestyleTags: List<String> = emptyList(),
    val experienceLevel: String? = null,
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
)

data class SwipeActionResult(
    val recorded: Boolean,
    val match: MatchRecord?,
    val newlyRecorded: Boolean = recorded,
    /** The swipe needed paid inventory and the actor had none left; nothing was recorded. */
    val inventoryUnavailable: Boolean = false,
    /**
     * The side effects this call wrote to the match side-effect outbox in its own transaction, for
     * the caller to deliver right after commit. Null when the repository keeps no outbox (in-memory
     * test fakes): the service then plans the same effects itself and delivers them in-process.
     */
    val sideEffects: List<MatchSideEffect>? = null,
    /**
     * Reach: the swipe was to be recorded only if it matched (`requireMatch`), and it did not (the
     * target's like went in the meantime), so nothing was recorded or spent.
     */
    val requiredMatchMissing: Boolean = false,
    /** S2-6a: a like the actor's like cap had no room for; nothing was recorded. */
    val likeCapReached: Boolean = false,
    /**
     * P-3b R2: the match made (or already there) with the other partner of the Psync couple whose shared
     * like this match answered, when the actor is together-open. Null otherwise.
     */
    val pairMatch: MatchRecord? = null,
)

/** Paid inventory a swipe spends inside its own record transaction. */
enum class SwipeInventorySpend(
    val inventoryType: String,
    /**
     * Whether the action keeps the spent `premium_inventory.id`. A Pineapple Like does (with or
     * without a note), because rewinding it refunds that row.
     */
    val storesInventoryId: Boolean,
) {
    PINEAPPLE_LIKE("pineapple_like", storesInventoryId = true),
}

data class SwipeActionRecord(
    val actionId: UUID,
    val actorUserId: UUID,
    val targetUserId: UUID,
    val action: String,
    val noteText: String?,
    val createdAt: Instant,
    val rewoundAt: Instant?,
    val match: MatchRecord?,
)

data class SwipeRewindCandidateRecord(
    val actionId: UUID,
    val targetUserId: UUID,
    val action: String,
    val card: SwipeCardRecord,
    /**
     * `premium_inventory.id` decremented when this action was recorded, or null
     * if no inventory was consumed (Likes/Passes never consume). When non-null,
     * the rewind must refund this row atomically with the action rollback.
     */
    val consumedInventoryId: UUID? = null,
    // RT-4 review (R7): a Pineapple Like that carried a note; its rewind refunds nothing, and the
    // response says so (SwipeRewindResponseDto.pineappleRefunded).
    val hadNote: Boolean = false,
)

data class MatchRecord(
    val matchId: UUID,
    val userA: UUID,
    val userB: UUID,
    val createdAt: Instant,
)
