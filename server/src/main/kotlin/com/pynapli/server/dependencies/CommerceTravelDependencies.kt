package com.pynapli.server.dependencies

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.db.PostgresJobLock
import com.pynapli.server.grid.JdbcGridViewerTrustRepository
import com.pynapli.server.location.ConfiguredTravelRegionPolicy
import com.pynapli.server.location.JdbcTravelPlaceRepository
import com.pynapli.server.location.TravelLocationRepository
import com.pynapli.server.location.TravelLocationService
import com.pynapli.server.location.TravelPlaceDatasetLoader
import com.pynapli.server.location.TravelPlaceSearchService
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.PlayStoreAccountBinding
import com.pynapli.server.subscriptions.PlayStoreSubscriptionSyncWorker
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.subscriptions.selectPlayStorePurchaseVerifier
import java.time.Duration
import javax.sql.DataSource

internal class CommerceTravelDependencies(
    val subscriptionService: SubscriptionService,
    val travelLocationService: TravelLocationService,
    val travelPlaceSearchService: TravelPlaceSearchService,
    val playStoreSubscriptionSyncWorker: PlayStoreSubscriptionSyncWorker?,
    val travelTripService: com.pynapli.server.location.TravelTripService,
    // G3-C "Browse a city" (every plan): viewer-only destination tokens for the Grid and Swipe.
    val destinationBrowseService: com.pynapli.server.location.DestinationBrowseService,
    // G3-C: what stays Select while browsing (messaging, Sparks, album requests, likes there).
    val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy,
    // G3-F: the map picker's place search (PlaceSearchProvider; today the GeoNames directory).
    val destinationPlaceSearchService: com.pynapli.server.location.DestinationPlaceSearchService,
    // RT-2 (R2): ends Travel rows whose owner's plan no longer holds Travel (events + a sweep).
    val travelPlanEnforcement: com.pynapli.server.location.TravelPlanEnforcement,
)

internal fun buildCommerceTravelDependencies(
    config: ServerConfig,
    dataSource: DataSource,
    travelLocationRepository: TravelLocationRepository,
    rateLimitService: RateLimitService,
    productMetrics: com.pynapli.server.metrics.ProductMetrics,
    riskService: com.pynapli.server.safety.RiskService? = null,
    riskPolicyService: com.pynapli.server.safety.RiskPolicyService? = null,
    // G3-G: the home sparse radius counts exactly what the actor's own Grid shows them (GridService's
    // per-viewer exclusions), so it can never reflect someone who blocked or hid from them.
    blockRepository: com.pynapli.server.safety.BlockRepository? = null,
    hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
): CommerceTravelDependencies {
    val travelPlanEnforcement =
        com.pynapli.server.location
            .TravelPlanEnforcement(dataSource)
    val subscriptionService =
        SubscriptionService(
            repository = JdbcSubscriptionRepository(dataSource),
            playStorePackageName = config.playStorePackageName,
            playStorePurchaseVerifier = selectPlayStorePurchaseVerifier(config),
            playStoreSyncStaleAfter = Duration.ofHours(config.playStoreSubscriptionSyncStaleAfterHours),
            playStoreSyncRenewalLookahead = Duration.ofHours(config.playStoreSubscriptionSyncRenewalLookaheadHours),
            rateLimitService = rateLimitService,
            productMetrics = productMetrics,
            riskPolicyService = riskPolicyService,
            onPlanLost = { userIds -> travelPlanEnforcement.endUnheldFor(userIds) },
            playStoreAccountBinding =
                PlayStoreAccountBinding(
                    key = config.playStoreAccountIdKey,
                    requireIdentifier = config.playStoreRequireAccountId,
                ),
        )
    // Destination rules come from PYNAPLI_TRAVEL_REGION_POLICY (empty = none); a malformed value
    // fails startup instead of silently allowing a destination ops meant to restrict.
    val travelRegionPolicy = ConfiguredTravelRegionPolicy.parse(config.travelRegionPolicy)
    val travelPlaceRepository = JdbcTravelPlaceRepository(dataSource)
    val travelLocationService =
        TravelLocationService(
            repository = travelLocationRepository,
            subscriptionService = subscriptionService,
            regionPolicy = travelRegionPolicy,
            viewerTrustRepository = JdbcGridViewerTrustRepository(dataSource),
            placeRepository = travelPlaceRepository,
            riskPolicyService = riskPolicyService,
            riskSignals = riskService,
        )
    // One-time per dataset version (~77k rows, a few seconds); steady restarts skip it.
    TravelPlaceDatasetLoader(travelPlaceRepository).loadIfStale()
    val travelPlaceSearchService =
        TravelPlaceSearchService(
            repository = travelPlaceRepository,
            rateLimitService = rateLimitService,
            regionPolicy = travelRegionPolicy,
        )
    val playStoreSubscriptionSyncWorker =
        if (config.playStoreVerificationEnabled && config.playStoreSubscriptionSyncEnabled) {
            PlayStoreSubscriptionSyncWorker(
                service = subscriptionService,
                intervalMillis = config.playStoreSubscriptionSyncIntervalMillis,
                batchSize = config.playStoreSubscriptionSyncBatchSize,
                jobLock = PostgresJobLock(dataSource),
            )
        } else {
            null
        }

    val destinationBrowseService =
        com.pynapli.server.location.DestinationBrowseService(
            travelLocationService = travelLocationService,
            tokenCodec =
                com.pynapli.server.location
                    .BrowseTokenCodec(config.discoveryCursorSecret),
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
        )

    return CommerceTravelDependencies(
        subscriptionService = subscriptionService,
        travelPlanEnforcement = travelPlanEnforcement,
        destinationBrowseService = destinationBrowseService,
        destinationPlaceSearchService =
            com.pynapli.server.location.DestinationPlaceSearchService(
                provider =
                    com.pynapli.server.location
                        .DirectoryPlaceSearchProvider(travelPlaceRepository),
                rateLimitService = rateLimitService,
                regionPolicy = travelRegionPolicy,
                placeRepository = travelPlaceRepository,
            ),
        destinationReachPolicy =
            com.pynapli.server.location.DestinationReachPolicy(
                repository =
                    com.pynapli.server.location
                        .JdbcDestinationReachRepository(dataSource),
                subscriptionService = subscriptionService,
                rateLimitService = rateLimitService,
                // G3-G: a rural member reaches whoever their own widened home Grid shows them.
                homeSparseRadius =
                    com.pynapli.server.location.JdbcHomeSparseRadius(
                        dataSource = dataSource,
                        blockRepository = blockRepository,
                        hiddenProfileRepository = hiddenProfileRepository,
                        contactBlockVisibility = contactBlockVisibility,
                    ),
            ),
        travelLocationService = travelLocationService,
        travelPlaceSearchService = travelPlaceSearchService,
        playStoreSubscriptionSyncWorker = playStoreSubscriptionSyncWorker,
        travelTripService =
            com.pynapli.server.location
                .TravelTripService(dataSource, travelLocationService),
    )
}
