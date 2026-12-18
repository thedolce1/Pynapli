package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The open conversation's header: every other visible participant's name, as the inbox row shows it
 * ([titleFor]), so a group (a Psync couple group, or a partner brought in) never reads as a 1:1.
 */
internal fun ConversationUiState.conversationTitle(): String {
    val conversation = detail?.conversation
    val hasOther =
        conversation?.participants?.any { participant ->
            participant.status in visibleConversationParticipantStatuses &&
                (viewerUserId == null || participant.userId != viewerUserId)
        } == true
    return (if (hasOther) conversation?.titleFor(viewerUserId) else null)
        ?: titleOverride
        ?: selectedCard?.displayName
        ?: "Conversation"
}

/**
 * The one other person of a 1:1 chat, whom the header avatar and profile icon open. MC-3 (M7): null for a group
 * (the header lists its members instead) and unless exactly one other seat is active. A partner invited into a
 * still-direct chat is never active, so the header never opens the viewer's own partner.
 */
internal fun ConversationDto.primaryOtherParticipant(viewerUserId: String?): ConversationParticipantDto? {
    if (kind == "group" || viewerUserId == null) return null
    return participants.singleOrNull { participant ->
        participant.userId != viewerUserId && participant.status == ConversationParticipantStatus.ACTIVE
    }
}

/**
 * MC-6 (M12): a bubble's time on the viewer's own clock ("21:05"), not the UTC digits of the ISO string (a US evening
 * chat used to read 02:00). Empty when [this] can't be read.
 */
@OptIn(ExperimentalTime::class)
internal fun String.messageTimeLabel(zone: TimeZone = TimeZone.currentSystemDefault()): String {
    val local = parseInstantOrNull()?.toLocalDateTime(zone) ?: return ""
    return "${local.hour.twoDigits()}:${local.minute.twoDigits()}"
}

/** MC-6 (M12): the viewer's local calendar day a message was sent on, which the day dividers group by. */
@OptIn(ExperimentalTime::class)
internal fun String.messageLocalDate(zone: TimeZone = TimeZone.currentSystemDefault()): LocalDate? = parseInstantOrNull()?.toLocalDateTime(zone)?.date

/** MC-6 (M12): the viewer's local calendar day at [nowMillis]. */
@OptIn(ExperimentalTime::class)
internal fun localDateAt(
    nowMillis: Long,
    zone: TimeZone,
): LocalDate = Instant.fromEpochMilliseconds(nowMillis).toLocalDateTime(zone).date

/** MC-6 (M12): how long until the viewer's next local day starts, when an open chat's "Today" / "Yesterday" move on. */
@OptIn(ExperimentalTime::class)
internal fun millisUntilNextLocalDay(
    nowMillis: Long,
    zone: TimeZone,
): Long {
    val nextDayStart = localDateAt(nowMillis, zone).plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone)
    return (nextDayStart.toEpochMilliseconds() - nowMillis).coerceAtLeast(1L)
}

/** MC-6 (M12): a day divider's label: "Today", "Yesterday", then "APR 24" (with the year once it isn't this year's). */
internal fun LocalDate.messageDayLabel(today: LocalDate): String {
    val daysAgo = daysUntil(today)
    return when {
        daysAgo == 0 -> "Today"
        daysAgo == 1 -> "Yesterday"
        year == today.year -> "${monthNames[month.ordinal]} $day"
        else -> "${monthNames[month.ordinal]} $day, $year"
    }
}

@OptIn(ExperimentalTime::class)
private fun String.parseInstantOrNull(): Instant? = runCatching { Instant.parse(this) }.getOrNull()

private fun Int.twoDigits(): String = toString().padStart(2, '0')

private val monthNames =
    listOf(
        "JAN",
        "FEB",
        "MAR",
        "APR",
        "MAY",
        "JUN",
        "JUL",
        "AUG",
        "SEP",
        "OCT",
        "NOV",
        "DEC",
    )

internal fun List<TypingParticipantUi>.typingLabel(): String =
    when (size) {
        1 -> "${first().displayName} is typing"
        2 -> "${this[0].displayName} and ${this[1].displayName} are typing"
        else -> "${first().displayName} and ${size - 1} others are typing"
    }
