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
                // P-5 M8: someone hiding from EITHER partner ("Hide from people you know") is never dealt,
                // so both partners get the same deck and the same count from the start.
                addAll(hiddenFromAny(listOf(session.initiatorUserId, partnerId)))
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
        val participantIds = session.participants.map { it.userId }
        // P-1 + P-5 M8: a card drops from BOTH views once it no longer holds for the couple (blocks, hides,
        // reports, the target no longer passes Swipe's eligibility rule, or the target hides from EITHER
        // partner with "Hide from people you know"). One set for both, so both partners see the same cards
        // and the same deck size, and neither can compare counts to learn about the other's blocks.
        val (deckCards, invalidated, hiddenFromEither) = drops ?: dropsFor(session)
        val cards = deckCards.filterNot { it.targetUserId in invalidated }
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
        // P-5 L9a: a dealt card is stored whole, partner mini included. The mini shows only while that partner
        // is still the target's linked partner and may be shown to BOTH partners now (the owner's
        // partner_visibility, blocks either way, hides: CoupleVerifiedFilterSql.partnerShownToViewer), and
        // hides from neither ("Hide from people you know"): the deal's strictest rule, re-read, so a later
        // partner_visibility change, unlink, block or hide takes the mini off at once, for both partners.
        val miniOwners = cards.filter { it.snapshot.linkedPartner != null }.map { it.targetUserId }
        val shownPartners =
            if (miniOwners.isEmpty()) emptyMap() else repository.linkedPartnersShownToAll(participantIds, miniOwners)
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
                        val mini = snapshot.linkedPartner ?: return@let snapshot
                        val miniId = runCatching { UUID.fromString(mini.userId) }.getOrNull()
                        if (miniId == null || miniId in hiddenFromEither || shownPartners[card.targetUserId] != miniId) {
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
        // P-5 M8: the deck size is the dealt size minus every dropped card, answered or not: the same number
        // for both partners (the card list above is the same for both too).
        val progress =
            PsyncDeckProgress.of(
                session = session,
                deckTargetIds = deckCards.map { it.targetUserId },
                dropped = invalidated,
                answered = myActions.keys,
            )
        return PsyncDeckResponseDto(sessionId = session.id.toString(), deckSize = progress.deckSize, cards = items)
    }

    /**
     * P-1 / P-5: each participant's progress through the shared deck. A dropped card (blocks, hides, reports,
     * ineligibility, someone hiding from either partner) is gone for both: never waited for and never
     * counted, so a card dropped mid-session can't hold completion hostage and the two counts never differ.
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
                    dropped = invalidated,
                    answered = repository.listActionsForActor(session.id, userId).mapTo(HashSet()) { it.targetUserId },
                )
        }
    }

    /** P-1 / P-5: [session]'s dealt cards and which of them are dropped for the couple, in one read each. */
    suspend fun dropsFor(session: PsyncSession): PsyncDeckDrops {
        val deckCards = repository.listDeckCards(session.id)
        val participantIds = session.participants.map { it.userId }
        // Read once per deck read or submit: the drop set and the deck read's partner-mini strip both use it.
        val hiddenFromCouple = if (deckCards.isEmpty()) emptySet() else hiddenFromAny(participantIds)
        val invalidated = droppedForCouple(participantIds, deckCards.map { it.targetUserId }, hiddenFromCouple)
        return PsyncDeckDrops(deckCards, invalidated, hiddenFromCouple)
    }

    /**
     * P-1 / P-5 M8: the deck targets dropped for the couple: the repository's one deck-scoped read
     * (psyncInvalidTargets: Swipe's eligibility rule, blocks either way, hides and reports by either
     * partner) plus everyone hiding from EITHER partner ("Hide from people you know"). One set, applied to
     * both partners.
     */
    private suspend fun droppedForCouple(
        participantIds: List<UUID>,
        deckTargetIds: List<UUID>,
        hiddenFromCouple: Set<UUID>,
    ): Set<UUID> {
        if (deckTargetIds.isEmpty()) return emptySet()
        val dropped = repository.invalidDeckTargets(participantIds, deckTargetIds) + hiddenFromCouple
        // Only the asked-about cards, whatever an implementation returns.
        return deckTargetIds.filterTo(HashSet()) { it in dropped }
    }

    /** Everyone hiding from [userId] ("Hide from people you know"); empty when that feature is not wired. */
    suspend fun hiddenFrom(userId: UUID): Set<UUID> = contactBlockVisibility?.hiddenFrom(userId).orEmpty()

    /** P-5 M8: everyone hiding from any of [userIds] (the couple's union); empty when not wired. */
    suspend fun hiddenFromAny(userIds: List<UUID>): Set<UUID> {
        val visibility = contactBlockVisibility ?: return emptySet()
        val hidden = HashSet<UUID>()
        for (userId in userIds.distinct()) hidden += visibility.hiddenFrom(userId)
        return hidden
    }

    /**
     * P-5 M8: how many of [sessionId]'s dealt cards are dropped for the couple, answered or not. One count,
     * the same for both partners, so the deck size each is shown is the same. Zero before a deck is dealt.
     *
     * Live only while the session is active or paused. Once it has ended the count is the one frozen at
     * completion (PsyncSessionParticipant.finalDroppedUnanswered; the larger row for a session completed
     * before P-5, which V163 equalised), or zero for a session that never completed (cancelled), so
     * re-fetching an old session can't reveal what later happened to its targets.
     */
    suspend fun droppedCount(
        sessionId: UUID,
        status: String,
        participantIds: List<UUID>,
    ): Int {
        if (status !in PSYNC_STARTED_STATUSES) {
            if (status != PSYNC_STATUS_COMPLETED) return 0
            val session = repository.findById(sessionId, withDisplayNames = false) ?: return 0
            return session.participants.mapNotNull { it.finalDroppedUnanswered }.maxOrNull() ?: 0
        }
        val deckTargetIds = repository.listDeckCards(sessionId).map { it.targetUserId }
        if (deckTargetIds.isEmpty()) return 0
        return droppedForCouple(participantIds, deckTargetIds, hiddenFromAny(participantIds)).size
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
            // "Hide from people you know" is added by the deal itself (hiddenFromAny, P-5 M8).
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

/**
 * A session's dealt cards and the targets among them dropped for the couple (P-1). [hiddenFromCouple]:
 * everyone hiding from either partner ("Hide from people you know", P-5 M8), read once with the drops and
 * reused by the deck read's partner-mini strip.
 */
internal data class PsyncDeckDrops(
    val deckCards: List<PsyncSessionCard>,
    val invalidated: Set<UUID>,
    val hiddenFromCouple: Set<UUID> = emptySet(),
)

/**
 * One participant's place in the shared deck (P-5 M8). [deckSize]: the dealt cards minus every dropped
 * card, answered or not, the same for both partners. [acted]: this participant's answers on cards not
 * dropped. [finished]: every card not dropped is answered.
 */
internal data class PsyncDeckProgress(
    val deckSize: Int,
    val acted: Int,
    val finished: Boolean,
) {
    companion object {
        fun of(
            session: PsyncSession,
            deckTargetIds: List<UUID>,
            dropped: Set<UUID>,
            answered: Set<UUID>,
        ): PsyncDeckProgress {
            val droppedCount = deckTargetIds.count { it in dropped }
            val validUnanswered = deckTargetIds.count { it !in dropped && it !in answered }
            return PsyncDeckProgress(
                deckSize = (session.deckSize - droppedCount).coerceAtLeast(0),
                acted = deckTargetIds.count { it !in dropped && it in answered },
                finished = deckTargetIds.isNotEmpty() && validUnanswered == 0,
            )
        }
    }
}
