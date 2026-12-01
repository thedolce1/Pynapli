package com.pynapli.server.safetycheckin

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafetyCheckInRulesTest {
    @Test
    fun nicknamesRejectLinksAndMarkup() {
        assertEquals("Sam", SafetyCheckInRules.cleanNickname("  Sam "))
        assertEquals("Mary Ann", SafetyCheckInRules.cleanNickname("Mary   Ann"))
        assertNull(SafetyCheckInRules.cleanNickname(""))
        assertNull(SafetyCheckInRules.cleanNickname("<b>Sam</b>"))
        assertNull(SafetyCheckInRules.cleanNickname("visit spam.com"))
        assertNull(SafetyCheckInRules.cleanNickname("sam@example.org"))
        assertNull(SafetyCheckInRules.cleanNickname("x".repeat(41)))
    }

    @Test
    fun aCheckInNearTheNightsEndIsPulledSoItsAlertStillFits() {
        val start = Instant.parse("2026-11-30T20:00:00Z")
        val endsAt = start.plusSeconds(12 * 3600)
        // Plenty of night left: as asked.
        assertEquals(start.plusSeconds(3600), SafetyCheckInRules.nextDue(start, 60, endsAt))
        assertTrue(SafetyCheckInRules.alertCovered(start.plusSeconds(3600), endsAt))

        // 11 h in, a 1 h check-in would be due at the hard end: pulled to end - grace - margin.
        val late = start.plusSeconds(11 * 3600)
        val pulled = SafetyCheckInRules.nextDue(late, 60, endsAt)
        assertEquals(endsAt.minusSeconds(15 * 60), pulled)
        assertTrue(SafetyCheckInRules.alertCovered(pulled, endsAt))

        // Last few minutes: nothing can be covered; the due time stays and is reported uncovered.
        val veryLate = endsAt.minusSeconds(20 * 60)
        val due = SafetyCheckInRules.nextDue(veryLate, 30, endsAt)
        assertEquals(endsAt, due)
        assertFalse(SafetyCheckInRules.alertCovered(due, endsAt))
    }

    @Test
    fun statusIsComputedFromTheDueTimeAndGrace() {
        val due = Instant.parse("2026-11-30T22:00:00Z")
        assertEquals(SafetyStatus.Ok, SafetyStatus.of(due, due.minusSeconds(1)))
        assertEquals(SafetyStatus.Due, SafetyStatus.of(due, due.plusSeconds(9 * 60)))
        assertEquals(SafetyStatus.Overdue, SafetyStatus.of(due, due.plusSeconds(10 * 60)))
    }

    @Test
    fun theAreaLineIsCoarseAndCarriesNoTime() {
        assertTrue(areaLabel(SafetyArea(43.665, -79.415)).startsWith("Within about 2 km of 43.6"))
        assertEquals("In Toronto", areaLabel(SafetyArea(43.665, -79.415, cityOnly = true, city = "Toronto")))
        assertEquals("In their city", areaLabel(SafetyArea(43.665, -79.415, cityOnly = true)))
    }
}
