package com.pynapli.server.safety

import java.util.UUID

interface ReportRiskSignalPublisher {
    suspend fun recordReportCreated(
        reportId: UUID,
        reporterUserId: UUID,
        reportedUserId: UUID,
        targetType: String,
        category: String,
    )
}

interface RateLimitRiskSignalPublisher {
    suspend fun recordRateLimitHit(
        userId: UUID,
        action: String,
        count: Long,
        limit: Long,
        windowSeconds: Long,
    )
}

interface MessageReviewRiskSignalPublisher {
    suspend fun recordMessageHeld(
        userId: UUID,
        messageId: UUID,
        reason: String,
    )
}

interface MediaModerationRiskSignalPublisher {
    suspend fun recordSevereMediaModerationFlag(
        reportId: UUID,
        userId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        reason: String,
        category: String,
    )
}

interface LocationRiskSignalPublisher {
    /** A device-fix location update implies physically impossible travel. */
    suspend fun recordImpossibleTravel(
        userId: UUID,
        distanceKm: Double,
        elapsedSeconds: Long,
        speedKmh: Double,
    )

    /** Hit the daily cap on Travel mode destination switches (TRUST_AND_SAFETY_SPEC). */
    suspend fun recordRepeatedTravelSwitching(
        userId: UUID,
        switchesInDay: Int,
    ) = Unit
}

interface VerificationRiskSignalPublisher {
    /** Successful age verification lowers risk (TRUST_AND_SAFETY_SPEC). */
    suspend fun recordAgeVerificationPassed(userId: UUID)

    /**
     * An approved selfie photo verification lowers risk (TRUST_AND_SAFETY_SPEC "Photo verification
     * reduces score"), once per account however many times it is approved.
     */
    suspend fun recordPhotoVerificationPassed(userId: UUID) = Unit
}

interface DeviceRiskSignalPublisher {
    /**
     * A single device hash has created an unusual number of distinct accounts within the
     * detection window (account-farm signal, TRUST_AND_SAFETY_SPEC). Coarse facts only — the
     * device hash itself is never persisted into the risk event metadata.
     */
    suspend fun recordDeviceAccountFarm(
        userId: UUID,
        distinctAccountCount: Int,
        windowHours: Long,
    )
}

/**
 * RT-3 (red team C2, C4): partner-link integrity signals. Signal-only, raised after a link activates;
 * never blocks a link (couples often share a device). Coarse facts only: never a device value.
 */
interface LinkRiskSignalPublisher {
    /** The two accounts shared a device (signup device hash or session device id) when they linked. */
    suspend fun recordLinkDeviceOverlap(
        userId: UUID,
        linkedUserId: UUID,
    )

    /** The account activated links with [distinctPartners] distinct partners within [windowDays]. */
    suspend fun recordPartnerHopping(
        userId: UUID,
        distinctPartners: Int,
        windowDays: Long,
    )
}

class RiskService(
    private val repository: RiskRepository,
    private val travelEnforcement: TravelRiskEnforcement? = null,
    private val reportScoringPolicy: ReportScoringPolicy = ReportScoringPolicy(),
) : ReportRiskSignalPublisher,
    RateLimitRiskSignalPublisher,
    MessageReviewRiskSignalPublisher,
    MediaModerationRiskSignalPublisher,
    LocationRiskSignalPublisher,
    VerificationRiskSignalPublisher,
    DeviceRiskSignalPublisher,
    LinkRiskSignalPublisher {
    override suspend fun recordLinkDeviceOverlap(
        userId: UUID,
        linkedUserId: UUID,
    ) {
        // RT-3 review: at most once per account pair, ever. A couple that relinks on the same shared
        // phone is one fact, not a new signal every time (partner_link points never decay).
        val result =
            repository.recordEventUnlessRecorded(
                userId = userId,
                actorUserId = null,
                source = SOURCE_PARTNER_LINK,
                reason = REASON_LINK_DEVICE_OVERLAP,
                delta = LINK_DEVICE_OVERLAP_DELTA,
                // The pair, for the moderator's link review; never the device value.
                metadataJson = mapOf(LINKED_USER_ID_KEY to linkedUserId.toString()).toJsonObjectString(),
                metadataKey = LINKED_USER_ID_KEY,
                metadataValue = linkedUserId.toString(),
            ) ?: return
        travelEnforcement?.onTierChanged(userId, result.state.tier)
    }

    override suspend fun recordPartnerHopping(
        userId: UUID,
        distinctPartners: Int,
        windowDays: Long,
    ) {
        // RT-3 review: at most once per account per window (90 days), however many links follow.
        val result =
            repository.recordEventUnlessRecorded(
                userId = userId,
                actorUserId = null,
                source = SOURCE_PARTNER_LINK,
                reason = REASON_PARTNER_HOPPING,
                delta = PARTNER_HOPPING_DELTA,
                metadataJson =
                    mapOf(
                        "distinctPartners" to distinctPartners.toString(),
                        "windowDays" to windowDays.toString(),
                    ).toJsonObjectString(),
                within = java.time.Duration.ofDays(windowDays),
            ) ?: return
        travelEnforcement?.onTierChanged(userId, result.state.tier)
    }

    override suspend fun recordReportCreated(
        reportId: UUID,
        reporterUserId: UUID,
        reportedUserId: UUID,
        targetType: String,
        category: String,
    ) {
        // Reports are weighed by ReportScoringPolicy: once per reporter per reason, and never past
        // quarantine (one reporter) or terminate (any number) without a moderator.
        val result =
            repository.recordReportEvent(
                userId = reportedUserId,
                reporterUserId = reporterUserId,
                reason = "report.$category",
                requestedDelta = reportDelta(category),
                metadataJson =
                    mapOf(
                        "reportId" to reportId.toString(),
                        "targetType" to targetType,
                        "category" to category,
                    ).toJsonObjectString(),
                policy = reportScoringPolicy,
            )
        travelEnforcement?.onTierChanged(reportedUserId, result.state.tier)
    }

    suspend fun getState(userId: UUID): AccountRiskStateRecord? = repository.getState(userId)

    /** Every risk event goes through here, so tier consequences apply whatever raised the score. */
    private suspend fun recordEvent(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String = "{}",
    ): RiskMutationRecord {
        val result = repository.recordEvent(userId, actorUserId, source, reason, delta, metadataJson)
        travelEnforcement?.onTierChanged(userId, result.state.tier)
        return result
    }

    override suspend fun recordRateLimitHit(
        userId: UUID,
        action: String,
        count: Long,
        limit: Long,
        windowSeconds: Long,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_RATE_LIMIT,
            reason = "rate_limit.$action",
            delta = rateLimitDelta(action),
            metadataJson =
                mapOf(
                    "action" to action,
                    "count" to count.toString(),
                    "limit" to limit.toString(),
                    "windowSeconds" to windowSeconds.toString(),
                ).toJsonObjectString(),
        )
    }

    override suspend fun recordMessageHeld(
        userId: UUID,
        messageId: UUID,
        reason: String,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_MESSAGE_REVIEW,
            reason = "message_review.$reason",
            delta = messageReviewDelta(reason),
            metadataJson =
                mapOf(
                    "messageId" to messageId.toString(),
                    "reason" to reason,
                ).toJsonObjectString(),
        )
    }

    override suspend fun recordSevereMediaModerationFlag(
        reportId: UUID,
        userId: UUID,
        mediaAssetId: UUID,
        albumKind: String,
        reason: String,
        category: String,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_MEDIA_MODERATION,
            reason = "media_moderation.$reason",
            delta = 70,
            metadataJson =
                mapOf(
                    "reportId" to reportId.toString(),
                    "mediaAssetId" to mediaAssetId.toString(),
                    "albumKind" to albumKind,
                    "category" to category,
                ).toJsonObjectString(),
        )
    }

    override suspend fun recordImpossibleTravel(
        userId: UUID,
        distanceKm: Double,
        elapsedSeconds: Long,
        speedKmh: Double,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_LOCATION,
            reason = "location.impossible_travel",
            delta = IMPOSSIBLE_TRAVEL_DELTA,
            metadataJson =
                mapOf(
                    // Coarse signal facts only — never exact coordinates
                    // (sensitive-data logging rule).
                    "distanceKm" to "%.0f".format(distanceKm),
                    "elapsedSeconds" to elapsedSeconds.toString(),
                    "speedKmh" to "%.0f".format(speedKmh),
                ).toJsonObjectString(),
        )
    }

    override suspend fun recordRepeatedTravelSwitching(
        userId: UUID,
        switchesInDay: Int,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_LOCATION,
            reason = "location.repeated_travel_switching",
            delta = REPEATED_TRAVEL_SWITCHING_DELTA,
            // Count only, never destinations (sensitive-data logging rule).
            metadataJson = mapOf("switchesInDay" to switchesInDay.toString()).toJsonObjectString(),
        )
    }

    override suspend fun recordAgeVerificationPassed(userId: UUID) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_VERIFICATION,
            reason = "verification.age_verified",
            delta = AGE_VERIFIED_DELTA,
        )
    }

    override suspend fun recordPhotoVerificationPassed(userId: UUID) {
        // Same event shape as age verification, but recorded at most once per account: a revoke
        // followed by a new approval must not subtract again.
        val result =
            repository.recordEventOnce(
                userId = userId,
                actorUserId = null,
                source = SOURCE_VERIFICATION,
                reason = REASON_PHOTO_VERIFIED,
                delta = PHOTO_VERIFIED_DELTA,
            ) ?: return
        travelEnforcement?.onTierChanged(userId, result.state.tier)
    }

    override suspend fun recordDeviceAccountFarm(
        userId: UUID,
        distinctAccountCount: Int,
        windowHours: Long,
    ) {
        recordEvent(
            userId = userId,
            actorUserId = null,
            source = SOURCE_DEVICE,
            reason = "device.account_farm",
            delta = DEVICE_ACCOUNT_FARM_DELTA,
            metadataJson =
                mapOf(
                    // Coarse facts only — never the device hash itself.
                    "accountCount" to distinctAccountCount.toString(),
                    "windowHours" to windowHours.toString(),
                ).toJsonObjectString(),
        )
    }

    companion object {
        const val SOURCE_REPORT = "report"
        const val SOURCE_RATE_LIMIT = "rate_limit"
        const val SOURCE_MESSAGE_REVIEW = "message_review"
        const val SOURCE_MEDIA_MODERATION = "media_moderation"
        const val SOURCE_LOCATION = "location"
        const val SOURCE_VERIFICATION = "verification"
        const val SOURCE_DEVICE = "device"
        const val SOURCE_PARTNER_LINK = "partner_link"

        // RT-3 (C2): couples often share a phone, so this is a small nudge that only compounds with other
        // signals; on its own it never reaches watch (30), let alone friction (50).
        const val REASON_LINK_DEVICE_OVERLAP = "partner_link.link_device_overlap"
        private const val LINKED_USER_ID_KEY = "linkedUserId"
        const val LINK_DEVICE_OVERLAP_DELTA = 5

        // RT-3 (C4): three or more distinct partners in 90 days. Stronger, still below watch on its own.
        const val REASON_PARTNER_HOPPING = "partner_link.partner_hopping"
        const val PARTNER_HOPPING_DELTA = 15

        const val IMPOSSIBLE_TRAVEL_DELTA = 25
        const val REPEATED_TRAVEL_SWITCHING_DELTA = 10

        // Account-farm signal: meaningful but not auto-quarantine on its own; it compounds with
        // other signals toward review/quarantine.
        const val DEVICE_ACCOUNT_FARM_DELTA = 30

        // Verification lowers risk (TRUST_AND_SAFETY_SPEC): the score floor stays
        // at 0 in the repository, so this can never go negative overall.
        const val AGE_VERIFIED_DELTA = -20

        // The spec gives no amount for photo verification; it matches age verification.
        const val PHOTO_VERIFIED_DELTA = -20
        const val REASON_PHOTO_VERIFIED = "verification.photo_verified"

        fun reportDelta(category: String): Int =
            when (category) {
                "underage_user" -> 35
                "non_consensual_content" -> 30
                "private_info_doxxing" -> 25
                "harassment_or_threats" -> 20
                "impersonation" -> 18
                "spam_or_fake_profile" -> 15
                "solicitation" -> 15
                "explicit_public_content" -> 12
                else -> 8
            }

        fun rateLimitDelta(action: String): Int =
            when (action) {
                RateLimitedAction.FIRST_MESSAGE -> 6
                RateLimitedAction.ALBUM_REQUEST -> 5
                RateLimitedAction.FLIRT -> 4
                RateLimitedAction.SWIPE_ACTION -> 3
                RateLimitedAction.PROFILE_VIEW -> 3
                RateLimitedAction.REPORT -> 2
                else -> 2
            }

        fun messageReviewDelta(reason: String): Int =
            when (reason) {
                "link_first_message" -> 8
                "duplicate_first_message" -> 6
                else -> 4
            }
    }
}

private fun Map<String, String>.toJsonObjectString(): String =
    entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
        "\"${key.jsonEscaped()}\":\"${value.jsonEscaped()}\""
    }

private fun String.jsonEscaped(): String =
    buildString(length) {
        this@jsonEscaped.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(char)
            }
        }
    }
