package com.pynapli.server.tonight

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.TonightSessionDto
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal class TonightProposalCoordinator(
    private val repository: TonightSessionRepository,
    private val subscriptionService: SubscriptionService?,
    private val notificationPublisher: NotificationPublisher?,
    private val riskPolicyService: RiskPolicyService?,
    private val clock: Clock,
    // AC-6 (plan AC-9, founder Q2): the partner's Requests row for a together proposal.
    private val activityService: ActivityService? = null,
) {
    private val logger = LoggerFactory.getLogger(TonightProposalCoordinator::class.java)

    suspend fun propose(
        userId: UUID,
        request: ProposeTonightSessionRequestDto,
    ): TonightSessionDto {
        // Starting a session is an outbound social signal: restricted tiers cannot
        // (TRUST_AND_SAFETY_SPEC). Declining/ending stays unrestricted.
        if (isSocialActionRestricted(userId)) throw TonightSessionException("RISK_RESTRICTED")

        val now = clock.instant()
        val proposal = request.toValidatedProposal(userId, now)
        // Fast path: reject the common case before building anything. The insert re-runs both
        // checks under a lock, which is what actually holds against concurrent proposals.
        if (repository.hasActiveOrProposedSession(userId, now)) {
            throw TonightSessionException("TONIGHT_ALREADY_ACTIVE")
        }

        val weeklyCap = weeklyCapFor(userId, now)
        if (weeklyCap != null && repository.countSessionsCreatedSince(userId, weeklyCap.since) >= weeklyCap.limit) {
            throw TonightSessionException("TONIGHT_WEEKLY_LIMIT_REACHED")
        }

        val sessionId = UUID.randomUUID()
        // T2: the window counts from the planned start (now, unless planned for later tonight).
        val expiresAt = proposal.startsAt.plus(Duration.ofHours(proposal.durationHours.toLong()))
        val session = buildSession(userId, sessionId, proposal, now, expiresAt)
        val persisted =
            when (val outcome = repository.insertSessionIfAllowed(session.value, now, weeklyCap)) {
                is TonightSessionRepository.InsertOutcome.Inserted -> outcome.session
                TonightSessionRepository.InsertOutcome.AlreadyActive -> throw TonightSessionException("TONIGHT_ALREADY_ACTIVE")
                TonightSessionRepository.InsertOutcome.WeeklyLimitReached ->
                    throw TonightSessionException("TONIGHT_WEEKLY_LIMIT_REACHED")
                TonightSessionRepository.InsertOutcome.NoLinkedPartner -> throw TonightSessionException("TONIGHT_NO_LINKED_PARTNER")
                TonightSessionRepository.InsertOutcome.PartnerAlreadyActive ->
                    throw TonightSessionException("TONIGHT_PARTNER_ALREADY_ACTIVE")
            }

        session.partnerToNotify?.let { partnerId ->
            val rowWritten = recordInviteRow(proposerUserId = userId, partnerUserId = partnerId, sessionId = sessionId)
            notificationPublisher?.enqueue(
                NotificationEventDraft(
                    recipientUserId = partnerId,
                    actorUserId = userId,
                    kind = NotificationKind.TONIGHT_INVITE,
                    subjectId = sessionId,
                    idempotencyKey = "tonight_invite:$sessionId:$partnerId",
                    payload = tonightInvitePushPayload(sessionId = sessionId, requestsRowWritten = rowWritten),
                ),
            )
        }

        return persisted.toDto()
    }

    /**
     * AC-6 (plan AC-9, founder Q2): one Requests row for the partner, never paywalled, served only until answered.
     * Best effort: the session already exists, so a failure here never fails the proposal (the push still goes, and
     * the Tonight surface shows the proposal either way). An unlink racing this is harmless: the row is served only
     * while the proposal is still open. True only when the row was written: the push is marked banner-covered
     * ([TONIGHT_INVITE_REQUESTS_ROW_KEY]) only then, so a missing row never leaves a foreground partner unalerted.
     */
    private suspend fun recordInviteRow(
        proposerUserId: UUID,
        partnerUserId: UUID,
        sessionId: UUID,
    ): Boolean {
        val activity = activityService ?: return false
        return try {
            activity.recordTonightInvite(proposerUserId = proposerUserId, partnerUserId = partnerUserId, sessionId = sessionId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("Tonight invite Activity row not written ({})", error.javaClass.simpleName)
            false
        }
    }

    suspend fun isSocialActionRestricted(userId: UUID): Boolean = riskPolicyService?.isSocialActionRestricted(userId) == true

    private suspend fun ProposeTonightSessionRequestDto.toValidatedProposal(
        userId: UUID,
        now: Instant,
    ): ValidatedTonightProposal {
        val mode = mode.trim().lowercase()
        if (mode !in TONIGHT_VALID_MODES) throw TonightSessionException("INVALID_TONIGHT_MODE")

        val hostMode = hostMode.trim().lowercase()
        if (hostMode !in TONIGHT_VALID_HOST_MODES) throw TonightSessionException("INVALID_TONIGHT_HOST_MODE")

        val intent = intent.trim().lowercase()
        if (intent !in TONIGHT_VALID_INTENTS) throw TonightSessionException("INVALID_TONIGHT_INTENT")
        val allowedIntentsForMode = if (mode == TONIGHT_MODE_SOLO) TONIGHT_SOLO_INTENTS else TONIGHT_TOGETHER_INTENTS
        if (intent !in allowedIntentsForMode) throw TonightSessionException("INVALID_TONIGHT_INTENT")

        // T1: only ever coarser than the zone; anything else is refused, never widened or narrowed.
        val locationPrecision = locationPrecision.trim().lowercase()
        if (locationPrecision !in TONIGHT_VALID_PRECISIONS) throw TonightSessionException("INVALID_TONIGHT_PRECISION")

        val note = note?.trim()?.takeIf { it.isNotEmpty() }
        if (note != null && note.length > TONIGHT_MAX_NOTE_LENGTH) {
            throw TonightSessionException("TONIGHT_NOTE_TOO_LONG")
        }

        val durationHours = durationHours ?: TONIGHT_DEFAULT_DURATION_HOURS
        if (durationHours !in TONIGHT_MIN_DURATION_HOURS..TONIGHT_MAX_DURATION_HOURS) {
            throw TonightSessionException("INVALID_TONIGHT_DURATION")
        }

        val photoAssetId =
            photoMediaAssetId?.let { raw ->
                val parsed =
                    runCatching { UUID.fromString(raw.trim()) }
                        .getOrElse { throw TonightSessionException("TONIGHT_INVALID_PHOTO") }
                if (!repository.isPhotoOwnedBy(userId, parsed)) {
                    throw TonightSessionException("TONIGHT_INVALID_PHOTO")
                }
                parsed
            }

        // T2 "Plan later tonight": at most 12 hours ahead; a time within the next minute (or a few
        // minutes back, clock skew) is "now". Anything else is refused, never clamped.
        val startsAt =
            startsAt?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                val parsed =
                    runCatching { Instant.parse(raw) }
                        .getOrElse { throw TonightSessionException("INVALID_TONIGHT_START_TIME") }
                when {
                    parsed.isBefore(now.minus(TONIGHT_START_PAST_TOLERANCE)) ->
                        throw TonightSessionException("INVALID_TONIGHT_START_TIME")
                    parsed.isAfter(now.plus(TONIGHT_MAX_START_AHEAD)) ->
                        throw TonightSessionException("INVALID_TONIGHT_START_TIME")
                    parsed.isAfter(now.plus(TONIGHT_START_NOW_TOLERANCE)) -> parsed
                    else -> now
                }
            } ?: now

        // T2 "Looking for": only the known kinds; empty = anyone.
        val lookingFor =
            lookingFor
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
        if (lookingFor.any { it !in TONIGHT_VALID_LOOKING_FOR }) throw TonightSessionException("INVALID_TONIGHT_LOOKING_FOR")

        // T2 "Verified only": the owner must be photo-verified to ask it of others.
        if (verifiedOnly && !repository.isPhotoVerified(userId)) {
            throw TonightSessionException("TONIGHT_PHOTO_VERIFICATION_REQUIRED")
        }

        return ValidatedTonightProposal(
            mode = mode,
            intent = intent,
            hostMode = hostMode,
            note = note,
            durationHours = durationHours,
            photoAssetId = photoAssetId,
            mapVisible = mapVisible,
            locationPrecision = locationPrecision,
            startsAt = startsAt,
            lookingFor = lookingFor,
            verifiedOnly = verifiedOnly,
        )
    }

    private suspend fun buildSession(
        userId: UUID,
        sessionId: UUID,
        proposal: ValidatedTonightProposal,
        now: Instant,
        expiresAt: Instant,
    ): BuiltTonightSession =
        when (proposal.mode) {
            TONIGHT_MODE_SOLO ->
                BuiltTonightSession(
                    value =
                        TonightSession(
                            id = sessionId,
                            createdByUserId = userId,
                            mode = proposal.mode,
                            intent = proposal.intent,
                            hostMode = proposal.hostMode,
                            note = proposal.note,
                            photoMediaAssetId = proposal.photoAssetId,
                            mapVisible = proposal.mapVisible,
                            locationPrecision = proposal.locationPrecision,
                            // T2: a solo session planned for later waits as 'scheduled' until startsAt.
                            status = if (proposal.startsAt.isAfter(now)) TONIGHT_STATUS_SCHEDULED else TONIGHT_STATUS_ACTIVE,
                            createdAt = now,
                            startedAt = if (proposal.startsAt.isAfter(now)) null else now,
                            startsAt = proposal.startsAt,
                            lookingFor = proposal.lookingFor,
                            verifiedOnly = proposal.verifiedOnly,
                            expiresAt = expiresAt,
                            endedAt = null,
                            participants =
                                listOf(
                                    TonightSessionParticipant(
                                        userId = userId,
                                        role = TONIGHT_ROLE_OWNER,
                                        approvalStatus = TONIGHT_APPROVAL_APPROVED,
                                        approvedAt = now,
                                    ),
                                ),
                        ),
                    partnerToNotify = null,
                )

            else -> {
                val partnerId =
                    repository.findActiveLinkedPartner(userId)
                        ?: throw TonightSessionException("TONIGHT_NO_LINKED_PARTNER")
                BuiltTonightSession(
                    value =
                        TonightSession(
                            id = sessionId,
                            createdByUserId = userId,
                            mode = proposal.mode,
                            intent = proposal.intent,
                            hostMode = proposal.hostMode,
                            note = proposal.note,
                            photoMediaAssetId = proposal.photoAssetId,
                            mapVisible = proposal.mapVisible,
                            locationPrecision = proposal.locationPrecision,
                            status = TONIGHT_STATUS_PROPOSED,
                            createdAt = now,
                            startedAt = null,
                            startsAt = proposal.startsAt,
                            lookingFor = proposal.lookingFor,
                            verifiedOnly = proposal.verifiedOnly,
                            expiresAt = expiresAt,
                            endedAt = null,
                            participants =
                                listOf(
                                    TonightSessionParticipant(
                                        userId = userId,
                                        role = TONIGHT_ROLE_OWNER,
                                        approvalStatus = TONIGHT_APPROVAL_APPROVED,
                                        approvedAt = now,
                                    ),
                                    TonightSessionParticipant(
                                        userId = partnerId,
                                        role = TONIGHT_ROLE_PARTNER,
                                        approvalStatus = TONIGHT_APPROVAL_PENDING,
                                        approvedAt = null,
                                    ),
                                ),
                        ),
                    partnerToNotify = partnerId,
                )
            }
        }

    /** The free-tier weekly cap for [userId], or null when their tier is uncapped. */
    private suspend fun weeklyCapFor(
        userId: UUID,
        now: Instant,
    ): TonightSessionRepository.WeeklyCap? {
        val tier = subscriptionService?.getPolicy(userId)?.tier ?: SubscriptionTier.SELECT
        if (tier != SubscriptionTier.FREE) return null
        return TonightSessionRepository.WeeklyCap(since = now.minus(TONIGHT_WEEKLY_WINDOW), limit = TONIGHT_FREE_WEEKLY_LIMIT)
    }
}

/**
 * Push payload key (AC-6, A24): present ("true") only when the partner's Requests row was written, so the app's
 * in-app banner announces the proposal and the client may skip the foreground OS notification
 * (PushNotificationRules.suppressWhileForeground). Keep the name in step with the client.
 */
internal const val TONIGHT_INVITE_REQUESTS_ROW_KEY = "requestsRow"

internal fun tonightInvitePushPayload(
    sessionId: UUID,
    requestsRowWritten: Boolean,
): Map<String, String> {
    val base = mapOf("target" to "tonight", "sessionId" to sessionId.toString())
    return if (requestsRowWritten) base + (TONIGHT_INVITE_REQUESTS_ROW_KEY to "true") else base
}

private data class BuiltTonightSession(
    val value: TonightSession,
    val partnerToNotify: UUID?,
)

private data class ValidatedTonightProposal(
    val mode: String,
    val intent: String,
    val hostMode: String,
    val note: String?,
    val durationHours: Int,
    val photoAssetId: UUID?,
    val mapVisible: Boolean,
    val locationPrecision: String,
    val startsAt: Instant,
    val lookingFor: List<String>,
    val verifiedOnly: Boolean,
)
