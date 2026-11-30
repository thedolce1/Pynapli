package com.pynapli.server.safetycheckin

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Product rules for the safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"). */
internal object SafetyCheckInRules {
    const val MIN_CHECK_IN_MINUTES = 15
    const val MAX_CHECK_IN_MINUTES = 240
    const val MAX_CONTACTS = 3
    const val MAX_NAME_CHARS = 40
    const val MAX_NICKNAME_CHARS = 40

    /** Overdue emails per contact per night (and so "they've checked in" follow-ups): no flooding. */
    const val MAX_ALERTS_PER_CONTACT = 2

    /** Contact reports that suspend a member's email contacts (partner sharing stays). */
    const val REPORTS_TO_SUSPEND_CONTACTS = 2
    val REPORT_WINDOW: Duration = Duration.ofDays(30)

    /** A night lasts at most this long; every link dies with it. */
    val MAX_NIGHT: Duration = Duration.ofHours(12)

    /** The member's reminder goes out this long before the check-in is due. */
    val REMINDER_LEAD: Duration = Duration.ofMinutes(10)

    /** Missing the due time by this long flips the status to overdue and alerts the people they chose. */
    val GRACE: Duration = Duration.ofMinutes(10)

    /** The worker's slack: an alert must be due at least this long before the night's hard end. */
    val LAST_ALERT_MARGIN: Duration = Duration.ofMinutes(5)

    /** Pulling a check-in earlier so its alert fits is worth it only if it is still this far away. */
    val MIN_PULLED_CHECK_IN: Duration = Duration.ofMinutes(10)

    /**
     * The next due time for a check-in [minutes] from [now] on a night that ends hard at [endsAt]
     * (12 h after the start, never extended). Its alert (due + grace) must fall inside the night with
     * [LAST_ALERT_MARGIN] to spare, or it could never go out: such a check-in is pulled earlier to the
     * last time whose alert still fits. Only when even that is too close (the last few minutes of the
     * night) is the due time left uncovered, which [alertCovered] reports so the app can say so.
     */
    fun nextDue(
        now: Instant,
        minutes: Int,
        endsAt: Instant,
    ): Instant {
        val wanted = now.plus(Duration.ofMinutes(minutes.toLong()))
        val latestAlerted = endsAt.minus(GRACE).minus(LAST_ALERT_MARGIN)
        return when {
            !wanted.isAfter(latestAlerted) -> wanted
            latestAlerted.isAfter(now.plus(MIN_PULLED_CHECK_IN)) -> latestAlerted
            else -> minOf(wanted, endsAt)
        }
    }

    /** Whether a missed check-in due at [dueAt] would still raise an alert before the night ends. */
    fun alertCovered(
        dueAt: Instant,
        endsAt: Instant,
    ): Boolean = !dueAt.plus(GRACE).plus(LAST_ALERT_MARGIN).isAfter(endsAt)

    /** Finished nights (and their sealed contact addresses) are deleted this long after they end. */
    val PURGE_AFTER: Duration = Duration.ofHours(24)

    val MESSAGE_KEYS: Map<String, String> =
        mapOf(
            "check_on_me" to "Please call or message me to check I'm OK.",
            "call_me" to "Please try calling me.",
            "call_me_then_help" to "Please try calling me. If you can't reach me, please consider contacting local emergency services.",
        )

    /** The name contacts see: letters, spaces and simple punctuation, no links or addresses. */
    fun cleanDisplayName(raw: String): String? {
        val trimmed = raw.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_CHARS) return null
        if (trimmed.any { it.isISOControl() || it in FORBIDDEN_NAME_CHARS }) return null
        val lower = trimmed.lowercase()
        if ("http" in lower || "www." in lower || ".com" in lower || "://" in lower) return null
        return trimmed
    }

    fun cleanNickname(raw: String?): String? {
        val trimmed = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.isISOControl() }) return null
        return trimmed.take(MAX_NICKNAME_CHARS)
    }

    /** "a•••@example.com": enough for the member to tell their contacts apart. */
    fun maskEmail(normalised: String): String {
        val local = normalised.substringBefore('@')
        val domain = normalised.substringAfter('@')
        return "${local.take(1)}•••@$domain".take(80)
    }

    fun zoneOrUtc(raw: String?): ZoneId = raw?.let { runCatching { ZoneId.of(it.trim()) }.getOrNull() } ?: ZoneId.of("UTC")

    /** "22:40 EST" in the member's time zone (contacts usually share it; the zone keeps it unambiguous). */
    fun timeLabel(
        instant: Instant,
        zone: ZoneId,
    ): String = DateTimeFormatter.ofPattern("HH:mm zzz", Locale.ENGLISH).withZone(zone).format(instant)

    private val FORBIDDEN_NAME_CHARS = setOf('<', '>', '@', '/', '\\', '"', '{', '}', '[', ']', '|')
}

/** Read-time status: never stored, so a missed tick or a device without push can't make it wrong. */
internal enum class SafetyStatus(
    val wire: String,
) {
    Ok("ok"),
    Due("due"),
    Overdue("overdue"),
    ;

    companion object {
        fun of(
            dueAt: Instant,
            now: Instant,
        ): SafetyStatus =
            when {
                now.isBefore(dueAt) -> Ok
                now.isBefore(dueAt.plus(SafetyCheckInRules.GRACE)) -> Due
                else -> Overdue
            }
    }
}

internal data class SafetyShareRecord(
    val id: UUID,
    val userId: UUID,
    val tonightSessionId: UUID?,
    val displayName: String,
    val nickname: String?,
    val messageKey: String,
    val shareWithPartner: Boolean,
    val shareArea: Boolean,
    val timeZone: String,
    val status: String,
    val lastCheckInAt: Instant,
    val checkInDueAt: Instant,
    val overdueNotifiedFor: Instant?,
    val createdAt: Instant,
    val endsAt: Instant,
    val contacts: List<SafetyContactRecord> = emptyList(),
) {
    val zone: ZoneId get() = SafetyCheckInRules.zoneOrUtc(timeZone)

    fun isLive(now: Instant): Boolean = status == "active" && now.isBefore(endsAt)
}

internal data class SafetyContactRecord(
    val id: UUID,
    val shareId: UUID,
    val label: String,
    val revokedAt: Instant?,
    val unsubscribedAt: Instant?,
    val reportedAt: Instant?,
) {
    val isActive: Boolean get() = revokedAt == null && unsubscribedAt == null && reportedAt == null
}

/** A contact ready to insert: everything secret is already sealed or hashed. */
internal data class NewSafetyContact(
    val id: UUID,
    val label: String,
    val emailSealed: ByteArray,
    val emailHash: String,
    val keyVersion: Int,
    val tokenHash: String,
    val tokenSealed: ByteArray,
)

internal data class NewSafetyShare(
    val id: UUID,
    val userId: UUID,
    val tonightSessionId: UUID?,
    val displayName: String,
    val nickname: String?,
    val messageKey: String,
    val shareWithPartner: Boolean,
    val shareArea: Boolean,
    val timeZone: String,
    val now: Instant,
    val checkInDueAt: Instant,
    val endsAt: Instant,
    val contacts: List<NewSafetyContact>,
)

/** What the status page and the email renderer need for one contact's link. */
internal data class SafetyLinkView(
    val contactId: UUID,
    val revoked: Boolean,
    val unsubscribed: Boolean,
    val reported: Boolean,
    val share: SafetyShareRecord,
) {
    val contactActive: Boolean get() = !revoked && !unsubscribed && !reported
}

/** A claimed reminder or overdue transition. */
internal data class SafetyDueClaim(
    val shareId: UUID,
    val userId: UUID,
    val shareWithPartner: Boolean,
    val dueAt: Instant,
)

internal data class SafetyCheckInOutcome(
    val share: SafetyShareRecord,
    /** The alert for the previous due time had already gone out: tell everyone they're OK. */
    val wasOverdue: Boolean,
    val previousDueAt: Instant,
)

/** One claimed contact email; rendered at send time from the live share. */
internal data class SafetyEmailJob(
    val id: UUID,
    val kind: String,
    val dueFor: Instant?,
    val attempts: Int,
    val contactId: UUID,
    val contactActive: Boolean,
    val emailSealed: ByteArray,
    val tokenSealed: ByteArray,
    val keyVersion: Int,
    val share: SafetyShareRecord,
)

/** The member's profile name (what contacts see) and whether their face photo is verified. */
internal data class SafetyProfileIdentity(
    val displayName: String,
    val photoVerified: Boolean,
)

/**
 * Coarse area for the status page: the centre of the member's ~2 km Tonight zone, or only their city
 * when their Tonight session is at city precision ([cityOnly]). Never when it was last updated.
 */
internal data class SafetyArea(
    val latitude: Double,
    val longitude: Double,
    val cityOnly: Boolean = false,
    val city: String? = null,
)

internal object SafetyEmailKind {
    const val INVITE = "invite"
    const val OVERDUE = "overdue"
    const val RESOLVED = "resolved"
}
