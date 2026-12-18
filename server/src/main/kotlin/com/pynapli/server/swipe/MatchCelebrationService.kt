package com.pynapli.server.swipe

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.shared.network.dto.MarkMatchesCelebratedRequestDto
import com.pynapli.shared.network.dto.MarkMatchesCelebratedResponseDto
import com.pynapli.shared.network.dto.MatchCelebrationDto
import com.pynapli.shared.network.dto.MatchCelebrationsResponseDto
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The once-per-person "It's a match" moment (SWIPE_IMPLEMENTATION_SPEC "Match moment"). The server
 * decides what is unseen, so the moment shows exactly once per person per match across devices;
 * clients mark it seen when they show it (or when the person turned match alerts off).
 */
class MatchCelebrationService(
    private val repository: MatchCelebrationRepository,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val clock: Clock = Clock.systemUTC(),
    // "Hide from people you know": a match with someone hiding from the viewer (a Psync together
    // match made by the hidden person's partner and themselves) is never celebrated for the viewer,
    // and the hidden half of a pair moment drops, leaving the visible partner's own moment.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // P-8: a together match's moment names the couple's group with the target (only to a member of it).
    private val psyncGroupConversationLookup: com.pynapli.server.messaging.PsyncGroupConversationLookup? = null,
    // Every photo here is a public profile photo shown at most 132 dp: the Grid thumbnail when ready.
    private val mediaImages: MediaImageResolver? = null,
) {
    suspend fun listUncelebrated(viewerUserId: UUID): MatchCelebrationsResponseDto {
        val since = clock.instant().minus(CELEBRATION_WINDOW)
        val rules = contactBlockVisibility?.rulesFor(viewerUserId)
        val records =
            repository
                .listUncelebrated(viewerUserId, since, MAX_UNCELEBRATED)
                .filterNot { rules?.hidesAct(it.otherUserId, it.createdAt) == true }
        val viewerPhotoId = repository.firstProfilePhoto(viewerUserId)
        // One readiness lookup for the whole response (pair photos are among the records).
        val images = mediaImages.forAssetsOrOriginals(mediaAssetUrlResolver, records.map { it.otherPhotoMediaAssetId } + viewerPhotoId)
        val viewerPhotoUrl = images.tile(viewerPhotoId)?.url
        if (records.isEmpty()) return MatchCelebrationsResponseDto(viewerPhotoUrl = viewerPhotoUrl)
        val byOther = records.associateBy { it.otherUserId }
        // A Psync together match is two canonical matches for the target (one per partner): one moment.
        val pairs: Map<UUID, UncelebratedMatchRecord?> =
            if (records.size < 2) {
                emptyMap()
            } else {
                buildMap<UUID, UncelebratedMatchRecord?> {
                    for (partners in repository.togetherSessionPartners(viewerUserId, since)) {
                        val (first, second) = partners.toList()
                        val a = byOther[first] ?: continue
                        val b = byOther[second] ?: continue
                        if (a.otherUserId in this || b.otherUserId in this) continue
                        val (lead, pair) = if (a.createdAt <= b.createdAt) a to b else b to a
                        put(lead.otherUserId, pair)
                        put(pair.otherUserId, null)
                    }
                }
            }
        val items =
            records.mapNotNull { record ->
                // The trailing half of a pair is folded into its lead's moment.
                if (pairs.containsKey(record.otherUserId) && pairs[record.otherUserId] == null) return@mapNotNull null
                val pair = pairs[record.otherUserId]
                MatchCelebrationDto(
                    matchId = record.matchId.toString(),
                    matchedUserId = record.otherUserId.toString(),
                    matchedDisplayName = record.otherDisplayName,
                    matchedPhotoUrl = images.tile(record.otherPhotoMediaAssetId)?.url,
                    viewerPhotoUrl = viewerPhotoUrl,
                    pairMatchId = pair?.matchId?.toString(),
                    pairUserId = pair?.otherUserId?.toString(),
                    pairDisplayName = pair?.otherDisplayName,
                    pairPhotoUrl = images.tile(pair?.otherPhotoMediaAssetId)?.url,
                    createdAt = record.createdAt.toString(),
                    conversationId = psyncGroupConversationLookup?.findFor(viewerUserId, record.otherUserId)?.toString(),
                )
            }
        return MatchCelebrationsResponseDto(items = items, viewerPhotoUrl = viewerPhotoUrl)
    }

    suspend fun markCelebrated(
        viewerUserId: UUID,
        request: MarkMatchesCelebratedRequestDto,
    ): MarkMatchesCelebratedResponseDto {
        val ids =
            request.matchIds
                .asSequence()
                .mapNotNull { raw -> runCatching { UUID.fromString(raw.trim()) }.getOrNull() }
                .distinct()
                .take(MAX_MARK_PER_REQUEST)
                .toList()
        return MarkMatchesCelebratedResponseDto(marked = repository.markCelebrated(viewerUserId, ids))
    }

    companion object {
        /** Older unseen matches are left alone: a moment weeks late is noise, not a celebration. */
        val CELEBRATION_WINDOW: Duration = Duration.ofDays(14)
        const val MAX_UNCELEBRATED = 10
        const val MAX_MARK_PER_REQUEST = 20
    }
}
