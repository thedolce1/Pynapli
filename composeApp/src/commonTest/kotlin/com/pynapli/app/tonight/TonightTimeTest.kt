package com.pynapli.app.tonight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class TonightTimeTest {
    private val now = Instant.parse("2026-11-30T20:59:00Z").toEpochMilliseconds()

    @Test
    fun aPlannedHourWellAheadIsSentAsIs() {
        assertEquals("2026-11-30T22:00:00Z", tonightStartAtSubmit("2026-11-30T22:00:00Z", nowMillis = now))
    }

    @Test
    fun anHourThatHasComeOrGoneWhileTheSheetWasOpenStartsNow() {
        // 21:00 is one minute away: under the two-minute lead, so it goes live now.
        assertNull(tonightStartAtSubmit("2026-11-30T21:00:00Z", nowMillis = now))
        assertNull(tonightStartAtSubmit("2026-11-30T20:00:00Z", nowMillis = now))
    }

    @Test
    fun nowAndUnreadableStartsAreNow() {
        assertNull(tonightStartAtSubmit(null, nowMillis = now))
        assertNull(tonightStartAtSubmit("not a time", nowMillis = now))
    }
}
