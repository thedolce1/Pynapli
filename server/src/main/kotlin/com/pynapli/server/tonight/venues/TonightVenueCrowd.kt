package com.pynapli.server.tonight.venues

import java.util.UUID

/**
 * T4b: the anonymous crowd the nearby list shows per venue ("3+", "10+", "25+"), computed by venue
 * check-in the same for every viewer (no viewer exclusions or match, so hiding or blocking someone can
 * never move it). Venues with fewer than 3, and every venue for a viewer who isn't photo-verified, are
 * simply absent from the map.
 */
interface TonightVenueCrowd {
    suspend fun crowdFor(
        viewerUserId: UUID,
        venueIds: List<UUID>,
    ): Map<UUID, String>
}
