package com.pynapli.server.safetycheckin

import com.pynapli.server.auth.EmailAddressRules
import com.pynapli.server.auth.security.normalizeEmail
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.SafetyException
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyContactDto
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
 * Safety check-in product authority (TRUST_AND_SAFETY_SPEC "Safety check-in"): "Share my night" with a
 * linked partner (push) and up to 3 trusted contacts (email), an "I'm OK" timer, and ending the night.
 * Status (ok / due / overdue) is computed from timestamps at read time, so it is right even when a push
 * never arrived. Never logs names, addresses, tokens or messages.
 */
class SafetyCheckInService internal constructor(
    private val repository: SafetyCheckInRepository,
    private val crypto: SafetyContactCrypto,
    private val notificationPublisher: NotificationPublisher?,
    private val rateLimitService: RateLimitService?,
    /** False when no email provider (or no safe key / link host) is configured: contacts are refused. */
    val contactsAvailable: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun overview(userId: UUID): SafetyOverviewDto {
        val now = clock.instant()
        val share = repository.findLiveShareForUser(userId, now)
        val partner = if (share?.shareWithPartner == true) repository.findActivePartner(userId) else null
        return SafetyOverviewDto(
            share = share?.toDto(now, partnerIncluded = partner != null),
            contactsAvailable = contactsAvailable,
            contactsSuspended = contactsSuspended(userId, now),
            photoVerified = repository.findProfileIdentity(userId)?.photoVerified == true,
            watching = repository.findSharesWatchedBy(userId, now).map { it.toWatchedDto(now) },
        )
    }

    suspend fun start(
        userId: UUID,
        request: StartSafetyShareRequestDto,
    ): SafetyShareDto {
        val now = clock.instant()
        // Contacts see the PROFILE display name (moderated, one per account), never free text typed per
        // night: nobody can pose as someone else to a stranger's inbox.
        val identity = repository.findProfileIdentity(userId) ?: throw SafetyException("SAFETY_PROFILE_REQUIRED")
        val nickname =
            request.nickname?.takeIf { it.isNotBlank() }?.let {
                SafetyCheckInRules.cleanDisplayName(it) ?: throw SafetyException("INVALID_SAFETY_NAME")
            }
        val minutes = validMinutes(request.checkInMinutes)
        if (request.messageKey !in SafetyCheckInRules.MESSAGE_KEYS) throw SafetyException("INVALID_SAFETY_MESSAGE")
        if (request.contacts.size > SafetyCheckInRules.MAX_CONTACTS) throw SafetyException("SAFETY_TOO_MANY_CONTACTS")
        val tonightSessionId = request.tonightSessionId?.let { runCatching { UUID.fromString(it.trim()) }.getOrNull() }

        // Normalise and de-duplicate first, so a bad address fails before anything is counted or stored.
        val addresses =
            request.contacts
                .map { input ->
                    val email = normalizeEmail(input.email)
                    if (!EmailAddressRules.isStrict(email)) throw SafetyException("INVALID_EMAIL")
                    email to SafetyCheckInRules.cleanNickname(input.nickname)
                }.distinctBy { it.first }
        if (addresses.isNotEmpty() && !contactsAvailable) throw SafetyException("SAFETY_CONTACTS_UNAVAILABLE")
        if (addresses.isNotEmpty() && contactsSuspended(userId, now)) throw SafetyException("SAFETY_CONTACTS_SUSPENDED")
        if (addresses.isNotEmpty() && !identity.photoVerified) throw SafetyException("SAFETY_VERIFICATION_REQUIRED")
        if (request.shareWithPartner && repository.findActivePartner(userId) == null) {
            throw SafetyException("SAFETY_NO_LINKED_PARTNER")
        }
        if (!request.shareWithPartner && addresses.isEmpty()) throw SafetyException("SAFETY_NOBODY_TO_SHARE_WITH")

        limit(userId, RateLimitedAction.SAFETY_SHARE_START, failOpen = addresses.isEmpty())
        val hashes = addresses.associate { (email, _) -> email to crypto.emailHash(email) }
        // A contact who chose "Stop these emails" from this member is not emailed again. The member is
        // told: it's their own contact, and silently dropping a safety contact would be worse.
        val everyVersion = addresses.flatMap { (email, _) -> crypto.emailHashes(email).map { (version, hash) -> version to hash } }
        if (repository.anyOptedOut(userId, everyVersion)) throw SafetyException("SAFETY_CONTACT_OPTED_OUT")
        addresses.forEach { (email, _) ->
            limit(userId, RateLimitedAction.SAFETY_CONTACT_ADD)
            limitSubject("safety-contact:${hashes.getValue(email)}", RateLimitedAction.SAFETY_CONTACT_ADDRESS)
        }

        val contacts =
            addresses.map { (email, nickname) ->
                val contactId = UUID.randomUUID()
                val token = crypto.newToken()
                NewSafetyContact(
                    id = contactId,
                    label = nickname ?: SafetyCheckInRules.maskEmail(email),
                    emailSealed = crypto.seal(contactId, SafetyContactCrypto.FIELD_EMAIL, email),
                    emailHash = hashes.getValue(email),
                    keyVersion = crypto.currentVersion,
                    tokenHash = SafetyContactCrypto.tokenHash(token),
                    tokenSealed = crypto.seal(contactId, SafetyContactCrypto.FIELD_TOKEN, token),
                )
            }
        val endsAt = now.plus(SafetyCheckInRules.MAX_NIGHT)
        val share =
            NewSafetyShare(
                id = UUID.randomUUID(),
                userId = userId,
                tonightSessionId = tonightSessionId,
                displayName = identity.displayName,
                nickname = nickname,
                messageKey = request.messageKey,
                shareWithPartner = request.shareWithPartner,
                shareArea = request.shareArea,
                timeZone = SafetyCheckInRules.zoneOrUtc(request.timeZone).id,
                now = now,
                checkInDueAt = SafetyCheckInRules.nextDue(now, minutes, endsAt),
                endsAt = endsAt,
                contacts = contacts,
            )
        val inserted =
            when (val outcome = repository.insertShare(share)) {
                is SafetyCheckInRepository.InsertOutcome.Inserted -> outcome.share
                SafetyCheckInRepository.InsertOutcome.AlreadyActive -> throw SafetyException("SAFETY_SHARE_ALREADY_ACTIVE")
            }
        val partner = if (inserted.shareWithPartner) repository.findActivePartner(userId) else null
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
        val partner = if (outcome.share.shareWithPartner) repository.findActivePartner(userId) else null
        if (outcome.wasOverdue && partner != null) {
            tellPartner(partner, userId, outcome.share.id, NotificationKind.SAFETY_PARTNER_OK, "ok:${outcome.previousDueAt.toEpochMilli()}")
        }
        return outcome.share.toDto(now, partnerIncluded = partner != null)
    }

    /** "End my night": stops the timer and every link at once. Idempotent. */
    suspend fun end(userId: UUID): SafetyOverviewDto {
        val now = clock.instant()
        val outcome = repository.endShare(userId, now)
        if (outcome != null && outcome.wasOverdue && outcome.share.shareWithPartner) {
            repository.findActivePartner(userId)?.let { partner ->
                tellPartner(partner, userId, outcome.share.id, NotificationKind.SAFETY_PARTNER_OK, "ok:${outcome.previousDueAt.toEpochMilli()}")
            }
        }
        return overview(userId)
    }

    suspend fun revokeContact(
        userId: UUID,
        contactId: String,
    ): SafetyShareDto {
        val now = clock.instant()
        val id = runCatching { UUID.fromString(contactId.trim()) }.getOrNull() ?: throw SafetyException("SAFETY_CONTACT_NOT_FOUND")
        if (!repository.revokeContact(userId, id, now)) throw SafetyException("SAFETY_CONTACT_NOT_FOUND")
        val share = repository.findLiveShareForUser(userId, now) ?: throw SafetyException("SAFETY_SHARE_NOT_FOUND")
        val partner = if (share.shareWithPartner) repository.findActivePartner(userId) else null
        return share.toDto(now, partnerIncluded = partner != null)
    }

    /** Two contact reports in 30 days suspend email contacts; partner sharing is unaffected. */
    private suspend fun contactsSuspended(
        userId: UUID,
        now: Instant,
    ): Boolean =
        repository.countContactReportsSince(userId, now.minus(SafetyCheckInRules.REPORT_WINDOW)) >=
            SafetyCheckInRules.REPORTS_TO_SUSPEND_CONTACTS

    private fun validMinutes(minutes: Int): Int {
        if (minutes !in SafetyCheckInRules.MIN_CHECK_IN_MINUTES..SafetyCheckInRules.MAX_CHECK_IN_MINUTES) {
            throw SafetyException("INVALID_SAFETY_CHECK_IN_TIME")
        }
        return minutes
    }

    private suspend fun limit(
        userId: UUID,
        action: String,
        failOpen: Boolean = false,
    ) {
        val service = rateLimitService ?: return
        val decision =
            try {
                service.check(userId, action)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SafetyException) {
                throw error
            } catch (_: Exception) {
                // Redis unreachable: fail closed when this guards email to people outside the app; a
                // partner-only night (push to someone already linked) still starts.
                if (failOpen) return
                throw SafetyException("SAFETY_CONTACTS_UNAVAILABLE")
            }
        if (!decision.allowed) throw SafetyException("RATE_LIMITED")
    }

    private suspend fun limitSubject(
        subject: String,
        action: String,
    ) {
        val service = rateLimitService ?: return
        val decision =
            try {
                service.checkSubject(subject, action)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                throw SafetyException("SAFETY_CONTACTS_UNAVAILABLE")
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
        shareWithPartner = shareWithPartner,
        partnerIncluded = partnerIncluded,
        shareArea = shareArea,
        messageKey = messageKey,
        contacts =
            contacts.map { contact ->
                SafetyContactDto(
                    id = contact.id.toString(),
                    label = contact.label,
                    state =
                        when {
                            contact.revokedAt != null -> "revoked"
                            // A report also stops the link; the member sees it as an opt-out, nothing more.
                            contact.unsubscribedAt != null || contact.reportedAt != null -> "unsubscribed"
                            else -> "active"
                        },
                )
            },
    )

internal fun SafetyShareRecord.toWatchedDto(now: Instant): WatchedSafetyShareDto =
    WatchedSafetyShareDto(
        shareId = id.toString(),
        // The partner sees the per-night nickname when one was set.
        displayName = nickname ?: displayName,
        status = SafetyStatus.of(checkInDueAt, now).wire,
        lastCheckInAt = lastCheckInAt.toString(),
        checkInDueAt = checkInDueAt.toString(),
        endsAt = endsAt.toString(),
    )
