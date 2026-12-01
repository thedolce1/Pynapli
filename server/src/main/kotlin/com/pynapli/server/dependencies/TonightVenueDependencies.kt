package com.pynapli.server.dependencies

import com.pynapli.server.location.DirectoryPlaceSearchProvider
import com.pynapli.server.location.JdbcTravelPlaceRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.tonight.venues.JdbcTonightVenueRepository
import com.pynapli.server.tonight.venues.TonightVenueCrowd
import com.pynapli.server.tonight.venues.TonightVenueDatasetLoader
import com.pynapli.server.tonight.venues.TonightVenueModerationService
import com.pynapli.server.tonight.venues.TonightVenueReportTokens
import com.pynapli.server.tonight.venues.TonightVenueService
import org.slf4j.LoggerFactory
import javax.sql.DataSource

internal class TonightVenueDependencies(
    val service: TonightVenueService,
    val moderationService: TonightVenueModerationService,
)

/**
 * Tonight venue directory wiring (T4a, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). Must run after the
 * travel place directory is loaded: venue city labels come from it. Loads the OSM dataset resource
 * when one is packaged (upsert, once per version); without one it skips.
 */
internal fun buildTonightVenueDependencies(
    dataSource: DataSource,
    rateLimitService: RateLimitService,
    // K3, the server's pseudonymous-token key (TonightVenueReportTokens).
    reportTokenSecret: String,
    // T4b: the anonymous per-venue crowd on the nearby list (venue check-in).
    crowd: TonightVenueCrowd? = null,
): TonightVenueDependencies {
    val repository = JdbcTonightVenueRepository(dataSource)
    // The OSM dataset is optional: a broken resource or a failed load must never block boot. The next
    // start retries (the version is recorded only when a load commits).
    try {
        TonightVenueDatasetLoader(repository).loadIfStale()
    } catch (error: Exception) {
        LoggerFactory
            .getLogger("TonightVenueDependencies")
            .error("Tonight venue dataset load failed; starting without it ({}).", error.javaClass.simpleName, error)
    }
    return TonightVenueDependencies(
        service =
            TonightVenueService(
                repository = repository,
                placeSearchProvider = DirectoryPlaceSearchProvider(JdbcTravelPlaceRepository(dataSource)),
                reportTokens = TonightVenueReportTokens(reportTokenSecret),
                rateLimitService = rateLimitService,
                crowd = crowd,
            ),
        moderationService = TonightVenueModerationService(repository),
    )
}
