package com.pynapli.server.psync

import com.pynapli.server.discovery.PartnerFilterSql
import com.pynapli.server.media.EligibleRenditions
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaThumbnailRepository
import com.pynapli.server.media.MediaThumbnails
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.swipe.SwipeDeckRequestParser
import com.pynapli.server.swipe.SwipeDeckTokenCodec
import com.pynapli.shared.network.dto.PsyncDeckCardDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import java.time.Clock
import java.time.Instant
import java.util.UUID

internal class PsyncDeckCoordinator(
    private val repository: PsyncSessionRepository,
    private val deckGenerator: PsyncDeckGenerator?,
    private val blockRepository: BlockRepository?,
    private val hiddenProfileRepository: HiddenProfileRepository?,
    private val presenceService: PresenceService?,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver?,
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val clock: Clock,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // S2-5b review: which stored deck photos are still eligible, and which renditions ready. Null (tests
    // that don't wire it) re-issues every stored photo URL as before.
    private val photoEligibility: MediaThumbnailRepository? = null,
    // S2-7: a Psync card's dot shows only for members the Swipe deck could show (the Swipe presence gate).
    private val presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
    // P-4 M2: the deal's radius is capped at the couple's plan reach (null: no cap, as before).
    private val reach: PsyncReach? = null,
) {
    suspend fun activateWithGeneratedDeck(
        sessionId: UUID,
        session: PsyncSession,
    ): PsyncSessionRepository.MutateOutcome {
        val partnerId = session.partnerIdForInitiator() ?: throw PsyncException("PSYNC_INVALID_STATE")
        val generator = deckGenerator ?: throw PsyncException(PSYNC_DECK_EMPTY)

        val oversample = (session.deckSize * 2).coerceAtMost(PSYNC_MAX_RANK_LIMIT)
        // P-4 M2: the agreed filters, strictly (the Psync rank never relaxes). A radius beyond the couple's
        // reach as it is now (a plan lapsed since the setup) is refused visibly, never clamped.
        reach?.requireRadiusAllowed(session.initiatorUserId, listOf(session.initiatorUserId, partnerId), session.filters)
        val dealFilters = session.filters
        // P-4 M12: cards both partners answered in an earlier session within 30 days stay out. Only cards
        // BOTH answered, in the same session: a lone decision never removes a card for the couple, and a
        // card neither reached comes back. Read before ranking so they never take an oversampled slot.
        val bothAnswered =
            repository.coupleAnsweredTargets(
                session.initiatorUserId,
                partnerId,
                clock.instant().minus(PSYNC_ANSWERED_EXCLUSION_WINDOW),
            )
        // Partner minis and the Linked / verified-couples filters hold for BOTH partners (PSYNC_SPEC).
        val ranked = generator.rankStrictDeckForCouple(session.initiatorUserId, partnerId, dealFilters, oversample, bothAnswered)

        val rankedIds = ranked.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
        // Defense in depth for the partner filters and "No single men" (plan G2-3): the couple rank
        // above already applies them for both partners; this re-check makes the deck hold that rule
        // even if a generator ranked from one view only.
        val partnerFilterFails = partnerFilterFailures(session, partnerId, rankedIds)
        val excluded =
            buildSet {
                add(session.initiatorUserId)
                add(partnerId)
                addAll(blockedOrHiddenTargets(session.initiatorUserId, partnerId))
                // The ranker ran from the initiator's side only. Drop anyone EITHER partner has
                // already swiped on, matched with or reported, so nobody is asked twice.
                addAll(repository.alreadySettledTargets(listOf(session.initiatorUserId, partnerId), rankedIds))
                addAll(partnerFilterFails)
                // Also after ranking: a generator that ignored the exclusions still deals none of them.
                addAll(bothAnswered)
            }
        val deckCards =
            ranked
                .asSequence()
                .filter { runCatching { UUID.fromString(it.userId) }.getOrNull()?.let { id -> id !in excluded } ?: false }
                .distinctBy { it.userId }
                .take(session.deckSize)
                .toList()
        if (deckCards.isEmpty()) throw PsyncException(PSYNC_DECK_EMPTY)

        val now = clock.instant()
        val deckSessionId = UUID.randomUUID()
        // M1 (P-2): the deal sets the session's deadline (activateWithDeck writes the same instant), and
        // every deck read re-issues tokens from the stored one, so the tokens must carry it from the start.
        val dealt = session.copy(expiresAt = psyncSessionDeadline(now))
        val cards =
            deckCards.mapIndexed { position, card ->
                val targetId = UUID.fromString(card.userId)
                val rawToken = issueCardToken(dealt, deckSessionId, targetId, position, now)
                PsyncSessionCard(
                    id = UUID.randomUUID(),
                    sessionId = sessionId,
                    position = position,
                    targetUserId = targetId,
                    cardTokenHash = deckTokenCodec.tokenHash(rawToken),
                    snapshot = card,
                    dealtAt = now,
                )
            }

        return repository.activateWithDeck(sessionId, deckSessionId, cards, now, session.setupVersion)
    }

    /** Ranked ids failing the partner-derived filters from either partner's view (plan G2-3). */
    private suspend fun partnerFilterFailures(
        session: PsyncSession,
        partnerId: UUID,
        rankedIds: List<UUID>,
    ): Set<UUID> {
        if (rankedIds.isEmpty()) return emptySet()
        val filters =
            runCatching {
                SwipeDeckRequestParser
                    .parse(session.filters, minRadiusMeters = 0, maxRadiusMeters = Int.MAX_VALUE, maxLimit = Int.MAX_VALUE)
                    .filters
            }.getOrElse { throw PsyncException("INVALID_PSYNC_FILTER") }
        if (!PartnerFilterSql.appliesTo(filters)) return emptySet()
        // Both partners as viewers, and the union of the people hiding from either: the same predicate
        // and binding the Psync rank uses (SwipeDeckQueryAction partnerHiddenIds, coViewerUserId), so
        // a card passes only when its partner is shown to BOTH and satisfies the filter.
        val viewers = listOf(session.initiatorUserId, partnerId)
        val hiddenFromEither =
            contactBlockVisibility
                ?.let { it.hiddenFrom(session.initiatorUserId) + it.hiddenFrom(partnerId) }
                .orEmpty()
        val passing = repository.partnerFilterMatches(viewers, rankedIds, filters, hiddenFromEither)
        return rankedIds.filterNot { it in passing }.toSet()
    }

    /** The shared ordered deck for a participant; each card carries the viewer's OWN action only. */
    suspend fun buildDeckResponse(
        session: PsyncSession,
        viewerUserId: UUID,
        // The caller's drop pass for this request, when it already made one (getDeck's completion check).
        drops: PsyncDeckDrops? = null,
    ): PsyncDeckResponseDto {
        val partnerId = session.partnerIdForInitiator()
        // P-1: a card drops from BOTH views once it no longer holds for the couple (blocks, hides, reports,
        // or the target no longer passes Swipe's eligibility rule).
        val (deckCards, invalidated) = drops ?: dropsFor(session)
        // "Hide from people you know", per person: a card of someone hiding from THIS viewer is left out
        // of this viewer's view of the shared deck only (their partner still sees and answers it, so the
        // hidden person's world is the same whether or not the address was theirs), and a partner mini
        // of such a person comes off the card (with the couple badge).
        val hiddenFromViewer = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        // A dealt card is stored whole, partner mini (with age and gender marks) included. A partner
        // the viewer has since blocked, been blocked by or hidden comes off on read, like the contact
        // hide above (review 2026-12-01): the stored deal never outranks a later block.
        val partnerGone =
            hiddenFromViewer +
                blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty() +
                hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty()
        val cards = deckCards.filterNot { it.targetUserId in invalidated || it.targetUserId in hiddenFromViewer }
        val myActions = repository.listActionsForActor(session.id, viewerUserId).associate { it.targetUserId to it.action }
        // P-3: "You both liked": only cards the viewer liked and the partner liked too, decided in SQL, so the
        // partner's other decisions never reach this read. Derived on every read, so it always reflects the
        // decisions as they stand (Psync decisions are final, with no rewind).
        val bothLiked = repository.bothLikedTargets(session.id, viewerUserId)
        val online = onlineFor(cards.map { it.targetUserId })
        // P-4 L4 "In common": the target's own peek tags, read now (not from the shared snapshot). The client
        // intersects them with the VIEWER's own profile, so each partner's In common is between them and the
        // target only; nothing here is either partner's data.
        val peekTags = repository.peekTagsAmong(cards.map { it.targetUserId })
        // S2-4b review: Playing tonight is re-checked on read, for both partners as when dealt, and ANDed
        // with the snapshot, so a pause or an end drops the pill at once. New stays the dealt snapshot.
        val tonightCandidates = cards.filter { it.snapshot.tonightActive }.map { it.targetUserId }
        val stillTonight =
            if (tonightCandidates.isEmpty()) {
                emptySet()
            } else {
                repository.liveTonightTargets(listOfNotNull(session.initiatorUserId, partnerId), tonightCandidates)
            }
        val snapshots =
            cards.map { card ->
                card.snapshot
                    .copy(
                        online = card.targetUserId in online,
                        tonightActive = card.snapshot.tonightActive && card.targetUserId in stillTonight,
                        lifestyleTags = peekTags[card.targetUserId]?.lifestyleTags.orEmpty(),
                        experienceLevel = peekTags[card.targetUserId]?.experienceLevel,
                        logisticsTags = peekTags[card.targetUserId]?.logisticsTags.orEmpty(),
                        intents = peekTags[card.targetUserId]?.intents.orEmpty(),
                        // Never on Psync (the trip rule reads one partner's area), even on an older snapshot.
                        visitingFrom = null,
                        visitingUntil = null,
                    ).let { snapshot ->
                        if (snapshot.linkedPartner?.userId?.let { runCatching { UUID.fromString(it) }.getOrNull() } in partnerGone) {
                            snapshot.copy(linkedPartner = null, coupleVerified = false)
                        } else {
                            snapshot
                        }
                    }
            }
        val photoStatus = photoStatusFor(snapshots.flatMapTo(HashSet()) { it.storedPhotoAssetIds() })
        val items =
            cards.mapIndexed { index, card ->
                val rawToken =
                    issueCardToken(
                        session = session,
                        deckSessionId = session.deckSessionId!!,
                        targetUserId = card.targetUserId,
                        position = card.position,
                        generatedAt = session.startedAt!!,
                    )
                PsyncDeckCardDto(
                    // The snapshot's signed photo links expire within minutes; issue fresh ones, for
                    // the photos that are still showable.
                    card = snapshots[index].withFreshPhotoUrls(mediaAssetUrlResolver, photoStatus),
                    cardToken = rawToken,
                    viewerAction = myActions[card.targetUserId],
                    bothLiked = card.targetUserId in bothLiked,
                )
            }
        // Every dropped card this viewer already answered still counts toward their deck, so their count
        // and their acted count stay consistent; only unanswered ones come off (P-1: all dropped cards,
        // not only contact hides, so the count matches what completion waits for).
        val progress =
            PsyncDeckProgress.of(
                session = session,
                deckTargetIds = deckCards.map { it.targetUserId },
                invalidated = invalidated,
                hiddenFromViewer = hiddenFromViewer,
                answered = myActions.keys,
            )
        return PsyncDeckResponseDto(sessionId = session.id.toString(), deckSize = progress.deckSize, cards = items)
    }

    /**
     * P-1: each participant's progress through the shared deck, counting only cards still valid for them.
     * A dropped card (blocks, hides, reports, ineligibility, someone hiding from that participant) they
     * never answered is no longer waited for, so a card dropped mid-session can't hold completion hostage.
     */
    suspend fun progressByParticipant(
        session: PsyncSession,
        drops: PsyncDeckDrops? = null,
    ): Map<UUID, PsyncDeckProgress> {
        val (deckCards, invalidated) = drops ?: dropsFor(session)
        val deckTargetIds = deckCards.map { it.targetUserId }
        return session.participants.associate { participant ->
            val userId = participant.userId
            userId to
                PsyncDeckProgress.of(
                    session = session,
                    deckTargetIds = deckTargetIds,
                    invalidated = invalidated,
                    hiddenFromViewer = contactBlockVisibility?.hiddenFrom(userId).orEmpty(),
                    answered = repository.listActionsForActor(session.id, userId).mapTo(HashSet()) { it.targetUserId },
                )
        }
    }

    /** P-1: [session]'s dealt cards and which of them no longer hold for the couple, in one read each. */
    suspend fun dropsFor(session: PsyncSession): PsyncDeckDrops {
        val deckCards = repository.listDeckCards(session.id)
        val invalidated = droppedForCouple(session.participants.map { it.userId }, deckCards.map { it.targetUserId })
        return PsyncDeckDrops(deckCards, invalidated)
    }

    /**
     * P-1: the deck targets that no longer hold for the couple, from the repository's one deck-scoped read
     * (psyncInvalidTargets: Swipe's eligibility rule, blocks either way, hides and reports by either
     * partner). Contact hides are per viewer and are applied separately.
     */
    private suspend fun droppedForCouple(
        participantIds: List<UUID>,
        deckTargetIds: List<UUID>,
    ): Set<UUID> {
        if (deckTargetIds.isEmpty()) return emptySet()
        val dropped = repository.invalidDeckTargets(participantIds, deckTargetIds)
        // Only the asked-about cards, whatever an implementation returns.
        return deckTargetIds.filterTo(HashSet()) { it in dropped }
    }

    /** Everyone hiding from [userId] ("Hide from people you know"); empty when that feature is not wired. */
    suspend fun hiddenFrom(userId: UUID): Set<UUID> = contactBlockVisibility?.hiddenFrom(userId).orEmpty()

    /**
     * How many cards of [sessionId]'s deck [userId] never gets and never answered (every dropped card:
     * blocks, hides, reports, ineligibility, people hiding from them). A card they answered before it
     * dropped stays counted, since their acted count holds it. Zero before a deck is dealt.
     *
     * Live only while the session is active or paused. Once it has ended the count is the one frozen at
     * completion (PsyncSessionParticipant.finalDroppedUnanswered), or zero for a session that never
     * completed (cancelled), so re-fetching an old session can't reveal what later happened to its targets.
     */
    suspend fun droppedUnansweredCount(
        sessionId: UUID,
        status: String,
        participantIds: List<UUID>,
        userId: UUID,
    ): Int {
        if (status !in PSYNC_STARTED_STATUSES) {
            if (status != PSYNC_STATUS_COMPLETED) return 0
            val session = repository.findById(sessionId, withDisplayNames = false) ?: return 0
            return session.participants.firstOrNull { it.userId == userId }?.finalDroppedUnanswered ?: 0
        }
        val deckTargetIds = repository.listDeckCards(sessionId).map { it.targetUserId }
        if (deckTargetIds.isEmpty()) return 0
        val dropped = droppedForCouple(participantIds, deckTargetIds) + contactBlockVisibility?.hiddenFrom(userId).orEmpty()
        val answered = repository.listActionsForActor(sessionId, userId).mapTo(HashSet()) { it.targetUserId }
        return deckTargetIds.count { it in dropped && it !in answered }
    }

    /**
     * "Hide from people you know": [actorUserId] did something [targetUserId] can see. P-3: called only for
     * pairs a completion delivered (a shared like or a match), never at submit, since a Psync like is private
     * until then and a lone one never leaves the couple (PsyncActiveSessionActions.noteDeliveredActs).
     */
    suspend fun noteActToward(
        actorUserId: UUID,
        targetUserId: UUID,
    ) {
        contactBlockVisibility?.noteActToward(actorUserId, targetUserId)
    }

    /**
     * "Hide from people you know": [targetUserId] hides from [userId], so [userId] can't act on that
     * card (the deck response already leaves it out for them; their partner still can).
     */
    suspend fun targetHidesFrom(
        userId: UUID,
        targetUserId: UUID,
    ): Boolean = contactBlockVisibility?.isHiddenFrom(userId, targetUserId) == true

    /** Targets blocked (either direction) or hidden by EITHER partner — invalid for the deck. */
    suspend fun blockedOrHiddenTargets(
        partnerA: UUID,
        partnerB: UUID,
    ): Set<UUID> =
        buildSet {
            blockRepository?.let {
                addAll(it.listBlockedRelatedUserIds(partnerA))
                addAll(it.listBlockedRelatedUserIds(partnerB))
            }
            hiddenProfileRepository?.let {
                addAll(it.listHiddenProfileIds(partnerA))
                addAll(it.listHiddenProfileIds(partnerB))
            }
            // "Hide from people you know" is applied per person, not here (see buildDeckResponse).
        }

    fun issueCardToken(
        session: PsyncSession,
        deckSessionId: UUID,
        targetUserId: UUID,
        position: Int,
        generatedAt: Instant,
    ): String =
        deckTokenCodec.issueCardToken(
            deckSessionId = deckSessionId.toString(),
            viewerUserId = session.initiatorUserId,
            targetUserId = targetUserId,
            scopeHash = "psync:${session.id}",
            generatedAt = generatedAt,
            expiresAt = session.expiresAt,
            position = position,
        )

    /**
     * One lookup per deck read. Not caught: on failure the read fails like any other deck query, rather
     * than re-issuing photos whose eligibility is unknown.
     */
    private suspend fun photoStatusFor(ids: Set<UUID>): EligibleRenditions? {
        val repository = photoEligibility ?: return null
        if (mediaAssetUrlResolver == null) return null
        return repository.eligibleRenditionsAmong(ids, MediaThumbnails.VARIANT)
    }

    private suspend fun onlineFor(userIds: List<UUID>): Set<UUID> =
        com.pynapli.server.swipe
            .onlineSwipeUserIdsFor(presenceService, userIds, presenceVisibility)
}

/** A session's dealt cards and the targets among them dropped for the couple (P-1). */
internal data class PsyncDeckDrops(
    val deckCards: List<PsyncSessionCard>,
    val invalidated: Set<UUID>,
)

/**
 * One participant's place in the shared deck. [deckSize]: the cards they get or already answered.
 * [finished]: every card still valid for them is answered.
 */
internal data class PsyncDeckProgress(
    val deckSize: Int,
    val finished: Boolean,
) {
    companion object {
        fun of(
            session: PsyncSession,
            deckTargetIds: List<UUID>,
            invalidated: Set<UUID>,
            hiddenFromViewer: Set<UUID>,
            answered: Set<UUID>,
        ): PsyncDeckProgress {
            val droppedUnanswered =
                deckTargetIds.count { (it in invalidated || it in hiddenFromViewer) && it !in answered }
            val validUnanswered =
                deckTargetIds.count { it !in invalidated && it !in hiddenFromViewer && it !in answered }
            return PsyncDeckProgress(
                deckSize = (session.deckSize - droppedUnanswered).coerceAtLeast(0),
                finished = deckTargetIds.isNotEmpty() && validUnanswered == 0,
            )
        }
    }
}
