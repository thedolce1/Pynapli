package com.pynapli.server.safetycheckin

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.SafetyException
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyContactInputDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafetyCheckInIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "sharing with a partner and a contact queues the invite, pushes the partner and opens the status page" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val member = dataSource.insertSafetyUser()
                val partner = dataSource.insertSafetyUser()
                dataSource.linkSafetyPartners(member, partner)

                val share =
                    fixture.service.start(
                        member,
                        StartSafetyShareRequestDto(
                            checkInMinutes = 60,
                            shareWithPartner = true,
                            contacts = listOf(SafetyContactInputDto(email = "Friend@Example.com", nickname = "Jo")),
                            timeZone = "Europe/London",
                        ),
                    )
                assertEquals("ok", share.status)
                assertTrue(share.partnerIncluded)
                assertEquals(listOf("Jo"), share.contacts.map { it.label })
                assertEquals(
                    listOf(NotificationKind.SAFETY_PARTNER_SHARED),
                    fixture.publisher.drafts.filter { it.recipientUserId == partner }.map { it.kind },
                )

                fixture.alerts.tick()
                val invite = fixture.mailer.sent.single()
                assertEquals("friend@example.com", invite.to)
                assertEquals("Sam added you as a check-in contact", invite.subject)
                val token = assertNotNull(safetyTokenIn(invite.body))

                val view = assertNotNull(fixture.pages.view(token))
                assertEquals("Sam", view.name)
                assertEquals(SafetyStatus.Ok, view.status)
                assertNull(view.areaLabel)

                // The partner sees the night in-app.
                assertEquals(listOf("Sam"), fixture.service.overview(partner).watching.map { it.displayName })

                // A second tick sends nothing again.
                fixture.alerts.tick()
                assertEquals(1, fixture.mailer.sent.size)
            }
        }

        "a missed check-in reminds, then alerts the partner and contacts once, and I'm OK settles it" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val member = dataSource.insertSafetyUser()
                val partner = dataSource.insertSafetyUser()
                dataSource.linkSafetyPartners(member, partner)
                fixture.service.start(
                    member,
                    StartSafetyShareRequestDto(
                        checkInMinutes = 30,
                        shareWithPartner = true,
                        contacts = listOf(SafetyContactInputDto(email = "friend@example.com")),
                        messageKey = "call_me",
                    ),
                )
                fixture.alerts.tick() // invite

                fixture.clock.advance(Duration.ofMinutes(25))
                fixture.alerts.tick()
                assertEquals(1, fixture.publisher.kinds(member).count { it == NotificationKind.SAFETY_CHECK_IN_DUE })

                fixture.clock.advance(Duration.ofMinutes(16)) // 41 min: due 30 + grace 10 passed
                fixture.alerts.tick()
                fixture.alerts.tick()
                assertEquals(1, fixture.publisher.kinds(member).count { it == NotificationKind.SAFETY_OVERDUE_SELF })
                assertEquals(1, fixture.publisher.kinds(partner).count { it == NotificationKind.SAFETY_PARTNER_OVERDUE })
                val overdue = fixture.mailer.sent.filter { it.subject == "Sam hasn't checked in yet" }
                assertEquals(1, overdue.size)
                assertTrue("Please try calling me." in overdue.single().body)
                assertEquals("overdue", fixture.service.overview(member).share?.status)

                val after = fixture.service.checkIn(member, SafetyCheckInRequestDto(nextCheckInMinutes = 60))
                assertEquals("ok", after.status)
                assertEquals(1, fixture.publisher.kinds(partner).count { it == NotificationKind.SAFETY_PARTNER_OK })
                fixture.alerts.tick()
                assertEquals(1, fixture.mailer.sent.count { it.subject == "Sam has checked in" })
            }
        }

        "ending the night kills the link, and an unsubscribed contact can't be added again" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val member = dataSource.insertSafetyUser()
                val request =
                    StartSafetyShareRequestDto(
                        checkInMinutes = 60,
                        contacts = listOf(SafetyContactInputDto(email = "friend@example.com")),
                    )
                fixture.service.start(member, request)
                fixture.alerts.tick()
                val token = assertNotNull(safetyTokenIn(fixture.mailer.sent.single().body))

                assertTrue(fixture.pages.unsubscribe(token))
                assertNull(fixture.pages.view(token))
                fixture.service.end(member)
                assertNull(fixture.service.overview(member).share)

                val error = assertFailsWith<SafetyException> { fixture.service.start(member, request) }
                assertEquals("SAFETY_CONTACT_OPTED_OUT", error.code)
            }
        }

        "an ended night still lets a contact opt out of everyone, and that survives the purge" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val member = dataSource.insertSafetyUser()
                fixture.service.start(
                    member,
                    StartSafetyShareRequestDto(
                        checkInMinutes = 60,
                        contacts = listOf(SafetyContactInputDto(email = "friend@example.com")),
                    ),
                )
                fixture.alerts.tick()
                val token = assertNotNull(safetyTokenIn(fixture.mailer.sent.single().body))
                fixture.service.end(member)
                assertNull(fixture.pages.view(token))
                assertTrue(fixture.pages.page(token) is SafetyPage.Ended)
                assertEquals(SafetyPage.NotFound, fixture.pages.page("not-a-token"))

                assertTrue(fixture.pages.unsubscribe(token, SafetyUnsubscribeScope.Everyone))
                assertEquals(SafetyPage.NotFound, fixture.pages.page(token))

                // Purged a day later; the global opt-out stays, so nobody can add the address again.
                fixture.clock.advance(Duration.ofHours(25))
                fixture.alerts.tick()
                assertEquals(0, dataSource.countSafetyShares())
                val someoneElse = dataSource.insertSafetyUser()
                val error = assertFailsWith<SafetyException> { fixture.service.start(someoneElse, fixture.withContact("friend@example.com")) }
                assertEquals("SAFETY_CONTACT_OPTED_OUT", error.code)
            }
        }

        "contacts are refused without a mailer, partner sharing needs a partner, and a night needs someone" {
            runBlocking {
                val fixture = SafetyFixture(dataSource, contactsAvailable = false)
                val member = dataSource.insertSafetyUser()
                val withContact =
                    StartSafetyShareRequestDto(
                        checkInMinutes = 60,
                        contacts = listOf(SafetyContactInputDto(email = "friend@example.com")),
                    )
                assertEquals("SAFETY_CONTACTS_UNAVAILABLE", assertFailsWith<SafetyException> { fixture.service.start(member, withContact) }.code)
                val withPartner = StartSafetyShareRequestDto(checkInMinutes = 60, shareWithPartner = true)
                assertEquals("SAFETY_NO_LINKED_PARTNER", assertFailsWith<SafetyException> { fixture.service.start(member, withPartner) }.code)
                val nobody = StartSafetyShareRequestDto(checkInMinutes = 60)
                assertEquals("SAFETY_NOBODY_TO_SHARE_WITH", assertFailsWith<SafetyException> { fixture.service.start(member, nobody) }.code)
                val badName = StartSafetyShareRequestDto(nickname = "www.spam.example", checkInMinutes = 60, shareWithPartner = true)
                assertEquals("INVALID_SAFETY_NAME", assertFailsWith<SafetyException> { fixture.service.start(member, badName) }.code)
            }
        }

        "the night expires after 12 hours and is purged a day later" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val member = dataSource.insertSafetyUser()
                val partner = dataSource.insertSafetyUser()
                dataSource.linkSafetyPartners(member, partner)
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 240, shareWithPartner = true))

                fixture.clock.advance(Duration.ofHours(12).plusMinutes(1))
                assertNull(fixture.service.overview(member).share)
                assertEquals(1, fixture.alerts.tick().expired)
                fixture.clock.advance(Duration.ofHours(25))
                assertEquals(1, fixture.alerts.tick().purged)
                assertEquals(0, dataSource.countSafetyShares())
            }
        }
    })

private class SafetyFixture(
    dataSource: DataSource,
    contactsAvailable: Boolean = true,
) {
    val clock = SafetyTestClock(Instant.parse("2026-11-30T21:00:00Z"))
    val publisher = SafetyRecordingPublisher()
    val mailer = SafetyRecordingMailer()
    private val repository = JdbcSafetyCheckInRepository(dataSource)
    private val crypto = SafetyContactCrypto("safety-test-key")
    val service =
        SafetyCheckInService(
            repository = repository,
            crypto = crypto,
            notificationPublisher = publisher,
            rateLimitService = null,
            contactsAvailable = contactsAvailable,
            clock = clock,
        )
    val alerts =
        SafetyCheckInAlerts(
            repository = repository,
            crypto = crypto,
            mailer = mailer,
            notificationPublisher = publisher,
            linkBaseUrl = "https://api.test",
            clock = clock,
        )
    val pages = SafetyStatusPageService(repository, clock)

    fun withContact(email: String): StartSafetyShareRequestDto =
        StartSafetyShareRequestDto(
            checkInMinutes = 60,
            contacts = listOf(SafetyContactInputDto(email = email)),
        )
}

private class SafetyTestClock(
    private var now: Instant,
) : Clock() {
    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}

private class SafetyRecordingPublisher : NotificationPublisher {
    val drafts = mutableListOf<NotificationEventDraft>()

    override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
        drafts.add(notification)
        return null
    }

    fun kinds(recipient: UUID): List<String> = drafts.filter { it.recipientUserId == recipient }.map { it.kind }
}

private class SafetyRecordingMailer : SafetyMailer {
    val sent = mutableListOf<SafetyEmail>()
    override val isConfigured: Boolean = true

    override suspend fun send(email: SafetyEmail) {
        sent.add(email)
    }
}

private fun safetyTokenIn(body: String): String? = Regex("/safety/([A-Za-z0-9_-]{43})").find(body)?.groupValues?.get(1)

/** A member with a profile named [name]; photo-verified unless [verified] is false (contacts need it). */
private fun DataSource.insertSafetyUser(
    name: String = "Sam",
    verified: Boolean = true,
): UUID {
    val userId = UUID.randomUUID()
    connection.use { connection ->
        connection.prepareStatement("INSERT INTO users (id, status) VALUES (?, 'active')").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        connection
            .prepareStatement(
                """
                INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status, face_photo_verified_at)
                VALUES (?, ?, 30, 'single', 'approved', 'visible', ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setString(2, name)
                statement.setTimestamp(3, if (verified) java.sql.Timestamp.from(Instant.parse("2026-11-01T00:00:00Z")) else null)
                statement.executeUpdate()
            }
    }
    return userId
}

private fun DataSource.linkSafetyPartners(
    userId: UUID,
    linkedUserId: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
                VALUES (?, ?, ?, 'active', now())
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setObject(3, linkedUserId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.countSafetyShares(): Int =
    connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM safety_shares").use { statement ->
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }
