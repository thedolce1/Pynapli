package com.pynapli.server.tonight

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.discovery.discoveryFiltersFrom
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.grid.GridViewerTrustRepository
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import java.time.Clock
import java.util.UUID

/**
 * Playing Tonight feed authority (PT-3, PLAYING_TONIGHT_SPEC). A near-viewer list of
 * LIVE sessions, one row per session anchored on the owner with the linked partner as
 * a mini (never a couple card). The repository runs the spatial discovery query; this
 * service enforces every public-exposure rule the Grid enforces (through
 * [TonightRowVisibility], which the venue roster shares):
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
    presenceService: PresenceService? = null,
    mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    blockRepository: BlockRepository? = null,
    hiddenProfileRepository: HiddenProfileRepository? = null,
    private val clock: Clock = Clock.systemUTC(),
    // The age gate the Grid applies to lifestyle filters, so Tonight is never a bypass.
    private val viewerTrustRepository: GridViewerTrustRepository? = null,
    // No longer read (every filter is free since founder decision 2); kept so the wiring is unchanged.
    subscriptionService: SubscriptionService? = null,
    // "Hide from people you know": someone hiding from the viewer drops like a blocked owner (and
    // their partner mini like a blocked partner). Aggregate counts elsewhere are untouched.
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // SEC-5 (#41): each load is a ranking query of up to 200 rows, so it has its own budget.
    private val rateLimitService: com.pynapli.server.safety.RateLimitService? = null,
    // SEC-7 (#16): the Grid's presence gate for a together partner's dot (core.presenceVisibility). Null: no partner dot.
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
    // Row, partner-mini and bubble photos: the Grid thumbnail when ready (TonightRowVisibility.imagesFor).
    mediaImages: MediaImageResolver? = null,
) {
    // Exclusions and DTO mapping, shared with the venue roster (T4b) so the two can't drift.
    private val rowVisibility =
        TonightRowVisibility(
            presenceService = presenceService,
            mediaAssetUrlResolver = mediaAssetUrlResolver,
            blockRepository = blockRepository,
            hiddenProfileRepository = hiddenProfileRepository,
            contactBlockVisibility = contactBlockVisibility,
            partnerPresenceVisibility = presenceVisibility,
            mediaImages = mediaImages,
        )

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
        if (rateLimitService?.check(viewerUserId, com.pynapli.server.safety.RateLimitedAction.TONIGHT_FEED_QUERY)?.allowed == false) {
            throw TonightSessionException("RATE_LIMITED")
        }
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
        // Per-viewer identity exclusions, applied after the repository (same split as GridService):
        // a blocked/hidden OWNER drops the row; a blocked/hidden PARTNER only suppresses the mini.
        val exclusions = rowVisibility.exclusionsFor(viewerUserId)

        suspend fun visibleRowsFor(
            applyMatch: Boolean,
            rowLimit: Int,
        ): List<TonightFeedRow> =
            rowVisibility.visible(
                repository.feedNear(
                    viewerUserId = viewerUserId,
                    radiusMeters = boundedRadius,
                    intent = normalizedIntent,
                    limit = rowLimit,
                    now = now,
                    filters = filters,
                    match =
                        TonightFeedMatch(
                            apply = applyMatch,
                            viewer = viewerMatch,
                            hiddenFromViewerIds = exclusions.hiddenFromViewerIds,
                        ),
                ),
                exclusions,
            )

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

        // T1: each row's map placement (zone centre, or city point for "Just my city"), from rows that
        // already passed every rule above; owners hiding distance get none and stay list-only.
        val placements = visibleRows.associate { row -> row.sessionId to TonightMapBubbles.placementFor(row) }
        // One photo lookup for the list and the bubbles.
        val images = rowVisibility.imagesFor(visibleRows)
        val items = rowVisibility.toItems(visibleRows, exclusions, placements, withLocation = true, images = images)

        val bubbles =
            TonightMapBubbles.bubblesFor(
                placed = visibleRows.mapNotNull { row -> placements[row.sessionId]?.let { row to it } },
                images = images,
            )

        return TonightFeedResponseDto(items = items, bubbles = bubbles, viewerPhotoVerified = viewerMatch.viewerPhotoVerified)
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

    private companion object {
        const val MIN_RADIUS_METERS = 1_000
        const val MAX_RADIUS_METERS = 100_000
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 200
        val VALID_INTENTS = setOf("solo", "together", "social", "event")
    }
}
