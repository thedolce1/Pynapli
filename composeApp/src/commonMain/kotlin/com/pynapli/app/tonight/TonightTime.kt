package com.pynapli.app.tonight

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

// Tonight T2 "Plan later tonight" times. The server sends and takes instants; the client only formats
// them in the viewer's own zone. The zone is a parameter so tests are deterministic.

/** "22:00" on the viewer's clock for an ISO instant, or null when it can't be read. */
@OptIn(ExperimentalTime::class)
internal fun tonightClockLabel(
    isoInstant: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String? {
    val instant = runCatching { Instant.parse(isoInstant) }.getOrNull() ?: return null
    val time = instant.toLocalDateTime(zone)
    return "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
}

/** A feed row's or the floater's label for a session planned for later: "Later · 22:00". */
internal fun tonightLaterLabel(
    isoInstant: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String = tonightClockLabel(isoInstant, zone)?.let { "Later · $it" } ?: "Later tonight"

/** One "When" choice in the start sheet: [isoInstant] null = now. */
internal data class TonightStartChoice(
    val label: String,
    val isoInstant: String?,
)

/**
 * "Now", then the next [count] full hours on the viewer's clock ("21:00", "22:00", ...). Every choice is
 * well inside the server's 12-hour limit.
 */
@OptIn(ExperimentalTime::class)
internal fun tonightStartChoices(
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
    count: Int = 6,
): List<TonightStartChoice> {
    val local = Instant.fromEpochMilliseconds(nowMillis).toLocalDateTime(zone)
    val intoHourMillis = (local.minute * 60L + local.second) * 1_000L + local.nanosecond / 1_000_000L
    val nextHourMillis = nowMillis - intoHourMillis + HOUR_MILLIS
    val later =
        (0 until count).map { step ->
            val instant = Instant.fromEpochMilliseconds(nextHourMillis + step * HOUR_MILLIS).toString()
            TonightStartChoice(label = tonightClockLabel(instant, zone) ?: instant, isoInstant = instant)
        }
    return listOf(TonightStartChoice(label = "Now", isoInstant = null)) + later
}

/**
 * The start to send when the member taps the button. The choices are computed when the sheet opens, so a
 * sheet left open can hold an hour that has come or gone: anything under [LATER_MIN_LEAD_MILLIS] ahead
 * starts now instead of sending a time the server would refuse or turn live anyway.
 */
@OptIn(ExperimentalTime::class)
internal fun tonightStartAtSubmit(
    isoInstant: String?,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
): String? {
    val start = isoInstant?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return isoInstant.takeIf { start.toEpochMilliseconds() - nowMillis >= LATER_MIN_LEAD_MILLIS }
}

/**
 * T4c: whether others checked in at the venue can see the viewer's check-in yet ([visibleFromIso] has
 * passed). An unreadable time counts as not yet.
 */
@OptIn(ExperimentalTime::class)
internal fun tonightCheckInVisibleNow(
    visibleFromIso: String,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
): Boolean {
    val visibleFrom = runCatching { Instant.parse(visibleFromIso) }.getOrNull() ?: return false
    return nowMillis >= visibleFrom.toEpochMilliseconds()
}

/**
 * T4c floater line for a live check-in: "Checked in · visible here from 22:40" (the viewer's clock)
 * until [visibleFromIso], then "Checked in · Here now". Never the venue's name: the floater is on screen
 * where anyone nearby can read it.
 */
internal fun tonightCheckInStatusLabel(
    visibleFromIso: String,
    nowMillis: Long,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String =
    if (tonightCheckInVisibleNow(visibleFromIso, nowMillis)) {
        "Checked in · Here now"
    } else {
        tonightClockLabel(visibleFromIso, zone)?.let { "Checked in · visible here from $it" } ?: "Checked in"
    }

private const val HOUR_MILLIS = 3_600_000L
private const val LATER_MIN_LEAD_MILLIS = 120_000L
