package com.pynapli.server.tonight

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.distance.toPublicDistanceLabel
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.media.MediaImageSet
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceVisibility
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.TonightFeedItemDto
import com.pynapli.shared.network.dto.TonightFeedPersonDto
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Who a viewer may see on a Tonight surface, and how a surviving row becomes a [TonightFeedItemDto].
 * Shared by the Tonight feed and the venue roster (T4b, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"), so
 * the two can never drift: the same block (both ways), hide and "Hide from people you know"
 * exclusions, the same partner-mini rule, the same presence and thumbnail resolution.
 *
 * - A blocked, hidden or hiding-from-viewer OWNER drops the row.
 * - A blocked, hidden or hiding-from-viewer PARTNER only suppresses the partner mini on the feed; on the
 *   venue roster it drops the whole row.
 * - Location (distance, zone, bubble) is mapped only when the caller asks for it: the roster never
 *   carries any.
 * - SEC-7 (#16): a PARTNER's online dot goes through the Grid's presence gate ([partnerPresenceVisibility]):
 *   the partner's row is not SQL-gated like the owner's, so an incognito, profile-hidden, hidden-while-
 *   travelling or quarantined partner shows no dot, as on every other surface. No gate: no partner dot.
 */
internal class TonightRowVisibility(
    private val presenceService: PresenceService?,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver?,
    private val blockRepository: BlockRepository?,
    private val hiddenProfileRepository: HiddenProfileRepository?,
    private val contactBlockVisibility: ContactBlockVisibility?,
    private val partnerPresenceVisibility: PresenceVisibility? = null,
    private val mediaImages: MediaImageResolver? = null,
) {
    /**
     * One readiness lookup for every photo of [rows] (session photo, owner, partner). Each is a public
     * profile photo shown at most 44 dp (row, partner mini, map bubble): callers use [MediaImageSet.tile].
     */
    suspend fun imagesFor(rows: List<TonightFeedRow>): MediaImageSet =
        mediaImages.forAssetsOrOriginals(
            mediaAssetUrlResolver,
            rows.flatMap { listOf(it.photoMediaAssetId, it.ownerThumbnailMediaAssetId, it.partnerThumbnailMediaAssetId) },
        )

    /** The viewer's identity exclusions, resolved once per request. */
    suspend fun exclusionsFor(viewerUserId: UUID): TonightViewerExclusions {
        val hiddenFromViewer = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        val excludedIds =
            blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty() +
                hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty() +
                hiddenFromViewer
        return TonightViewerExclusions(excludedIds = excludedIds, hiddenFromViewerIds = hiddenFromViewer)
    }

    /**
     * The union of several viewers' exclusions: the venue roster uses every participant of the caller's
     * own session, so a couple reading "Here now" together never sees someone who blocked or hides from
     * EITHER of them (else one partner's phone would show the other who is there).
     */
    suspend fun exclusionsForAll(viewerUserIds: Collection<UUID>): TonightViewerExclusions {
        val each = viewerUserIds.distinct().map { exclusionsFor(it) }
        return TonightViewerExclusions(
            excludedIds = each.flatMapTo(mutableSetOf()) { it.excludedIds },
            hiddenFromViewerIds = each.flatMapTo(mutableSetOf()) { it.hiddenFromViewerIds },
        )
    }

    /**
     * Rows whose owner the viewer may see (the repository already applied every owner gate). With
     * [dropOnExcludedPartner] (the venue roster) a row also drops when its PARTNER is excluded: there
     * the row says "these two are at this club now", so the partner must be invisible as a whole, not
     * just lose the mini.
     */
    fun visible(
        rows: List<TonightFeedRow>,
        exclusions: TonightViewerExclusions,
        dropOnExcludedPartner: Boolean = false,
    ): List<TonightFeedRow> =
        rows.filterNot { row ->
            row.ownerUserId in exclusions.excludedIds ||
                (dropOnExcludedPartner && row.partnerUserId != null && row.partnerUserId in exclusions.excludedIds)
        }

    /**
     * Maps rows that already passed [visible] to DTOs. [placements] (session id to placement) is used
     * only when [withLocation]; without it every distance, zone and bubble key is null. [images] comes
     * from [imagesFor] over the same rows.
     */
    suspend fun toItems(
        rows: List<TonightFeedRow>,
        exclusions: TonightViewerExclusions,
        placements: Map<UUID, TonightPlacement?>,
        withLocation: Boolean,
        images: MediaImageSet,
    ): List<TonightFeedItemDto> {
        if (rows.isEmpty()) return emptyList()
        // Resolve online for every surfaced owner + (non-excluded) partner in one call.
        val presenceIds =
            buildSet {
                rows.forEach { row ->
                    add(row.ownerUserId)
                    row.partnerUserId?.takeIf { it !in exclusions.excludedIds }?.let { add(it) }
                }
            }
        val onlineIds = onlineUserIdsFor(presenceIds)
        val partnerOnlineIds = broadcastablePartners(rows.mapNotNullTo(mutableSetOf()) { it.partnerUserId } intersect onlineIds)

        return rows.map { row ->
            val partnerVisible = row.partnerUserId != null && row.partnerUserId !in exclusions.excludedIds
            val placement = if (withLocation) placements[row.sessionId] else null
            val showsDistance = withLocation && row.showsDistance()
            TonightFeedItemDto(
                sessionId = row.sessionId.toString(),
                mode = row.mode,
                intent = row.intent,
                hostMode = row.hostMode,
                note = row.note,
                photoUrl = images.tile(row.photoMediaAssetId)?.url,
                person =
                    TonightFeedPersonDto(
                        userId = row.ownerUserId.toString(),
                        displayName = row.ownerDisplayName,
                        thumbnailUrl = images.tile(row.ownerThumbnailMediaAssetId)?.url,
                        online = row.ownerUserId in onlineIds,
                        // T1: for a "Just my city" row this is the distance to the CITY point (the
                        // repository measures every row from where it is placed), named as an area.
                        distanceLabel = if (showsDistance) row.publicDistanceLabel() else null,
                        distanceMeters = if (showsDistance) row.ownerDistanceMeters.toPublicDistanceMeters() else null,
                        // L-11: the zone is location too; an owner who hides distance gets none.
                        // T1: a city-precision session's zone is the city point's, never its own.
                        zoneKey = placement?.zoneKey,
                    ),
                linkedPartner =
                    if (partnerVisible) {
                        val partnerPhoto = images.tile(row.partnerThumbnailMediaAssetId)
                        LinkedPartnerMiniDto(
                            userId = row.partnerUserId.toString(),
                            displayName = row.partnerDisplayName,
                            thumbnailUrl = partnerPhoto?.url,
                            thumbnailCacheKey = partnerPhoto?.cacheKey,
                            online = row.partnerUserId in partnerOnlineIds,
                            // Only inside the shown mini: an excluded partner takes these with it.
                            age = row.partnerAge,
                            gender = row.partnerGender,
                        )
                    } else {
                        null
                    },
                bubbleKey = placement?.bubbleKey,
                // T2: a session planned for later tonight; the client shows "Later · 22:00".
                startsAt = row.startsLaterAt?.toString(),
            )
        }
    }

    /**
     * Distance is shown only when the owner shows it AND, for a together session, the partner neither
     * hides distance nor browses incognito (and was resolved): the owner's distance would place the
     * co-located partner.
     */
    private fun TonightFeedRow.showsDistance(): Boolean = ownerShowDistance && !partnerHidesLocation

    private fun TonightFeedRow.publicDistanceLabel(): String {
        val label = ownerDistanceMeters.toPublicDistanceLabel()
        val city = cityPoint?.name?.takeIf { locationPrecision == TONIGHT_PRECISION_CITY }
        return if (city != null) "$city area · $label" else label
    }

    private suspend fun onlineUserIdsFor(userIds: Set<UUID>): Set<UUID> = runCatching { presenceService?.onlineUserIds(userIds).orEmpty() }.getOrDefault(emptySet())

    /** SEC-7 (#16): the online partners the Grid's presence gate lets show. Fails closed (no gate, an error: nobody). */
    private suspend fun broadcastablePartners(onlinePartners: Set<UUID>): Set<UUID> {
        if (onlinePartners.isEmpty()) return emptySet()
        val gate = partnerPresenceVisibility ?: return emptySet()
        return try {
            onlinePartners intersect gate.broadcastableAmong(onlinePartners)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptySet()
        }
    }
}

/** A viewer's identity exclusions for one Tonight request. */
internal data class TonightViewerExclusions(
    // Owners whose rows drop (blocked either way, hidden by the viewer, hiding from the viewer); as a
    // partner, only their mini is suppressed.
    val excludedIds: Set<UUID>,
    // "Hide from people you know": also passed to the repository's partner-kind gate.
    val hiddenFromViewerIds: Set<UUID>,
)
