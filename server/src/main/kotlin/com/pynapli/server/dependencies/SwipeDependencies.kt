package com.pynapli.server.dependencies

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.db.PostgresJobLock
import com.pynapli.server.grid.JdbcGridViewerTrustRepository
import com.pynapli.server.location.TravelLocationRepository
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.psync.JdbcPsyncSessionRepository
import com.pynapli.server.psync.PsyncBroadcaster
import com.pynapli.server.psync.PsyncSessionExpiryWorker
import com.pynapli.server.psync.PsyncSessionService
import com.pynapli.server.psync.SwipeServicePsyncDeckGenerator
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.DisabledSwipeCandidatePoolCache
import com.pynapli.server.swipe.InMemorySwipeCandidatePoolCache
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.MatchSideEffectDrainWorker
import com.pynapli.server.swipe.MatchSideEffectDrainer
import com.pynapli.server.swipe.RedisSwipeCandidatePoolCache
import com.pynapli.server.swipe.RedisSwipePoolStore
import com.pynapli.server.swipe.SwipeCandidatePoolCache
import com.pynapli.server.swipe.SwipeDeckTokenCodec
import com.pynapli.server.swipe.SwipeService
import java.time.Duration
import javax.sql.DataSource

/**
 * Swipe subsystem wiring extracted from `ServerDependencies.fromEnvironment` to keep the DI root a
 * thin orchestrator. Builds the swipe service, the Psync session service (whose deck generator wraps
 * the swipe service), the match-celebration service and the match side-effect drain worker; all
 * are consumed only by the `ServerDependencies` constructor, so the shared upstream dependencies are threaded in as
 * parameters. Behavior matches the original inline construction.
 */
internal class SwipeDependencies(
    val swipeService: SwipeService,
    val psyncSessionService: PsyncSessionService,
    val psyncSessionExpiryWorker: PsyncSessionExpiryWorker,
    val matchCelebrationService: com.pynapli.server.swipe.MatchCelebrationService,
    val matchSideEffectDrainWorker: MatchSideEffectDrainWorker,
    val swipeDeckPruneWorker: com.pynapli.server.swipe.SwipeDeckPruneWorker,
)

internal fun buildSwipeDependencies(
    config: ServerConfig,
    dataSource: DataSource,
    mediaAssetUrlResolver: MediaAssetUrlResolver?,
    blockRepository: BlockRepository,
    hiddenProfileRepository: HiddenProfileRepository,
    notificationService: NotificationService,
    rateLimitService: RateLimitService,
    riskPolicyService: RiskPolicyService,
    subscriptionService: SubscriptionService,
    presenceService: PresenceService,
    travelLocationRepository: TravelLocationRepository,
    activityService: ActivityService,
    psyncBroadcaster: PsyncBroadcaster,
    productMetrics: com.pynapli.server.metrics.ProductMetrics,
    matchConversationOpener: com.pynapli.server.messaging.MatchConversationOpener? = null,
    contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    mediaImageResolver: com.pynapli.server.media.MediaImageResolver? = null,
    browseCenters: com.pynapli.server.location.BrowseCenterResolver? = null,
    destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // S2-5: shares the Swipe candidate pool across instances when present (fails open to the database).
    redisCache: RedisCache? = null,
    // S2-7: the Swipe surface's presence gate, so a dealt card's dot (Swipe and Psync) follows the live
    // stream's rule. Required, never null (S2-7 review): without it Swipe and Psync dots would fall back
    // to the plain Redis answer, showing members the Swipe deck could not show.
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility,
    // P-8 (F2): a Psync together match opens the couple's ONE group with the target, on every path that
    // delivers a MATCH side effect (Swipe, like-back, Psync resolution, the drainer). Null: two 1:1s.
    psyncGroupConversationOpener: com.pynapli.server.messaging.PsyncGroupConversationOpener? = null,
    // P-8: the match moment, the Swipe match response and the Psync recap name that group to its members.
    psyncGroupConversationLookup: com.pynapli.server.messaging.PsyncGroupConversationLookup? = null,
    // MC-VO: an unmatch that makes one of the pair leave a group re-runs the view-once spend, which leaves out
    // the members a sender hides from; that needs the keyed target tokens.
    contactBlockTokens: com.pynapli.server.contactblocks.ContactBlockTokens? = null,
): SwipeDependencies {
    // S2-5: the shared, viewer-free candidate pool. PYNAPLI_SWIPE_POOL_CACHE_TTL_MS (default 15 s, 0 = off)
    // and PYNAPLI_SWIPE_POOL_MAX_ROWS (default 20,000). Redis when present, else per instance.
    val poolTtl = Duration.ofMillis(config.swipePoolCacheTtlMillis)
    val candidatePoolCache: SwipeCandidatePoolCache =
        when {
            poolTtl.isZero || poolTtl.isNegative -> DisabledSwipeCandidatePoolCache
            redisCache != null -> RedisSwipeCandidatePoolCache(RedisSwipePoolStore(redisCache), poolTtl)
            else -> InMemorySwipeCandidatePoolCache(poolTtl, maxEntries = 64)
        }
    val swipeRepository =
        JdbcSwipeRepository(
            dataSource = dataSource,
            candidatePoolCache = candidatePoolCache,
            candidatePoolMaxRows = config.swipePoolMaxRows,
            contactBlockTokens = contactBlockTokens,
        )
    val matchSideEffectLiveness =
        com.pynapli.server.swipe
            .JdbcMatchSideEffectLiveness(dataSource)
    // S2-3: the daily deck order and the hidden-distance placement are keyed with a server-only secret.
    com.pynapli.server.swipe.SwipeRankingKey
        .configure(config.swipeDeckTokenSecret)
    val swipeService =
        SwipeService(
            repository = swipeRepository,
            mediaAssetUrlResolver = mediaAssetUrlResolver,
            blockRepository = blockRepository,
            notificationPublisher = notificationService,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            presenceService = presenceService,
            travelLocationRepository = travelLocationRepository,
            deckTokenCodec = SwipeDeckTokenCodec(config.swipeDeckTokenSecret),
            activityService = activityService,
            productMetrics = productMetrics,
            matchConversationOpener = matchConversationOpener,
            contactBlockVisibility = contactBlockVisibility,
            mediaImages = mediaImageResolver,
            viewerTrustRepository = JdbcGridViewerTrustRepository(dataSource),
            hiddenProfileRepository = hiddenProfileRepository,
            browseCenters = browseCenters,
            destinationReachPolicy = destinationReachPolicy,
            matchSideEffectLiveness = matchSideEffectLiveness,
            presenceVisibility = presenceVisibility,
            psyncGroupConversationOpener = psyncGroupConversationOpener,
            psyncGroupConversationLookup = psyncGroupConversationLookup,
        )
    val psyncSessionService =
        PsyncSessionService(
            repository = JdbcPsyncSessionRepository(dataSource),
            deckGenerator = SwipeServicePsyncDeckGenerator(swipeService),
            blockRepository = blockRepository,
            hiddenProfileRepository = hiddenProfileRepository,
            presenceService = presenceService,
            mediaAssetUrlResolver = mediaAssetUrlResolver,
            travelLocationRepository = travelLocationRepository,
            matchConversationOpener = matchConversationOpener,
            activityService = activityService,
            notificationPublisher = notificationService,
            broadcaster = psyncBroadcaster,
            rateLimitService = rateLimitService,
            riskPolicyService = riskPolicyService,
            subscriptionService = subscriptionService,
            contactBlockVisibility = contactBlockVisibility,
            viewerTrustRepository = JdbcGridViewerTrustRepository(dataSource),
            matchSideEffectLiveness = matchSideEffectLiveness,
            // Always wired (also with thumbnails switched off): the eligibility check needs no renditions.
            photoEligibility =
                com.pynapli.server.media
                    .JdbcMediaThumbnailRepository(dataSource),
            presenceVisibility = presenceVisibility,
            // P-4 M2: the couple's reach is solo Swipe's contact reach for the initiator's plan.
            destinationReachPolicy = destinationReachPolicy,
            psyncGroupConversationOpener = psyncGroupConversationOpener,
            psyncGroupConversationLookup = psyncGroupConversationLookup,
        )
    return SwipeDependencies(
        swipeService = swipeService,
        psyncSessionService = psyncSessionService,
        // P-6 M9: the only global Psync close-out. Requests close out only the caller's own sessions, so this
        // resolves sessions nobody comes back to (abandoned mid-deck, partner link ended), expires lapsed
        // invites and refunds undelivered Pineapple Likes for everyone else. Every 30-60 s (30 s plus up to
        // 30 s of jitter), one replica per tick.
        psyncSessionExpiryWorker =
            PsyncSessionExpiryWorker(
                psyncSessionService,
                intervalMillis = 30 * 1000L,
                jobLock = PostgresJobLock(dataSource),
                maxJitterMillis = 30 * 1000L,
            ),
        matchCelebrationService =
            com.pynapli.server.swipe.MatchCelebrationService(
                repository =
                    com.pynapli.server.swipe
                        .JdbcMatchCelebrationRepository(dataSource),
                mediaAssetUrlResolver = mediaAssetUrlResolver,
                contactBlockVisibility = contactBlockVisibility,
                psyncGroupConversationLookup = psyncGroupConversationLookup,
                mediaImages = mediaImageResolver,
            ),
        // Delivers match side effects (Activity rows, match conversation, match push) whose request
        // died between its commit and its fast-path delivery. One replica per tick.
        matchSideEffectDrainWorker =
            MatchSideEffectDrainWorker(
                drainer =
                    MatchSideEffectDrainer(
                        dataSource = dataSource,
                        delivery =
                            MatchSideEffectDelivery(
                                activityService,
                                notificationService,
                                matchConversationOpener,
                                matchSideEffectLiveness,
                                psyncGroupOpener = psyncGroupConversationOpener,
                            ),
                    ),
                intervalMillis = 30 * 1000L,
                jobLock = PostgresJobLock(dataSource),
            ),
        // Deck sessions past the card-token acceptance window (+2 days). Hourly, one replica per tick.
        swipeDeckPruneWorker =
            com.pynapli.server.swipe.SwipeDeckPruneWorker(
                pruner =
                    com.pynapli.server.swipe
                        .SwipeDeckPruner(dataSource),
                intervalMillis = 60 * 60 * 1000L,
                jobLock = PostgresJobLock(dataSource),
            ),
    )
}
