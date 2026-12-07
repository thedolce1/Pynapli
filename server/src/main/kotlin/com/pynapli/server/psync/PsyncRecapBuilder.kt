package com.pynapli.server.psync

import com.pynapli.shared.network.dto.PsyncMatchDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import java.util.UUID

internal class PsyncRecapBuilder(
    private val repository: PsyncSessionRepository,
    // P-5 L8: everyone hiding from any of the couple ("Hide from people you know"); empty when not wired.
    private val hiddenFromAny: suspend (List<UUID>) -> Set<UUID> = { emptySet() },
) {
    /**
     * Recap is recap, NOT a score (PSYNC_SPEC): aggregate counts only. soloMatchCount is always
     * the VIEWER's OWN solo passthrough matches — a partner's solo matches stay private. P-3 (F1):
     * resolution no longer makes solo matches, so for a session resolved since then soloMatchCount
     * is 0 and partnerSoloMatchCount is 0 or null; both are kept for sessions resolved before, and
     * for older clients.
     *
     * P-5: the counts are the ones frozen at completion (V163), so neither a later block, ban or deletion
     * nor the decision retention sweep changes them; a session that has none (it never completed through
     * P-5's freeze, or predates the V163 backfill) falls back to counting. The listed together matches are
     * re-filtered on every read (L8).
     */
    suspend fun buildRecap(
        session: PsyncSession,
        viewerUserId: UUID,
    ): PsyncRecapDto {
        val matches = repository.listSessionMatches(session.id)
        val together = matches.filter { it.kind == "together" }
        val mySolo = matches.count { it.kind == "solo" && it.ownerUserId == viewerUserId }
        // PSYNC_SPEC: solo passthrough is private by default. Only surface the partner's solo
        // count if THEY opted in (discovery_settings.share_psync_solo_matches); else null.
        val partnerId = session.participants.firstOrNull { it.userId != viewerUserId }?.userId
        val partnerSolo =
            if (partnerId != null && repository.isSoloShareEnabled(partnerId)) {
                matches.count { it.kind == "solo" && it.ownerUserId == partnerId }
            } else {
                null
            }
        val me = session.participants.firstOrNull { it.userId == viewerUserId }
        val gone = goneForCouple(session, together.map { it.targetUserId })
        return PsyncRecapDto(
            sessionId = session.id.toString(),
            status = session.status,
            // What the viewer actually got through, not the deck size: a session can end early
            // (a partner left, the deadline passed) with cards nobody reached. P-5: answers on cards that
            // were not dropped, frozen at completion.
            profilesReviewed = me?.finalReviewed ?: repository.countActionsForActor(session.id, viewerUserId),
            bothLikedCount = session.participants.firstNotNullOfOrNull { it.finalBothLiked } ?: repository.countBothLiked(session.id),
            // The count stays as resolved (frozen); only the listed people below are re-filtered.
            togetherMatchCount = together.size,
            soloMatchCount = mySolo,
            partnerSoloMatchCount = partnerSolo,
            startedAt = session.startedAt?.toString(),
            endedAt = session.endedAt?.toString(),
            filtersSummary = session.filters.toPsyncFiltersSummary(),
            togetherMatches =
                together.filterNot { it.targetUserId in gone }.map {
                    PsyncMatchDto(
                        targetUserId = it.targetUserId.toString(),
                        displayName = it.displayName,
                        kind = it.kind,
                    )
                },
        )
    }

    /**
     * P-5 L8: the listed together-match targets no longer shown to the couple, read now from BOTH partners'
     * sides with the deck's own rule (psyncInvalidTargets: banned, deleted, hidden, incognito, off Swipe, a
     * block either way, a hide or a report by either partner), plus an unmatch with either partner and
     * someone hiding from either partner. The same set for both partners, so the two recaps list the same
     * people.
     */
    private suspend fun goneForCouple(
        session: PsyncSession,
        targetUserIds: List<UUID>,
    ): Set<UUID> {
        val targets = targetUserIds.distinct()
        if (targets.isEmpty()) return emptySet()
        val participantIds = session.participants.map { it.userId }
        return repository.recapHiddenTargets(participantIds, targets) + hiddenFromAny(participantIds)
    }
}
