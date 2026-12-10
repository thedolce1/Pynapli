package com.pynapli.app.time

import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.asTimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class RelativeTimeLabelTest {
    // Thursday 2026-12-10 18:00 UTC.
    private val now = Instant.parse("2026-12-10T18:00:00Z").toEpochMilliseconds()
    private val utc = TimeZone.UTC

    @Test
    fun aWeekOldRowReadsAsADateNotItsClockTime() {
        // A13: before, a request from last week read "09:15" (the UTC clock time, no date).
        assertEquals("Dec 3", relativeTimeLabel("2026-12-03T09:15:00Z", now, utc))
    }

    @Test
    fun recentRowsReadAsMinutesThenHours() {
        assertEquals("now", relativeTimeLabel("2026-12-10T17:59:30Z", now, utc))
        assertEquals("4m", relativeTimeLabel("2026-12-10T17:56:00Z", now, utc))
        assertEquals("2h", relativeTimeLabel("2026-12-10T15:30:00Z", now, utc))
    }

    @Test
    fun olderRowsReadAsYesterdayAWeekdayThenADate() {
        assertEquals("Yesterday", relativeTimeLabel("2026-12-09T09:15:00Z", now, utc))
        assertEquals("Mon", relativeTimeLabel("2026-12-07T09:15:00Z", now, utc))
        assertEquals("Nov 12", relativeTimeLabel("2026-11-12T09:15:00Z", now, utc))
        assertEquals("Nov 12, 2025", relativeTimeLabel("2025-11-12T09:15:00Z", now, utc))
    }

    @Test
    fun theDayIsTheViewersOwnNotUtcs() {
        // 03:00 UTC on Dec 10 is still 22:00 on Dec 9 at UTC-5, where "now" is 13:00 on Dec 10: "Yesterday" there,
        // while in UTC it is earlier the same day. (A fixed offset, so the test needs no zone database on wasm.)
        val utcMinusFive = UtcOffset(hours = -5).asTimeZone()
        assertEquals("Yesterday", relativeTimeLabel("2026-12-10T03:00:00Z", now, utcMinusFive))
        assertEquals("15h", relativeTimeLabel("2026-12-10T03:00:00Z", now, utc))
    }

    @Test
    fun aTimeAheadOfTheDeviceClockIsNowAndAnUnreadableOneIsBlank() {
        assertEquals("now", relativeTimeLabel("2026-12-10T18:05:00Z", now, utc))
        assertEquals("", relativeTimeLabel("not a time", now, utc))
    }
}
