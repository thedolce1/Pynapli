package com.pynapli.server.tonight

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.discovery.discoveryFiltersFrom
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.distance.toPublicDistanceLabel
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.grid.GridViewerTrustRepository
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageSet
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.TonightFeedItemDto
import com.pynapli.shared.network.dto.TonightFeedPersonDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import java.time.Clock
import java.util.UUID

/**
 * Playing Tonight feed authority (PT-3, PLAYING_TONIGHT_SPEC). A near-viewer list of
 * LIVE sessions, one row per session anchored on the owner with the linked partner as
 * a mini (never a couple card). The repository runs the spatial discovery query; this
 * service enforces every public-exposure rule the Grid enforces:
 *  - drop a row whose OWNER is blocked or hidden by the viewer;
 *  - keep a row but null the partner mini when the PARTNER is blocked or hidden;
 *  - distance label/meters only when the owner opted into showing distance;
 *  - zone-only location (a 0.02-degree zone of the owner's effective location, omitted when
 *    the owner hides distance) — never precise coordinates;
 *  - online resolved from presence; thumbnails resolved to signed/public URLs.
 * Tonight T2 adds, in the repository's SQL (so bubbles stay grouped from the very same rows):
 * verified-only sessions only for photo-verified viewers, the mutual "looking for" match (unless
 * `showEveryone`), and sessions planned for later tonight as list-only "Later" rows.
 */
class TonightFeedService(
    private val repository: TonightFeedRepository,
    private val presenceService: PresenceService? = null,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val blockRepository: BlockRepository? = null,
    private val hiddenProfileRepository: HiddenProfileRepository? = null,
    private val clock: Clock = Clock.systemUTC(),
    // The age gate the Grid applies to lifestyle filters, so Tonight is never a bypass.
    private val viewerTrustRepository: GridViewerTrustRepository? = null,
    // No longer read (every filter is free since founder decision 2); kept so the wiring is unchanged.
    subscriptionService: SubscriptionService? = null,
    // "Hide from people you know": someone hiding from the viewer drops like a blocked owner (and
    // their partner mini like a blocked partner). Aggregate counts elsewhere are untouched.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
) {
    suspend fun feed(
        viewerUserId: UUID,
        radiusMeters: Int,
        intent: String?,
        limit: Int,
        orientations: List<String> = emptyList(),
        lifestyleTags: List<String> = emptyList(),
        boundaryItems: List<String> = emptyList(),
        // T2: false = "Matches you" (the default), true = "Everyone" (drops only the looking-for match).
        showEveryone: Boolean = false,
    ): TonightFeedResponseDto {
        val normalizedIntent = intent?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedIntent != null && normalizedIntent !in VALID_INTENTS) {
            throw TonightSessionException("INVALID_TONIGHT_INTENT")
        }
        // Round 4: the owner's own orientation, swap/room/experience and boundaries, matched by the
        // same predicates as Grid and Swipe (LifestyleFilterSql). One-directional; never logged.
        val filters =
            discoveryFiltersFrom(
                minimumAge = null,
                maximumAge = null,
                relationshipContexts = emptyList(),
                linkedOnly = null,
                orientations = orientations,
                lifestyleTags = lifestyleTags,
                boundaryItems = boundaryItems,
            ) { TonightSessionException("INVALID_TONIGHT_FILTER") }
        requireFilterAccess(viewerUserId, filters)

        // L-09: snapped to the same fixed radius steps as the Grid.
        val boundedRadius = CoarseLocation.snapRadiusMeters(radiusMeters.coerceIn(MIN_RADIUS_METERS, MAX_RADIUS_METERS))
        val boundedLimit = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)

        val now = clock.instant()
        // T2: who the viewer is (kinds from their own profile and partner link, never the client),
        // whether they are photo-verified, and what their own session is looking for.
        val viewerMatch = repository.viewerMatchContext(viewerUserId, now)
        val hiddenFromViewer = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()

        // Per-viewer identity exclusions, applied after the repository (same split as
        // GridService): a blocked/hidden OWNER drops the row; a blocked/hidden PARTNER
        // only suppresses the mini.
        val excludedIds =
            blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty() +
                hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty() +
                hiddenFromViewer

        suspend fun visibleRowsFor(
            applyMatch: Boolean,
            rowLimit: Int,
        ): List<TonightFeedRow> =
            repository
                .feedNear(
                    viewerUserId = viewerUserId,
                    radiusMeters = boundedRadius,
                    intent = normalizedIntent,
                    limit = rowLimit,
                    now = now,
                    filters = filters,
                    match = TonightFeedMatch(apply = applyMatch, viewer = viewerMatch, hiddenFromViewerIds = hiddenFromViewer),
                ).filterNot { it.ownerUserId in excludedIds }

        // T2: live rows first, then "Later" rows; each group keeps the feed's coarse order.
        val visibleRows = visibleRowsFor(applyMatch = !showEveryone, rowLimit = boundedLimit).sortedBy { it.startsLaterAt != null }
        if (visibleRows.isEmpty()) {
            // Honest empty state: say "Everyone" would show someone only when it really would.
            val everyoneWouldShowMore = !showEveryone && visibleRowsFor(applyMatch = false, rowLimit = MAX_LIMIT).isNotEmpty()
            return TonightFeedResponseDto(
                items = emptyList(),
                viewerPhotoVerified = viewerMatch.viewerPhotoVerified,
                everyoneWouldShowMore = everyoneWouldShowMore,
            )
        }

        // Resolve online for every surfaced owner + (non-excluded) partner in one call.
        val presenceIds =
            buildSet {
                visibleRows.forEach { row ->
                    add(row.ownerUserId)
                    row.partnerUserId?.takeIf { it !in excludedIds }?.let { add(it) }
                }
            }
        val onlineIds = onlineUserIdsFor(presenceIds)

        // T1: each row's map placement (zone centre, or city point for "Just my city"), from rows that
        // already passed every rule above; owners hiding distance get none and stay list-only.
        val placements = visibleRows.associate { row -> row.sessionId to TonightMapBubbles.placementFor(row) }

        val items =
            visibleRows.map { row ->
                val partnerVisible = row.partnerUserId != null && row.partnerUserId !in excludedIds
                val placement = placements[row.sessionId]
                TonightFeedItemDto(
                    sessionId = row.sessionId.toString(),
                    mode = row.mode,
                    intent = row.intent,
                    hostMode = row.hostMode,
                    note = row.note,
                    photoUrl = row.photoMediaAssetId?.let { mediaAssetUrlResolver?.publicContentUrl(it) },
                    person =
                        TonightFeedPersonDto(
                            userId = row.ownerUserId.toString(),
                            displayName = row.ownerDisplayName,
                            thumbnailUrl =
                                row.ownerThumbnailMediaAssetId?.let { mediaAssetUrlResolver?.publicContentUrl(it) },
                            online = row.ownerUserId in onlineIds,
                            // T1: for a "Just my city" row this is the distance to the CITY point (the
                            // repository measures every row from where it is placed), named as an area.
                            distanceLabel = if (row.showsDistance()) row.publicDistanceLabel() else null,
                            distanceMeters =
                                if (row.showsDistance()) row.ownerDistanceMeters.toPublicDistanceMeters() else null,
                            // L-11: the zone is location too; an owner who hides distance gets none.
                            // T1: a city-precision session's zone is the city point's, never its own.
                            zoneKey = placement?.zoneKey,
                        ),
                    linkedPartner =
                        if (partnerVisible) {
                            LinkedPartnerMiniDto(
                                userId = row.partnerUserId.toString(),
                                displayName = row.partnerDisplayName,
                                thumbnailUrl =
                                    row.partnerThumbnailMediaAssetId
                                        ?.let { mediaAssetUrlResolver?.publicContentUrl(it) },
                                online = row.partnerUserId in onlineIds,
                            )
                        } else {
                            null
                        },
                    bubbleKey = placement?.bubbleKey,
                    // T2: a session planned for later tonight; the client shows "Later · 22:00".
                    startsAt = row.startsLaterAt?.toString(),
                )
            }

        val bubbles =
            TonightMapBubbles.bubblesFor(
                placed = visibleRows.mapNotNull { row -> placements[row.sessionId]?.let { row to it } },
                images = MediaImageSet.originalsOnly(mediaAssetUrlResolver),
            )

        return TonightFeedResponseDto(items = items, bubbles = bubbles, viewerPhotoVerified = viewerMatch.viewerPhotoVerified)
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

    private suspend fun requireFilterAccess(
        viewerUserId: UUID,
        filters: DiscoveryFilters,
    ) {
        if (filters.lifestyleTags.isEmpty()) return
        val ageVerified = viewerTrustRepository?.isAgeVerified(viewerUserId) ?: true
        if (!ageVerified) throw TonightSessionException("AGE_VERIFICATION_REQUIRED")
        // Founder decision 2 (2026-11-26): no plan gate on filters; age verification is the only one.
    }

    private suspend fun onlineUserIdsFor(userIds: Set<UUID>): Set<UUID> = runCatching { presenceService?.onlineUserIds(userIds).orEmpty() }.getOrDefault(emptySet())

    private companion object {
        const val MIN_RADIUS_METERS = 1_000
        const val MAX_RADIUS_METERS = 100_000
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 200
        val VALID_INTENTS = setOf("solo", "together", "social", "event")
    }
}
