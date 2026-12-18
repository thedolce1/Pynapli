package com.pynapli.server.dependencies

import com.pynapli.server.account.AccountDataExportWorker
import com.pynapli.server.account.AccountLifecycleService
import com.pynapli.server.activity.ActivityBroadcaster
import com.pynapli.server.activity.ActivityCursorCodec
import com.pynapli.server.activity.ActivityRetentionService
import com.pynapli.server.activity.ActivityRetentionWorker
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.activity.JdbcActivityRetentionRepository
import com.pynapli.server.admin.AdminDashboardService
import com.pynapli.server.admin.AdminMediaReviewService
import com.pynapli.server.admin.AdminMfaGuard
import com.pynapli.server.admin.AdminPartnerLinkReviewService
import com.pynapli.server.admin.AdminRequestAuditRecorder
import com.pynapli.server.admin.AdminSubscriptionSupportService
import com.pynapli.server.admin.AdminUserLookupService
import com.pynapli.server.admin.JdbcAdminDashboardRepository
import com.pynapli.server.admin.JdbcAdminMediaReviewRepository
import com.pynapli.server.admin.JdbcAdminPartnerLinkReviewRepository
import com.pynapli.server.admin.JdbcAdminRequestAuditRecorder
import com.pynapli.server.admin.JdbcAdminSubscriptionSupportRepository
import com.pynapli.server.admin.JdbcAdminUserLookupRepository
import com.pynapli.server.admin.RedisAdminMfaAttemptStore
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.PasswordRecoveryService
import com.pynapli.server.auth.SignedInDevicesService
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.config.startupSummary
import com.pynapli.server.config.validateForStartup
import com.pynapli.server.db.PostgresJobLock
import com.pynapli.server.grid.GridService
import com.pynapli.server.grid.SavedGridFilterService
import com.pynapli.server.location.LocationService
import com.pynapli.server.location.TravelLocationService
import com.pynapli.server.location.TravelPlaceSearchService
import com.pynapli.server.location.asResolver
import com.pynapli.server.media.JdbcMediaCleanupRepository
import com.pynapli.server.media.JdbcMediaRepository
import com.pynapli.server.media.LocalMediaUploadStorage
import com.pynapli.server.media.MediaCleanupService
import com.pynapli.server.media.MediaCleanupWorker
import com.pynapli.server.media.MediaService
import com.pynapli.server.messaging.MessageBroadcaster
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.metrics.ProductMetrics
import com.pynapli.server.moderation.AdminAppealService
import com.pynapli.server.moderation.AdminReportService
import com.pynapli.server.moderation.AdminRiskService
import com.pynapli.server.moderation.MessageModerationService
import com.pynapli.server.notifications.FirebaseAdminPushNotificationSender
import com.pynapli.server.notifications.LocalLoggingPushNotificationSender
import com.pynapli.server.notifications.NotificationDispatchWorker
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.notifications.PushNotificationSender
import com.pynapli.server.presence.PresenceBroadcaster
import com.pynapli.server.presence.PresenceOfflineScanner
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.profile.GenderLockFingerprints
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profile.ProfileService
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.profilelink.ProfileLinkService
import com.pynapli.server.profiling.RequestProfilerFactory
import com.pynapli.server.psync.PsyncSessionExpiryWorker
import com.pynapli.server.psync.PsyncSessionService
import com.pynapli.server.retention.DataRetentionService
import com.pynapli.server.retention.DataRetentionWorker
import com.pynapli.server.safety.AppealService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.BlockService
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.safety.HiddenProfileService
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.ReportService
import com.pynapli.server.subscriptions.PlayStoreSubscriptionSyncWorker
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.SavedSwipeFilterService
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.tonight.TonightFeedService
import com.pynapli.server.tonight.TonightSessionExpiryWorker
import com.pynapli.server.tonight.TonightSessionService
import com.pynapli.server.verification.AgeVerificationService
import com.pynapli.server.verification.JdbcAgeVerificationRepository
import com.pynapli.server.verification.JdbcPhotoVerificationRepository
import com.pynapli.server.verification.PhotoVerificationRetentionWorker
import com.pynapli.server.verification.PhotoVerificationService
import com.pynapli.server.verification.RedirectAgeVerificationProvider
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.slf4j.LoggerFactory

class ServerDependencies(
    val config: ServerConfig,
    val database: Database,
    private val redisCache: RedisCache,
    val authService: AuthService,
    val passwordRecoveryService: PasswordRecoveryService? = null,
    val signedInDevicesService: SignedInDevicesService? = null,
    val emailSignupService: com.pynapli.server.auth.EmailSignupService? = null,
    val devSignupMailbox: com.pynapli.server.auth.LocalFileSignupMailer? = null,
    val socialAuthService: com.pynapli.server.auth.social.SocialAuthService? = null,
    val profileService: ProfileService,
    val favoriteService: com.pynapli.server.favorites.FavoriteService? = null,
    val profileLinkService: ProfileLinkService,
    val adminUserLookupService: AdminUserLookupService,
    val adminPartnerLinkReviewService: AdminPartnerLinkReviewService,
    val adminSubscriptionSupportService: AdminSubscriptionSupportService,
    val adminDashboardService: AdminDashboardService,
    val adminMediaReviewService: AdminMediaReviewService,
    val adminRequestAuditRecorder: AdminRequestAuditRecorder?,
    // SEC-2: step-up TOTP replay protection and lockout, shared across replicas through Redis.
    val adminMfaGuard: AdminMfaGuard,
    val locationService: LocationService,
    val travelLocationService: TravelLocationService,
    val travelTripService: com.pynapli.server.location.TravelTripService? = null,
    val travelTripWorker: com.pynapli.server.location.TravelTripWorker? = null,
    val travelPlaceSearchService: TravelPlaceSearchService,
    val destinationBrowseService: com.pynapli.server.location.DestinationBrowseService? = null,
    val destinationPlaceSearchService: com.pynapli.server.location.DestinationPlaceSearchService? = null,
    val presenceService: PresenceService,
    val gridService: GridService,
    val messagingService: MessagingService,
    val mediaService: MediaService,
    val messageModerationService: MessageModerationService,
    val adminAppealService: AdminAppealService,
    val adminReportService: AdminReportService,
    val adminRiskService: AdminRiskService,
    val activityService: ActivityService,
    val activityRetentionWorker: ActivityRetentionWorker?,
    val dataRetentionWorker: DataRetentionWorker? = null,
    val rateLimitService: RateLimitService? = null,
    val mediaCleanupWorker: MediaCleanupWorker?,
    val mediaThumbnailWorker: com.pynapli.server.media.MediaThumbnailWorker? = null,
    val mediaThumbnailScheduler: com.pynapli.server.media.MediaThumbnailScheduler? = null,
    val mediaPrivateRenditionWorker: com.pynapli.server.media.MediaPrivateRenditionWorker? = null,
    val accountDataExportWorker: AccountDataExportWorker?,
    val notificationService: NotificationService,
    val notificationDispatchWorker: NotificationDispatchWorker?,
    val productMetrics: ProductMetrics,
    val blockService: BlockService,
    val hiddenProfileService: HiddenProfileService,
    val appealService: AppealService,
    val reportService: ReportService,
    val swipeService: SwipeService,
    val subscriptionService: SubscriptionService,
    val playStoreSubscriptionSyncWorker: PlayStoreSubscriptionSyncWorker?,
    val localMediaUploadStorage: LocalMediaUploadStorage?,
    // SEC-3: signs/verifies the local media routes (null with GCS storage).
    val localMediaUrlSigner: com.pynapli.server.media.LocalMediaUrlSigner? = null,
    val activityBroadcaster: ActivityBroadcaster,
    val psyncBroadcaster: com.pynapli.server.psync.PsyncBroadcaster,
    val messageBroadcaster: MessageBroadcaster,
    val presenceBroadcaster: PresenceBroadcaster,
    // Cards entering a viewer's presence window get their current state (GRID_IMPLEMENTATION_SPEC).
    val presenceSnapshotService: com.pynapli.server.presence.PresenceSnapshotService? = null,
    // S2-7 review: a Swipe presence watch follows live only cards dealt to the viewer (null: none live).
    val swipePresenceWatchScope: com.pynapli.server.presence.SwipePresenceWatchScope? = null,
    // SEC-5 (#36/#39): Grid presence follows only members within the viewer's reach or tied to them.
    val gridPresenceWatchScope: com.pynapli.server.presence.GridPresenceWatchScope? = null,
    val presenceOfflineScanner: PresenceOfflineScanner,
    val blockRepository: BlockRepository,
    val hiddenProfileRepository: HiddenProfileRepository,
    val savedGridFilterService: SavedGridFilterService,
    val savedSwipeFilterService: SavedSwipeFilterService,
    val matchCelebrationService: com.pynapli.server.swipe.MatchCelebrationService? = null,
    val tonightSessionService: TonightSessionService,
    val tonightFeedService: TonightFeedService,
    val tonightSessionExpiryWorker: TonightSessionExpiryWorker,
    val psyncSessionService: PsyncSessionService,
    val psyncSessionExpiryWorker: PsyncSessionExpiryWorker? = null,
    val matchSideEffectDrainWorker: com.pynapli.server.swipe.MatchSideEffectDrainWorker? = null,
    // Deletes Swipe deck sessions past the card-token acceptance window (S2-1).
    val swipeDeckPruneWorker: com.pynapli.server.swipe.SwipeDeckPruneWorker? = null,
    val ageVerificationService: AgeVerificationService,
    val photoVerificationService: PhotoVerificationService,
    val photoVerificationRetentionWorker: PhotoVerificationRetentionWorker? = null,
    val accountLifecycleService: AccountLifecycleService,
    // K3-dependent: required, so a dropped wiring fails the build.
    val metInPersonService: com.pynapli.server.metinperson.MetInPersonService,
    val adminMetInPersonService: com.pynapli.server.metinperson.AdminMetInPersonService,
    val metInPersonBadgeWorker: com.pynapli.server.metinperson.MetInPersonBadgeWorker,
    val requestProfilerFactory: RequestProfilerFactory = RequestProfilerFactory.disabled(),
    val contactBlockService: com.pynapli.server.contactblocks.ContactBlockService? = null,
    val contactBlockResolverWorker: com.pynapli.server.contactblocks.ContactBlockResolverWorker? = null,
    val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G3-B Boost report (owner-only counts of what a Boost brought in).
    val boostReportService: com.pynapli.server.boosts.BoostReportService? = null,
    // V134: others see a new cell only after ~5 minutes in it; promotes for members who stopped sending.
    val publicLocationPromotionWorker: com.pynapli.server.location.PublicLocationPromotionWorker? = null,
    // RT-2 (R2): ends Travel rows whose plan ran out by time (readers already ignore them).
    val travelPlanEnforcementWorker: com.pynapli.server.location.TravelPlanEnforcementWorker? = null,
    // Tonight T3 safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"), in-app only: member
    // routes and the due/overdue push worker.
    val safetyCheckInService: com.pynapli.server.safetycheckin.SafetyCheckInService? = null,
    val safetyCheckInWorker: com.pynapli.server.safetycheckin.SafetyCheckInWorker? = null,
    // Tonight T4a venue directory (PLAYING_TONIGHT_SPEC "Venue check-in (T4)"): member nearby/suggest/
    // report-closed and the admin review routes. No member data is exposed.
    val tonightVenueService: com.pynapli.server.tonight.venues.TonightVenueService? = null,
    val tonightVenueModerationService: com.pynapli.server.tonight.venues.TonightVenueModerationService? = null,
    // Tonight T4b venue check-in: check-in/out, partner approval, safety toggle and the "Here now" roster.
    val tonightCheckInService: com.pynapli.server.tonight.checkin.TonightCheckInService? = null,
    private val profileActivityScope: CoroutineScope,
    private val probes: List<DependencyProbe>,
) : AutoCloseable {
    suspend fun checkAll() = probes.map { it.check() }

    override fun close() {
        runCatching { presenceOfflineScanner.close() }
        runCatching { publicLocationPromotionWorker?.close() }
        runCatching { travelPlanEnforcementWorker?.close() }
        runCatching { playStoreSubscriptionSyncWorker?.close() }
        runCatching { activityRetentionWorker?.close() }
        runCatching { dataRetentionWorker?.close() }
        runCatching { mediaCleanupWorker?.close() }
        runCatching { mediaThumbnailWorker?.close() }
        runCatching { mediaThumbnailScheduler?.close() }
        runCatching { mediaPrivateRenditionWorker?.close() }
        runCatching { photoVerificationRetentionWorker?.close() }
        runCatching { metInPersonBadgeWorker.close() }
        runCatching { accountDataExportWorker?.close() }
        runCatching { tonightSessionExpiryWorker.close() }
        runCatching { safetyCheckInWorker?.close() }
        runCatching { psyncSessionExpiryWorker?.close() }
        runCatching { matchSideEffectDrainWorker?.close() }
        runCatching { swipeDeckPruneWorker?.close() }
        runCatching { travelTripWorker?.close() }
        runCatching { notificationDispatchWorker?.close() }
        runCatching { contactBlockResolverWorker?.close() }
        runCatching { profileActivityScope.cancel() }
        probes.asReversed().forEach { probe ->
            runCatching { probe.close() }
        }
        runCatching { redisCache.close() }
        runCatching { database.close() }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(ServerDependencies::class.java)

        fun fromEnvironment(config: ServerConfig = ServerConfig.fromEnvironment()): ServerDependencies {
            config.validateForStartup()
            val startupSummary = config.startupSummary()
            logger.info(
                "Pynapli API startup: environment={} port={} mediaProvider={} moderation={} pushProvider={} appCheck={} appCheckExemptPlatforms={} cloudSql={} redis={}",
                startupSummary.environment,
                startupSummary.port,
                startupSummary.mediaStorageProvider,
                startupSummary.mediaModeration,
                startupSummary.notificationPushProvider,
                startupSummary.appCheckEnforced,
                startupSummary.appCheckExemptPlatforms
                    .sorted()
                    .joinToString(",")
                    .ifEmpty { "none" },
                startupSummary.cloudSqlConfigured,
                startupSummary.redisConfigured,
            )
            val database = Database(config)
            val redisCache = RedisCache(RedisConnectionSettings.from(config))
            val requestProfilerFactory =
                RequestProfilerFactory(
                    enabled = config.apiProfilingEnabled,
                    headerRequired = config.apiProfilingHeaderRequired,
                    slowSpanThresholdMillis = config.apiProfilingSlowSpanThresholdMillis,
                    poolSnapshotProvider = database::poolSnapshot,
                )
            val postgres = PostgresDependencyProbe(database)
            val redis = RedisDependencyProbe(redisCache)
            val profileActivityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val core = buildCoreDependencies(config, database, redisCache, backgroundScope = profileActivityScope)
            val emailSignup =
                buildEmailSignupDependencies(
                    config = config,
                    database = database,
                    authService = core.authService,
                    rateLimitService = core.rateLimitService,
                    backgroundScope = profileActivityScope,
                    onAccountVerified = core.contactBlockSettling::atVerify,
                    genderLockFingerprints = GenderLockFingerprints(core.contactBlockTokens),
                )
            val media =
                buildMediaDependencies(
                    config = config,
                    blockRepository = core.blockRepository,
                    riskService = core.riskService,
                    rateLimitService = core.rateLimitService,
                    dataSource = database.dataSource,
                    contactBlockVisibility = core.contactBlockVisibility,
                )
            val commerceTravel =
                buildCommerceTravelDependencies(
                    config = config,
                    dataSource = database.dataSource,
                    travelLocationRepository = core.travelLocationRepository,
                    rateLimitService = core.rateLimitService,
                    productMetrics = core.productMetrics,
                    riskService = core.riskService,
                    riskPolicyService = core.riskPolicyService,
                    blockRepository = core.blockRepository,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    contactBlockVisibility = core.contactBlockVisibility,
                )
            // Tonight T4b venue check-in: before the venue directory (crowd counts) and the session
            // service (hooks), from the feed's own repository and exclusions.
            val tonightCheckIns =
                buildTonightCheckInService(
                    dataSource = database.dataSource,
                    rateLimitService = core.rateLimitService,
                    notificationPublisher = core.notificationService,
                    riskPolicyService = core.riskPolicyService,
                    presenceService = core.presenceService,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    contactBlockVisibility = core.contactBlockVisibility,
                    presenceVisibility = core.presenceVisibility,
                    mediaImages = media.mediaImageResolver,
                )
            // After the travel directory has loaded (commerceTravel): venue city labels come from it.
            val tonightVenues =
                buildTonightVenueDependencies(
                    dataSource = database.dataSource,
                    rateLimitService = core.rateLimitService,
                    reportTokenSecret = config.metInPersonTokenSecret,
                    crowd = tonightCheckIns,
                )
            // SEC-5 review: one presence follow scope (reach, a visible tie, a favorite) for the Grid socket and
            // every HTTP surface outside Browse-a-city that shows a dot (profile detail, Favorites, Activity).
            val presenceFollowScope =
                com.pynapli.server.presence
                    .JdbcGridPresenceWatchScope(database.dataSource)
            val activityService =
                ActivityService(
                    repository = JdbcActivityRepository(database.dataSource, contactBlockTokens = core.contactBlockTokens),
                    mediaService = media.mediaService,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    notificationPublisher = core.notificationService,
                    rateLimitService = core.rateLimitService,
                    riskPolicyService = core.riskPolicyService,
                    subscriptionService = commerceTravel.subscriptionService,
                    activityBroadcaster = core.activityBroadcaster,
                    cursorCodec = ActivityCursorCodec(config.activityCursorSecret),
                    contactBlockVisibility = core.contactBlockVisibility,
                    mediaImages = media.mediaImageResolver,
                    destinationReachPolicy = commerceTravel.destinationReachPolicy,
                    unmatchLookup =
                        com.pynapli.server.swipe
                            .JdbcUnmatchLookup(database.dataSource),
                    // AC-8 (A21): online dots on Activity go through the Grid's presence gate.
                    presenceService = core.presenceService,
                    presenceVisibility = core.presenceVisibility,
                    presenceFollowScope = presenceFollowScope,
                )
            val activityRetentionWorker =
                if (config.activityRetentionEnabled) {
                    ActivityRetentionWorker(
                        service =
                            ActivityRetentionService(
                                repository = JdbcActivityRetentionRepository(database.dataSource),
                            ),
                        intervalMillis = config.activityRetentionIntervalMillis,
                        jobLock = PostgresJobLock(database.dataSource),
                    )
                } else {
                    null
                }
            val dataRetentionWorker =
                if (config.dataRetentionEnabled) {
                    DataRetentionWorker(
                        service =
                            DataRetentionService(
                                dataSource = database.dataSource,
                                expiredMessageGrace = java.time.Duration.ofDays(config.expiredMessageGraceDays),
                                // MC-VO: the spent view-once sweep needs who a sender hides from.
                                contactBlockTokens = core.contactBlockTokens,
                            ),
                        intervalMillis = config.dataRetentionIntervalMillis,
                        jobLock = PostgresJobLock(database.dataSource),
                    )
                } else {
                    null
                }
            val mediaCleanupWorker =
                if (config.mediaCleanupEnabled) {
                    MediaCleanupWorker(
                        // SEC-3: the purge deletes each row's storage objects first (finding 50).
                        service = MediaCleanupService(JdbcMediaCleanupRepository(database.dataSource, media.mediaObjectDeleter)),
                        intervalMillis = config.mediaCleanupIntervalMillis,
                        jobLock = PostgresJobLock(database.dataSource),
                    )
                } else {
                    null
                }
            val favoriteService =
                com.pynapli.server.favorites.FavoriteService(
                    repository =
                        com.pynapli.server.favorites
                            .JdbcFavoriteRepository(database.dataSource),
                    cursorCodec =
                        com.pynapli.server.discovery
                            .DiscoveryCursorCodec(config.discoveryCursorSecret),
                    presenceService = core.presenceService,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    rateLimitService = core.rateLimitService,
                    contactBlockVisibility = core.contactBlockVisibility,
                    mediaImages = media.mediaImageResolver,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    presenceFollowScope = presenceFollowScope,
                    presenceVisibility = core.presenceVisibility,
                )
            val profileService =
                ProfileService(
                    lastActiveRepository =
                        com.pynapli.server.presence
                            .JdbcLastActiveRepository(database.dataSource),
                    favoriteService = favoriteService,
                    repository = JdbcProfileRepository(database.dataSource),
                    bioScanner = com.pynapli.server.profile.ContactAndSolicitationBioScanner,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    activityService = activityService,
                    blockRepository = core.blockRepository,
                    riskPolicyService = core.riskPolicyService,
                    presenceService = core.presenceService,
                    presenceVisibility = core.presenceVisibility,
                    rateLimitService = core.rateLimitService,
                    profileViewRecordScope = profileActivityScope,
                    profileViewRecordConcurrency = 4,
                    contactBlockVisibility = core.contactBlockVisibility,
                    mediaImages = media.mediaImageResolver,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    recentlyDealtLookup =
                        com.pynapli.server.swipe
                            .JdbcRecentlyDealtLookup(database.dataSource),
                    unmatchLookup =
                        com.pynapli.server.swipe
                            .JdbcUnmatchLookup(database.dataSource),
                    presenceEligibilityLoss =
                        com.pynapli.server.presence.PresenceEligibilityLossNotifier(
                            eligibility = core.presenceSurfaceEligibility,
                            presenceService = core.presenceService,
                            broadcaster = core.presenceBroadcaster,
                            scope = profileActivityScope,
                        ),
                    likeBackOffer =
                        com.pynapli.server.swipe.JdbcLikeBackOfferLookup(
                            dataSource = database.dataSource,
                            activityService = activityService,
                            subscriptionService = commerceTravel.subscriptionService,
                        ),
                    presenceFollowScope = presenceFollowScope,
                )
            val profileLinkService =
                ProfileLinkService(
                    repository = JdbcProfileLinkRepository(database.dataSource),
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    notificationPublisher = core.notificationService,
                    riskPolicyService = core.riskPolicyService,
                    contactBlockVisibility = core.contactBlockVisibility,
                    unmatchLookup =
                        com.pynapli.server.swipe
                            .JdbcUnmatchLookup(database.dataSource),
                    onUnlinked = { userIds -> commerceTravel.travelPlanEnforcement.endUnheldFor(userIds) },
                    // RT-3 (C2, C4): device overlap and partner hopping at activation.
                    linkRiskSignalPublisher = core.riskService,
                    destinationReachPolicy = commerceTravel.destinationReachPolicy,
                    rateLimitService = core.rateLimitService,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    mediaImages = media.mediaImageResolver,
                )
            val adminUserLookupService =
                AdminUserLookupService(
                    profileRepository = JdbcProfileRepository(database.dataSource),
                    repository = JdbcAdminUserLookupRepository(database.dataSource),
                    entitlementLookup = { userId -> commerceTravel.subscriptionService.getEntitlement(userId) },
                    partnerLinkLookup = { userId -> profileLinkService.getSummaryForAdmin(userId) },
                )
            val adminPartnerLinkReviewService =
                AdminPartnerLinkReviewService(
                    repository = JdbcAdminPartnerLinkReviewRepository(database.dataSource),
                )
            val adminSubscriptionSupportService =
                AdminSubscriptionSupportService(
                    repository = JdbcAdminSubscriptionSupportRepository(database.dataSource),
                    entitlementLookup = { userId -> commerceTravel.subscriptionService.getEntitlement(userId) },
                )
            val adminDashboardService =
                AdminDashboardService(
                    repository = JdbcAdminDashboardRepository(database.dataSource),
                )
            val adminMediaReviewService =
                AdminMediaReviewService(
                    repository = JdbcAdminMediaReviewRepository(database.dataSource),
                    mediaRepository = JdbcMediaRepository(database.dataSource),
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    notificationPublisher = core.notificationService,
                    profilePhotoApproved = media.thumbnailScheduler,
                )
            val adminRequestAuditRecorder =
                config.adminApiToken?.let { JdbcAdminRequestAuditRecorder(database.dataSource) }
            val adminMfaGuard = AdminMfaGuard(config, RedisAdminMfaAttemptStore(redisCache))
            val grid =
                buildGridDependencies(
                    config = config,
                    dataSource = database.dataSource,
                    redisCache = redisCache,
                    presenceService = core.presenceService,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    subscriptionService = commerceTravel.subscriptionService,
                    rateLimitService = core.rateLimitService,
                    contactBlockVisibility = core.contactBlockVisibility,
                    mediaImageResolver = media.mediaImageResolver,
                    browseCenters = commerceTravel.destinationBrowseService.asResolver(),
                    destinationReachPolicy = commerceTravel.destinationReachPolicy,
                )
            val tonight =
                buildTonightDependencies(
                    dataSource = database.dataSource,
                    subscriptionService = commerceTravel.subscriptionService,
                    notificationService = core.notificationService,
                    presenceService = core.presenceService,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    riskPolicyService = core.riskPolicyService,
                    contactBlockVisibility = core.contactBlockVisibility,
                    presenceVisibility = core.presenceVisibility,
                    // T4a: closure report tokens older than 90 days go on the same tick; T4b: so do
                    // check-ins that must end (the sweep first, so a failing purge never skips it).
                    extraMaintenance = {
                        try {
                            tonightCheckIns.sweep()
                        } finally {
                            tonightVenues.service.purgeStaleClosureReports()
                        }
                    },
                    checkInHooks = tonightCheckIns,
                    mediaImages = media.mediaImageResolver,
                    rateLimitService = core.rateLimitService,
                    activityService = activityService,
                )
            val safetyCheckIn =
                buildSafetyCheckInDependencies(
                    dataSource = database.dataSource,
                    notificationPublisher = core.notificationService,
                    rateLimitService = core.rateLimitService,
                )
            // Provider-hosted age verification is opt-in: built only when both the provider name and
            // its redirect base URL are configured. Otherwise the service keeps manual-review-only
            // behavior.
            val ageVerificationProvider =
                if (!config.ageVerificationProvider.isNullOrBlank() &&
                    !config.ageVerificationProviderRedirectBaseUrl.isNullOrBlank()
                ) {
                    RedirectAgeVerificationProvider(
                        providerName = config.ageVerificationProvider,
                        label = config.ageVerificationProviderLabel,
                        redirectBaseUrl = config.ageVerificationProviderRedirectBaseUrl,
                    )
                } else {
                    null
                }
            val ageVerificationService =
                AgeVerificationService(
                    repository = JdbcAgeVerificationRepository(database.dataSource),
                    provider = ageVerificationProvider,
                    rateLimitService = core.rateLimitService,
                    // Successful verification lowers account risk (TRUST_AND_SAFETY_SPEC).
                    verificationRiskSignals = core.riskService,
                )
            val photoVerificationService =
                PhotoVerificationService(
                    repository = JdbcPhotoVerificationRepository(database.dataSource),
                    selfieMedia = media.selfieMediaGateway,
                    faceDetector = media.selfieFaceDetector,
                    rateLimitService = core.rateLimitService,
                    notificationPublisher = core.notificationService,
                    // Approval lowers account risk once (TRUST_AND_SAFETY_SPEC).
                    verificationRiskSignals = core.riskService,
                )
            // Selfie retention runs with the media cleanup sweep (same switch and interval).
            val photoVerificationRetentionWorker =
                if (config.mediaCleanupEnabled) {
                    PhotoVerificationRetentionWorker(
                        service = photoVerificationService,
                        intervalMillis = config.mediaCleanupIntervalMillis,
                        jobLock = PostgresJobLock(database.dataSource),
                    )
                } else {
                    null
                }
            verifyMetInPersonKeyAtStartup(config, database.dataSource)
            val metInPerson = buildMetInPersonDependencies(config, database.dataSource, core.contactBlockVisibility)
            val messaging =
                buildMessagingDependencies(
                    dataSource = database.dataSource,
                    blockRepository = core.blockRepository,
                    notificationService = core.notificationService,
                    messageBroadcaster = core.messageBroadcaster,
                    rateLimitService = core.rateLimitService,
                    riskService = core.riskService,
                    riskPolicyService = core.riskPolicyService,
                    subscriptionService = commerceTravel.subscriptionService,
                    activityService = activityService,
                    messageMediaGateway = media.messageMediaGateway,
                    productMetrics = core.productMetrics,
                    travelLocationRepository = core.travelLocationRepository,
                    contactBlockTokens = core.contactBlockTokens,
                    contactBlockVisibility = core.contactBlockVisibility,
                    destinationReachPolicy = commerceTravel.destinationReachPolicy,
                    mediaImages = media.mediaImageResolver,
                )
            val swipe =
                buildSwipeDependencies(
                    config = config,
                    dataSource = database.dataSource,
                    mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                    blockRepository = core.blockRepository,
                    hiddenProfileRepository = core.hiddenProfileRepository,
                    notificationService = core.notificationService,
                    rateLimitService = core.rateLimitService,
                    riskPolicyService = core.riskPolicyService,
                    subscriptionService = commerceTravel.subscriptionService,
                    presenceService = core.presenceService,
                    travelLocationRepository = core.travelLocationRepository,
                    activityService = activityService,
                    psyncBroadcaster = core.psyncBroadcaster,
                    productMetrics = core.productMetrics,
                    matchConversationOpener = messaging.messagingService.matchConversationOpener,
                    psyncGroupConversationOpener = messaging.messagingService.psyncGroupConversationOpener,
                    psyncGroupConversationLookup = messaging.messagingService.psyncGroupConversationLookup,
                    contactBlockVisibility = core.contactBlockVisibility,
                    mediaImageResolver = media.mediaImageResolver,
                    browseCenters = commerceTravel.destinationBrowseService.asResolver(),
                    destinationReachPolicy = commerceTravel.destinationReachPolicy,
                    redisCache = redisCache,
                    presenceVisibility = core.presenceSwipeVisibility,
                    contactBlockTokens = core.contactBlockTokens,
                )
            return ServerDependencies(
                config = config,
                database = database,
                redisCache = redisCache,
                authService = core.authService,
                passwordRecoveryService = core.passwordRecoveryService,
                signedInDevicesService = core.signedInDevicesService,
                emailSignupService = emailSignup.service,
                devSignupMailbox = emailSignup.devMailbox,
                // Continue with Google / Apple: always built; with the flag off it serves no provider.
                socialAuthService =
                    buildSocialAuthService(
                        config = config,
                        database = database,
                        redisCache = redisCache,
                        authService = core.authService,
                        rateLimitService = core.rateLimitService,
                        backgroundScope = profileActivityScope,
                        tokenSeal = core.socialTokenSeal,
                        appleTokenClient = core.appleTokenClient,
                        appleGrantRevoker = core.appleGrantRevoker,
                        onAccountVerified = core.contactBlockSettling::atVerify,
                        onSignInWithAccountAddress = core.contactBlockSettling::atSignIn,
                        genderLockFingerprints = GenderLockFingerprints(core.contactBlockTokens),
                        securityNoticeMailer = core.passwordRecoveryService.mailer,
                    ),
                profileService = profileService,
                favoriteService = favoriteService,
                profileLinkService = profileLinkService,
                adminUserLookupService = adminUserLookupService,
                adminPartnerLinkReviewService = adminPartnerLinkReviewService,
                adminSubscriptionSupportService = adminSubscriptionSupportService,
                adminDashboardService = adminDashboardService,
                adminMediaReviewService = adminMediaReviewService,
                adminRequestAuditRecorder = adminRequestAuditRecorder,
                adminMfaGuard = adminMfaGuard,
                locationService = core.locationService,
                travelLocationService = commerceTravel.travelLocationService,
                travelTripService = commerceTravel.travelTripService,
                travelTripWorker =
                    com.pynapli.server.location
                        .TravelTripWorker(commerceTravel.travelTripService),
                travelPlaceSearchService = commerceTravel.travelPlaceSearchService,
                destinationBrowseService = commerceTravel.destinationBrowseService,
                destinationPlaceSearchService = commerceTravel.destinationPlaceSearchService,
                presenceService = core.presenceService,
                gridService = grid.gridService,
                messagingService = messaging.messagingService,
                mediaService = media.mediaService,
                messageModerationService = messaging.messageModerationService,
                adminAppealService = core.adminAppealService,
                adminReportService = messaging.adminReportService,
                adminRiskService = messaging.adminRiskService,
                activityService = activityService,
                activityRetentionWorker = activityRetentionWorker,
                dataRetentionWorker = dataRetentionWorker,
                rateLimitService = core.rateLimitService,
                mediaCleanupWorker = mediaCleanupWorker,
                mediaThumbnailWorker = media.thumbnailWorker,
                mediaThumbnailScheduler = media.thumbnailScheduler,
                mediaPrivateRenditionWorker = media.privateRenditionWorker,
                // SEC-7 (#15): incoming activity exported only as the Activity feed shows it.
                accountDataExportWorker =
                    core.accountDataExportWorkerFor(
                        com.pynapli.server.activity
                            .ActivityFeedExport(activityService),
                    ),
                notificationService = core.notificationService,
                notificationDispatchWorker = core.notificationDispatchWorker,
                productMetrics = core.productMetrics,
                // SEC-7 (#4): blocking a linked partner unlinks; the Travel follow-up is Unlink's.
                blockService =
                    BlockService(
                        repository = core.blockRepository,
                        onPartnerUnlinked = { userIds -> commerceTravel.travelPlanEnforcement.endUnheldFor(userIds) },
                        // MC-2 (M14): "Also block {partner}" uses the profile's own partner-visibility rule.
                        visibleLinkedPartner = profileService::visibleLinkedPartnerUserId,
                    ),
                // The unhide list shows small avatars (plan G2-4), so it needs the media resolvers.
                hiddenProfileService =
                    HiddenProfileService(
                        repository = core.hiddenProfileRepository,
                        mediaAssetUrlResolver = media.mediaAssetUrlResolver,
                        mediaImages = media.mediaImageResolver,
                        contactBlockVisibility = core.contactBlockVisibility,
                    ),
                appealService = core.appealService,
                reportService = core.reportService,
                swipeService = swipe.swipeService,
                subscriptionService = commerceTravel.subscriptionService,
                playStoreSubscriptionSyncWorker = commerceTravel.playStoreSubscriptionSyncWorker,
                localMediaUploadStorage = media.localMediaUploadStorage,
                localMediaUrlSigner = media.localMediaUrlSigner,
                activityBroadcaster = core.activityBroadcaster,
                psyncBroadcaster = core.psyncBroadcaster,
                messageBroadcaster = core.messageBroadcaster,
                presenceBroadcaster = core.presenceBroadcaster,
                presenceSnapshotService =
                    com.pynapli.server.presence.PresenceSnapshotService(
                        presenceService = core.presenceService,
                        visibility = core.presenceVisibility,
                        blockRepository = core.blockRepository,
                        contactBlockVisibility = core.contactBlockVisibility,
                        swipeVisibility = core.presenceSwipeVisibility,
                    ),
                swipePresenceWatchScope =
                    com.pynapli.server.swipe
                        .JdbcRecentlyDealtLookup(database.dataSource)
                        .let { dealt ->
                            // P-4 L4: and the ids on the viewer's live Psync deck (Psync writes no solo
                            // swipe_deck_cards since P-1), under the deck read's own per-viewer bound.
                            val psyncDeck =
                                com.pynapli.server.psync
                                    .PsyncPresenceWatchLookup(database.dataSource, core.contactBlockVisibility)
                            com.pynapli.server.presence.SwipePresenceWatchScope { viewerId, userIds ->
                                val solo = dealt.recentlyDealtAmong(viewerId, userIds)
                                val rest = userIds - solo
                                if (rest.isEmpty()) solo else solo + psyncDeck.liveDeckAmong(viewerId, rest)
                            }
                        },
                gridPresenceWatchScope = presenceFollowScope,
                presenceOfflineScanner = core.presenceOfflineScanner,
                blockRepository = core.blockRepository,
                hiddenProfileRepository = core.hiddenProfileRepository,
                savedGridFilterService = grid.savedGridFilterService,
                savedSwipeFilterService = grid.savedSwipeFilterService,
                matchCelebrationService = swipe.matchCelebrationService,
                tonightSessionService = tonight.tonightSessionService,
                tonightFeedService = tonight.tonightFeedService,
                tonightSessionExpiryWorker = tonight.tonightSessionExpiryWorker,
                psyncSessionService = swipe.psyncSessionService,
                psyncSessionExpiryWorker = swipe.psyncSessionExpiryWorker,
                matchSideEffectDrainWorker = swipe.matchSideEffectDrainWorker,
                swipeDeckPruneWorker = swipe.swipeDeckPruneWorker,
                publicLocationPromotionWorker =
                    com.pynapli.server.location
                        .PublicLocationPromotionWorker(database.dataSource),
                travelPlanEnforcementWorker =
                    com.pynapli.server.location
                        .TravelPlanEnforcementWorker(commerceTravel.travelPlanEnforcement),
                ageVerificationService = ageVerificationService,
                photoVerificationService = photoVerificationService,
                photoVerificationRetentionWorker = photoVerificationRetentionWorker,
                accountLifecycleService = core.accountLifecycleService,
                metInPersonService = metInPerson.service,
                adminMetInPersonService = metInPerson.adminService,
                metInPersonBadgeWorker = metInPerson.badgeWorker,
                requestProfilerFactory = requestProfilerFactory,
                contactBlockService = core.contactBlockService,
                contactBlockResolverWorker = core.contactBlockResolverWorker,
                contactBlockVisibility = core.contactBlockVisibility,
                boostReportService =
                    com.pynapli.server.boosts.BoostReportService(
                        repository =
                            com.pynapli.server.boosts.JdbcBoostReportRepository(
                                dataSource = database.dataSource,
                                contactBlockTokens = core.contactBlockTokens,
                            ),
                    ),
                safetyCheckInService = safetyCheckIn.service,
                safetyCheckInWorker = safetyCheckIn.worker,
                tonightVenueService = tonightVenues.service,
                tonightVenueModerationService = tonightVenues.moderationService,
                tonightCheckInService = tonightCheckIns,
                profileActivityScope = profileActivityScope,
                probes = listOf(postgres, redis),
            )
        }

        private fun createPushNotificationSender(config: ServerConfig): PushNotificationSender =
            when (config.notificationPushProvider.lowercase()) {
                "local" -> LocalLoggingPushNotificationSender()
                "firebase", "fcm" -> FirebaseAdminPushNotificationSender.fromConfig(config)
                else -> throw IllegalArgumentException(
                    "Unsupported notification push provider: ${config.notificationPushProvider}",
                )
            }
    }
}

fun Application.closeDependenciesOnStop(dependencies: ServerDependencies) {
    monitor.subscribe(ApplicationStopped) {
        dependencies.close()
    }
}
