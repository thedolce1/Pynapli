package com.pynapli.server.psync

import com.pynapli.shared.network.dto.PsyncMatchDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import java.util.UUID

internal class PsyncRecapBuilder(
    private val repository: PsyncSessionRepository,
    // P-5 L8: everyone hiding from one member ("Hide from people you know"); empty when not wired.
    private val hiddenFrom: suspend (UUID) -> Set<UUID> = { emptySet() },
    // P-8: each listed together match names the couple's group with the target, only to a member of it.
    private val psyncGroupConversationLookup: com.pynapli.server.messaging.PsyncGroupConversationLookup? = null,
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
     * P-5's freeze: a session an older replica completed after V163 during a rolling deploy) falls back
     * to counting the decisions still stored, and so reads 0 once the 90-day sweep has deleted them; it
     * never fails. The listed together matches are re-filtered on every read, per viewer (L8).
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
        val gone = goneForViewer(viewerUserId, together.map { it.targetUserId })
        return PsyncRecapDto(
            sessionId = session.id.toString(),
            status = session.status,
            // What the viewer actually got through, not the deck size: a session can end early
            // (a partner left, the deadline passed) with cards nobody reached. P-5: answers on cards that
            // were not dropped, frozen at completion.
            profilesReviewed = me?.finalReviewed ?: repository.countActionsForActor(session.id, viewerUserId),
            bothLikedCount = session.participants.firstNotNullOfOrNull { it.finalBothLiked } ?: repository.countBothLiked(session.id),
            // Every together row the session has, never the filtered list's size: it never shrinks (a match
            // that later leaves the list still counts), and it can grow after completion when the target
            // likes the couple back (P-3b writes a together row).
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
                        conversationId = psyncGroupConversationLookup?.findFor(viewerUserId, it.targetUserId)?.toString(),
                    )
                },
        )
    }

    /**
     * P-5 L8: the listed together-match targets [viewerUserId]'s recap no longer shows, read per viewer like
     * that viewer's own Matches: the target is globally gone, or the viewer's own relationship with them
     * ended (PsyncSessionRepository.recapGoneForViewer), or they hide from the viewer ("Hide from people you
     * know"). The other partner's blocks, hides, reports, unmatches and contacts are never read, so the
     * viewer's list never says what the other partner did.
     */
    private suspend fun goneForViewer(
        viewerUserId: UUID,
        targetUserIds: List<UUID>,
    ): Set<UUID> {
        val targets = targetUserIds.distinct()
        if (targets.isEmpty()) return emptySet()
        return repository.recapGoneForViewer(viewerUserId, targets) + hiddenFrom(viewerUserId)
    }
}
