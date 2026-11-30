package com.pynapli.server.safetycheckin

import com.pynapli.server.plugins.loggablePath
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafetyCheckInRulesTest {
    @Test
    fun sealedValuesOpenOnlyOnTheirOwnRowAndField() {
        val crypto = SafetyContactCrypto("rules-test-key")
        val contactId = UUID.randomUUID()
        val sealed = crypto.seal(contactId, SafetyContactCrypto.FIELD_EMAIL, "friend@example.com")

        assertEquals("friend@example.com", crypto.open(contactId, SafetyContactCrypto.FIELD_EMAIL, sealed))
        assertNull(crypto.open(UUID.randomUUID(), SafetyContactCrypto.FIELD_EMAIL, sealed))
        assertNull(crypto.open(contactId, SafetyContactCrypto.FIELD_TOKEN, sealed))
        assertNull(SafetyContactCrypto("another-key").open(contactId, SafetyContactCrypto.FIELD_EMAIL, sealed))
    }

    @Test
    fun aRotatedKeyringStillOpensAndMatchesWhatTheOldKeyWrote() {
        val contactId = UUID.randomUUID()
        val old = SafetyContactCrypto("old-key")
        val sealed = old.seal(contactId, SafetyContactCrypto.FIELD_EMAIL, "friend@example.com")
        val rotated = SafetyContactCrypto(currentVersion = 2, keys = mapOf(1 to "old-key", 2 to "new-key"))

        assertEquals("friend@example.com", rotated.open(contactId, SafetyContactCrypto.FIELD_EMAIL, sealed, keyVersion = 1))
        assertNull(rotated.open(contactId, SafetyContactCrypto.FIELD_EMAIL, sealed, keyVersion = 2))
        assertEquals(old.emailHash("friend@example.com"), rotated.emailHashes("friend@example.com")[1])
        assertEquals(rotated.emailHash("friend@example.com"), rotated.emailHashes("friend@example.com")[2])
        assertEquals(mapOf(1 to "a=b", 3 to "c"), com.pynapli.server.config.versionedKeysFrom("1=a=b, 3=c, x=y, 4="))
    }

    @Test
    fun emailHashIsKeyedAndStable() {
        val crypto = SafetyContactCrypto("rules-test-key")
        assertEquals(crypto.emailHash("a@example.com"), crypto.emailHash("a@example.com"))
        assertNotEquals(crypto.emailHash("a@example.com"), SafetyContactCrypto("another-key").emailHash("a@example.com"))
    }

    @Test
    fun tokensAreUrlSafeAndRecognised() {
        val token = SafetyContactCrypto("rules-test-key").newToken()
        assertEquals(43, token.length)
        assertTrue(SafetyContactCrypto.looksLikeToken(token))
        assertFalse(SafetyContactCrypto.looksLikeToken("short"))
        assertFalse(SafetyContactCrypto.looksLikeToken(token.dropLast(1) + "é"))
    }

    @Test
    fun displayNamesRejectLinksAndMarkup() {
        assertEquals("Sam", SafetyCheckInRules.cleanDisplayName("  Sam "))
        assertEquals("Mary Ann", SafetyCheckInRules.cleanDisplayName("Mary   Ann"))
        assertNull(SafetyCheckInRules.cleanDisplayName(""))
        assertNull(SafetyCheckInRules.cleanDisplayName("<b>Sam</b>"))
        assertNull(SafetyCheckInRules.cleanDisplayName("visit spam.com"))
        assertNull(SafetyCheckInRules.cleanDisplayName("sam@example.org"))
        assertNull(SafetyCheckInRules.cleanDisplayName("x".repeat(41)))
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
    fun statusPageEscapesTheName() {
        val html =
            SafetyStatusHtml.status(
                SafetyStatusView(
                    name = "Sam & <Jo>",
                    status = SafetyStatus.Ok,
                    lastCheckInLabel = "22:40 GMT",
                    dueLabel = "23:40 GMT",
                    areaLabel = null,
                ),
                token = "t".repeat(43),
            )
        assertTrue("Sam &amp; &lt;Jo&gt;" in html)
        assertFalse("<Jo>" in html)
        assertFalse("<script" in html)
    }

    @Test
    fun requestLogsNeverCarryTheStatusPageToken() {
        assertEquals("/safety/***", loggablePath("/safety/abcdef"))
        assertEquals("/safety/***/unsubscribe", loggablePath("/safety/abcdef/unsubscribe"))
        assertEquals("/v1/me/safety/share", loggablePath("/v1/me/safety/share"))
    }

    @Test
    fun emailsNeverDescribeTheAppBeyondItsName() {
        val bodies =
            listOf(
                SafetyEmailWording.inviteBody("Sam", "22:40 GMT", "https://x/safety/t", areaShared = false),
                SafetyEmailWording.overdueBody("Sam", "22:40 GMT", "Please try calling me.", "https://x/safety/t"),
                SafetyEmailWording.resolvedBody("Sam", "22:50 GMT", "https://x/safety/t"),
            ).map { it.lowercase() }
        val forbidden = listOf("swing", "lifestyle", "dating", "hook", "tonight session", "playing tonight", "couple", "sex")
        bodies.forEach { body -> forbidden.forEach { word -> assertFalse(word in body, "'$word' in email") } }
        // Every email, the "checked in" one included, carries the link with the stop options.
        bodies.forEach { body -> assertTrue("https://x/safety/t" in body && "to stop these emails" in body) }
        // The app is named only in the footer; subjects never name it.
        bodies.forEach { body -> assertEquals(1, Regex("pynapli").findAll(body).count()) }
        listOf(
            SafetyEmailWording.inviteSubject("Sam"),
            SafetyEmailWording.overdueSubject("Sam"),
            SafetyEmailWording.resolvedSubject("Sam"),
        ).forEach { subject -> assertFalse("pynapli" in subject.lowercase()) }
        assertEquals("Check-in", DEFAULT_SAFETY_SENDER_NAME)
    }
}
