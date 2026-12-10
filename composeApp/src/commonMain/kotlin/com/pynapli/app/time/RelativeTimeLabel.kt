package com.pynapli.app.time

import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/**
 * The one short "how long ago" label for list rows and tiles (the Messages inbox, Activity rows and tiles; Activity
 * comb A13), on the viewer's own clock: "now", "4m", "2h" (earlier today), "Yesterday", a weekday ("Mon") within
 * the last week, then a date ("Dec 12", with the year once it is not this year's). A time slightly ahead of the
 * device clock (skew) reads "now". Empty when [isoInstant] can't be read. [nowMillis] and [zone] are parameters so
 * tests are deterministic.
 */
@OptIn(ExperimentalTime::class)
internal fun relativeTimeLabel(
    isoInstant: String,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String {
    val instant = runCatching { Instant.parse(isoInstant) }.getOrNull() ?: return ""
    val elapsedMinutes = (nowMillis - instant.toEpochMilliseconds()) / MINUTE_MILLIS
    if (elapsedMinutes < 1) return "now"
    if (elapsedMinutes < 60) return "${elapsedMinutes}m"
    val then = instant.toLocalDateTime(zone).date
    val today = Instant.fromEpochMilliseconds(nowMillis).toLocalDateTime(zone).date
    val daysAgo = then.daysUntil(today)
    return when {
        daysAgo <= 0 -> "${elapsedMinutes / 60}h"
        daysAgo == 1 -> "Yesterday"
        daysAgo < 7 -> WEEKDAYS[then.dayOfWeek.ordinal]
        then.year == today.year -> "${MONTHS[then.month.ordinal]} ${then.day}"
        else -> "${MONTHS[then.month.ordinal]} ${then.day}, ${then.year}"
    }
}

private const val MINUTE_MILLIS = 60_000L
