package com.pynapli.server.safetycheckin

import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.UUID

/** Product rules for the safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"). In-app only. */
internal object SafetyCheckInRules {
    const val MIN_CHECK_IN_MINUTES = 15
    const val MAX_CHECK_IN_MINUTES = 240
    const val MAX_NICKNAME_CHARS = 40

    /** A night lasts at most this long, never extended. */
    val MAX_NIGHT: Duration = Duration.ofHours(12)

    /** The member's reminder goes out this long before the check-in is due. */
    val REMINDER_LEAD: Duration = Duration.ofMinutes(10)

    /** Missing the due time by this long flips the status to overdue and alerts the partner. */
    val GRACE: Duration = Duration.ofMinutes(10)

    /** The worker's slack: an alert must be due at least this long before the night's hard end. */
    val LAST_ALERT_MARGIN: Duration = Duration.ofMinutes(5)

    /** Pulling a check-in earlier so its alert fits is worth it only if it is still this far away. */
    val MIN_PULLED_CHECK_IN: Duration = Duration.ofMinutes(10)

    /** Finished nights are deleted this long after they end. */
    val PURGE_AFTER: Duration = Duration.ofHours(24)

    /** The partner-view nickname: letters, spaces and simple punctuation, no links or addresses. */
    fun cleanNickname(raw: String): String? {
        val trimmed = raw.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty() || trimmed.length > MAX_NICKNAME_CHARS) return null
        if (trimmed.any { it.isISOControl() || it in FORBIDDEN_NAME_CHARS }) return null
        val lower = trimmed.lowercase()
        if ("http" in lower || "www." in lower || ".com" in lower || "://" in lower) return null
        return trimmed
    }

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
    val shareArea: Boolean,
    val status: String,
    val lastCheckInAt: Instant,
    val checkInDueAt: Instant,
    val overdueNotifiedFor: Instant?,
    val createdAt: Instant,
    val endsAt: Instant,
) {
    fun isLive(now: Instant): Boolean = status == "active" && now.isBefore(endsAt)
}

internal data class NewSafetyShare(
    val id: UUID,
    val userId: UUID,
    val tonightSessionId: UUID?,
    val displayName: String,
    val nickname: String?,
    val shareArea: Boolean,
    val now: Instant,
    val checkInDueAt: Instant,
    val endsAt: Instant,
)

/** A claimed reminder or overdue transition. */
internal data class SafetyDueClaim(
    val shareId: UUID,
    val userId: UUID,
    val dueAt: Instant,
)

internal data class SafetyCheckInOutcome(
    val share: SafetyShareRecord,
    /** The alert for the previous due time had already gone out: tell the partner they're OK. */
    val wasOverdue: Boolean,
    val previousDueAt: Instant,
)

/**
 * Coarse area for the partner: the centre of the member's ~2 km Tonight zone, or only their city when
 * their Tonight session is at city precision ([cityOnly]). Never when it was last updated.
 */
internal data class SafetyArea(
    val latitude: Double,
    val longitude: Double,
    val cityOnly: Boolean = false,
    val city: String? = null,
)

/** Tonight T4b: the venue a member checked in at and chose to show their partner. */
internal data class SafetyVenue(
    val name: String,
    val city: String?,
)

/** The partner's line for a shared venue: "At <venue>, <city>". No time. */
internal fun venueLabel(venue: SafetyVenue): String = if (venue.city != null) "At ${venue.name}, ${venue.city}" else "At ${venue.name}"

/** The area line: the city at city precision, else the 2 km zone centre. No time, no exact point. */
internal fun areaLabel(area: SafetyArea): String =
    when {
        area.cityOnly && area.city != null -> "In ${area.city}"
        area.cityOnly -> "In their city"
        else -> String.format(Locale.ROOT, "Within about 2 km of %.2f, %.2f", area.latitude, area.longitude)
    }
