package com.pynapli.server.dependencies

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.HiddenProfileRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.tonight.JdbcTonightFeedRepository
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TonightRowVisibility
import com.pynapli.server.tonight.checkin.JdbcTonightCheckInRepository
import com.pynapli.server.tonight.checkin.TonightCheckInService
import javax.sql.DataSource

/**
 * Tonight venue check-in wiring (T4b, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). Built before the
 * venue directory (its crowd counts) and the session service (its hooks); the roster and crowd use the
 * feed's own repository and exclusions ([TonightRowVisibility]) so they can't drift from the feed.
 */
internal fun buildTonightCheckInService(
    dataSource: DataSource,
    rateLimitService: RateLimitService,
    notificationPublisher: NotificationPublisher,
    riskPolicyService: RiskPolicyService,
    presenceService: PresenceService,
    mediaAssetUrlResolver: MediaAssetUrlResolver?,
    blockRepository: BlockRepository,
    hiddenProfileRepository: HiddenProfileRepository,
    contactBlockVisibility: ContactBlockVisibility,
    // SEC-7 (#16): a together partner's dot on the roster passes the Grid's presence gate.
    presenceVisibility: com.pynapli.server.presence.PresenceVisibility,
    mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
): TonightCheckInService =
    TonightCheckInService(
        repository = JdbcTonightCheckInRepository(dataSource),
        sessionRepository = JdbcTonightSessionRepository(dataSource),
        feedRepository = JdbcTonightFeedRepository(dataSource),
        rowVisibility =
            TonightRowVisibility(
                presenceService = presenceService,
                mediaAssetUrlResolver = mediaAssetUrlResolver,
                blockRepository = blockRepository,
                hiddenProfileRepository = hiddenProfileRepository,
                contactBlockVisibility = contactBlockVisibility,
                partnerPresenceVisibility = presenceVisibility,
                mediaImages = mediaImages,
            ),
        rateLimitService = rateLimitService,
        notificationPublisher = notificationPublisher,
        riskPolicyService = riskPolicyService,
    )
