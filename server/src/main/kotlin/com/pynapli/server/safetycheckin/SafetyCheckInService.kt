package com.pynapli.server.safetycheckin

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.SafetyException
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyOverviewDto
import com.pynapli.shared.network.dto.SafetyShareDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import com.pynapli.shared.network.dto.WatchedSafetyShareDto
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Safety check-in product authority (TRUST_AND_SAFETY_SPEC "Safety check-in"). In-app only: "Share
 * my night" with the linked partner (push + in-app view), or, without one, a personal "I'm OK" timer
 * that only reminds the member; and ending the night.
 * Nothing is sent to anyone outside the app. Status (ok / due / overdue) is computed from timestamps at
 * read time, so it is right even when a push never arrived. Never logs names or areas.
 */
class SafetyCheckInService internal constructor(
    private val repository: SafetyCheckInRepository,
    private val notificationPublisher: NotificationPublisher?,
    private val rateLimitService: RateLimitService?,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun overview(userId: UUID): SafetyOverviewDto {
        val now = clock.instant()
        val partner = repository.findActivePartner(userId)
        val share = repository.findLiveShareForUser(userId, now)
        return SafetyOverviewDto(
            share = share?.toDto(now, partnerIncluded = partner != null),
            hasLinkedPartner = partner != null,
            watching =
                repository.findSharesWatchedBy(userId, now).map { watched ->
                    // T4b: while their live venue check-in shares it with the partner, the venue
                    // replaces the area line (read live from the check-in; gone when it ends).
                    val venue = repository.findSharedVenue(watched.userId, now)?.let(::venueLabel)
                    val area = venue ?: if (watched.shareArea) repository.findArea(watched.userId)?.let(::areaLabel) else null
                    watched.toWatchedDto(now, area)
                },
        )
    }

    suspend fun start(
        userId: UUID,
        request: StartSafetyShareRequestDto,
    ): SafetyShareDto {
        val now = clock.instant()
        val minutes = validMinutes(request.checkInMinutes)
        val tonightSessionId = request.tonightSessionId?.let { runCatching { UUID.fromString(it.trim()) }.getOrNull() }
        // With a linked partner the night is shared with them. Without one it is a personal timer:
        // reminder and overdue pushes to the member only, and the partner-only options are ignored.
        val partner = repository.findActivePartner(userId)
        val nickname =
            if (partner == null) {
                null
            } else {
                request.nickname?.takeIf { it.isNotBlank() }?.let {
                    SafetyCheckInRules.cleanNickname(it) ?: throw SafetyException("INVALID_SAFETY_NAME")
                }
            }
        val displayName = repository.findProfileName(userId) ?: throw SafetyException("SAFETY_PROFILE_REQUIRED")
        limit(userId)

        val endsAt = now.plus(SafetyCheckInRules.MAX_NIGHT)
        val share =
            NewSafetyShare(
                id = UUID.randomUUID(),
                userId = userId,
                tonightSessionId = tonightSessionId,
                displayName = displayName,
                nickname = nickname,
                shareArea = partner != null && request.shareArea,
                now = now,
                checkInDueAt = SafetyCheckInRules.nextDue(now, minutes, endsAt),
                endsAt = endsAt,
            )
        val inserted =
            when (val outcome = repository.insertShare(share)) {
                is SafetyCheckInRepository.InsertOutcome.Inserted -> outcome.share
                SafetyCheckInRepository.InsertOutcome.AlreadyActive -> throw SafetyException("SAFETY_SHARE_ALREADY_ACTIVE")
            }
        partner?.let { tellPartner(it, userId, inserted.id, NotificationKind.SAFETY_PARTNER_SHARED, "start") }
        return inserted.toDto(now, partnerIncluded = partner != null)
    }

    suspend fun checkIn(
        userId: UUID,
        request: SafetyCheckInRequestDto,
    ): SafetyShareDto {
        // Rate-limited per request (RequestRateLimitPlugin, SAFETY_CHECK_IN); never by risk tier.
        val now = clock.instant()
        val current = repository.findLiveShareForUser(userId, now) ?: throw SafetyException("SAFETY_SHARE_NOT_FOUND")
        val minutes =
            request.nextCheckInMinutes?.let(::validMinutes)
                ?: Duration.between(current.lastCheckInAt, current.checkInDueAt).toMinutes().toInt().coerceIn(
                    SafetyCheckInRules.MIN_CHECK_IN_MINUTES,
                    SafetyCheckInRules.MAX_CHECK_IN_MINUTES,
                )
        val nextDue = SafetyCheckInRules.nextDue(now, minutes, current.endsAt)
        val outcome = repository.checkIn(userId, now, nextDue) ?: throw SafetyException("SAFETY_SHARE_NOT_FOUND")
        val partner = repository.findActivePartner(userId)
        if (outcome.wasOverdue && partner != null) {
            tellPartner(partner, userId, outcome.share.id, NotificationKind.SAFETY_PARTNER_OK, "ok:${outcome.previousDueAt.toEpochMilli()}")
        }
        return outcome.share.toDto(now, partnerIncluded = partner != null)
    }

    /** "End my night": stops the timer at once. Idempotent. */
    suspend fun end(userId: UUID): SafetyOverviewDto {
        val now = clock.instant()
        val outcome = repository.endShare(userId, now)
        if (outcome != null && outcome.wasOverdue) {
            repository.findActivePartner(userId)?.let { partner ->
                tellPartner(partner, userId, outcome.share.id, NotificationKind.SAFETY_PARTNER_OK, "ok:${outcome.previousDueAt.toEpochMilli()}")
            }
        }
        return overview(userId)
    }

    private fun validMinutes(minutes: Int): Int {
        if (minutes !in SafetyCheckInRules.MIN_CHECK_IN_MINUTES..SafetyCheckInRules.MAX_CHECK_IN_MINUTES) {
            throw SafetyException("INVALID_SAFETY_CHECK_IN_TIME")
        }
        return minutes
    }

    /** Starting pushes the partner, so starts are capped per day. A Redis outage never blocks safety. */
    private suspend fun limit(userId: UUID) {
        val service = rateLimitService ?: return
        val decision =
            try {
                service.check(userId, RateLimitedAction.SAFETY_SHARE_START)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SafetyException) {
                throw error
            } catch (_: Exception) {
                return
            }
        if (!decision.allowed) throw SafetyException("RATE_LIMITED")
    }

    private suspend fun tellPartner(
        partner: UUID,
        actor: UUID,
        shareId: UUID,
        kind: String,
        keySuffix: String,
    ) {
        notificationPublisher?.enqueue(
            NotificationEventDraft(
                recipientUserId = partner,
                actorUserId = actor,
                kind = kind,
                subjectId = shareId,
                idempotencyKey = "$kind:$shareId:$keySuffix",
                payload = mapOf("target" to SAFETY_DEEP_LINK_TARGET, "shareId" to shareId.toString()),
            ),
        )
    }

    companion object {
        /** Client deep-link target: Playing Tonight with the Safety panel open. */
        const val SAFETY_DEEP_LINK_TARGET = "safety"
    }
}

internal fun SafetyShareRecord.toDto(
    now: Instant,
    partnerIncluded: Boolean,
): SafetyShareDto =
    SafetyShareDto(
        id = id.toString(),
        displayName = displayName,
        nickname = nickname,
        status = SafetyStatus.of(checkInDueAt, now).wire,
        lastCheckInAt = lastCheckInAt.toString(),
        checkInDueAt = checkInDueAt.toString(),
        alertAt = checkInDueAt.plus(SafetyCheckInRules.GRACE).toString(),
        alertCovered = SafetyCheckInRules.alertCovered(checkInDueAt, endsAt),
        endsAt = endsAt.toString(),
        partnerIncluded = partnerIncluded,
        shareArea = shareArea,
    )

internal fun SafetyShareRecord.toWatchedDto(
    now: Instant,
    areaLabel: String?,
): WatchedSafetyShareDto =
    WatchedSafetyShareDto(
        shareId = id.toString(),
        // The partner sees the per-night nickname when one was set.
        displayName = nickname ?: displayName,
        status = SafetyStatus.of(checkInDueAt, now).wire,
        lastCheckInAt = lastCheckInAt.toString(),
        checkInDueAt = checkInDueAt.toString(),
        endsAt = endsAt.toString(),
        areaLabel = areaLabel,
    )
