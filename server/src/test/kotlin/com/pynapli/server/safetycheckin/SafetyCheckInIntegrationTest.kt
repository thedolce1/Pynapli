package com.pynapli.server.safetycheckin

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.SafetyException
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TonightSessionService
import com.pynapli.server.tonight.checkin.JdbcTonightCheckInRepository
import com.pynapli.server.tonight.venues.insertVenue
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import io.kotest.core.spec.style.StringSpec
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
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

        "sharing a night pushes the partner, who sees it in the app under the nickname" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, partner) = dataSource.linkedSafetyPair()

                val share = fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60, nickname = "Bunny"))
                assertEquals("ok", share.status)
                assertTrue(share.partnerIncluded)
                assertEquals("Sam", share.displayName)
                assertEquals(listOf(NotificationKind.SAFETY_PARTNER_SHARED), fixture.publisher.kinds(partner))
                val watched =
                    fixture.service
                        .overview(partner)
                        .watching
                        .single()
                assertEquals("Bunny", watched.displayName)
                assertNull(watched.areaLabel)
                assertTrue(fixture.service.overview(member).hasLinkedPartner)
            }
        }

        "without a partner a night is a personal timer: only the member is reminded and alerted" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val single = dataSource.insertSafetyUser()
                assertFalse(fixture.service.overview(single).hasLinkedPartner)

                // Partner-only options are ignored, a bad nickname included.
                val share = fixture.service.start(single, StartSafetyShareRequestDto(checkInMinutes = 30, nickname = "www.spam.example", shareArea = true))
                assertFalse(share.partnerIncluded)
                assertFalse(share.shareArea)
                assertNull(share.nickname)

                fixture.clock.advance(Duration.ofMinutes(25))
                fixture.alerts.tick()
                fixture.clock.advance(Duration.ofMinutes(16))
                fixture.alerts.tick()
                fixture.alerts.tick()
                fixture.service.checkIn(single, SafetyCheckInRequestDto())
                fixture.service.end(single)

                assertEquals(
                    listOf(NotificationKind.SAFETY_CHECK_IN_DUE, NotificationKind.SAFETY_OVERDUE_SELF),
                    fixture.publisher.kinds(single),
                )
                assertTrue(fixture.publisher.drafts.all { it.recipientUserId == single })
            }
        }

        "a shared night needs a valid nickname and interval, one at a time" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, _) = dataSource.linkedSafetyPair()
                assertEquals(
                    "INVALID_SAFETY_NAME",
                    assertFailsWith<SafetyException> { fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60, nickname = "www.spam.example")) }.code,
                )
                assertEquals(
                    "INVALID_SAFETY_CHECK_IN_TIME",
                    assertFailsWith<SafetyException> { fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 5)) }.code,
                )
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60))
                assertEquals(
                    "SAFETY_SHARE_ALREADY_ACTIVE",
                    assertFailsWith<SafetyException> { fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60)) }.code,
                )
            }
        }

        "a missed check-in reminds, then alerts the member and partner once, and I'm OK tells the partner" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, partner) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 30))

                fixture.clock.advance(Duration.ofMinutes(25))
                fixture.alerts.tick()
                assertEquals(1, fixture.publisher.kinds(member).count { it == NotificationKind.SAFETY_CHECK_IN_DUE })

                fixture.clock.advance(Duration.ofMinutes(16)) // 41 min: due 30 + grace 10 passed
                fixture.alerts.tick()
                fixture.alerts.tick()
                assertEquals(1, fixture.publisher.kinds(member).count { it == NotificationKind.SAFETY_OVERDUE_SELF })
                assertEquals(1, fixture.publisher.kinds(partner).count { it == NotificationKind.SAFETY_PARTNER_OVERDUE })
                assertEquals(
                    "overdue",
                    fixture.service
                        .overview(member)
                        .share
                        ?.status,
                )
                assertEquals(
                    "overdue",
                    fixture.service
                        .overview(partner)
                        .watching
                        .single()
                        .status,
                )

                val after = fixture.service.checkIn(member, SafetyCheckInRequestDto(nextCheckInMinutes = 60))
                assertEquals("ok", after.status)
                assertEquals(1, fixture.publisher.kinds(partner).count { it == NotificationKind.SAFETY_PARTNER_OK })
            }
        }

        "overdue pushes lost before they were queued are queued on a later tick" {
            runBlocking {
                val failing = SafetyRecordingPublisher(failWrites = true)
                val fixture = SafetyFixture(dataSource, publisher = failing)
                val (member, partner) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 15))

                fixture.clock.advance(Duration.ofMinutes(26))
                fixture.alerts.tick() // claimed; the outbox write fails, so the marker stays
                assertTrue(failing.kinds(partner).none { it == NotificationKind.SAFETY_PARTNER_OVERDUE })

                failing.failWrites = false
                fixture.alerts.tick()
                fixture.alerts.tick()
                assertEquals(1, failing.kinds(partner).count { it == NotificationKind.SAFETY_PARTNER_OVERDUE })
                assertEquals(1, failing.kinds(member).count { it == NotificationKind.SAFETY_OVERDUE_SELF })
            }
        }

        "the last stretch keeps its alert inside the night, or says it can't" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, _) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 240))
                fixture.clock.advance(Duration.ofHours(11))
                val pulled = fixture.service.checkIn(member, SafetyCheckInRequestDto(nextCheckInMinutes = 60))
                assertEquals(Instant.parse(pulled.endsAt).minus(Duration.ofMinutes(15)), Instant.parse(pulled.checkInDueAt))
                assertTrue(pulled.alertCovered)

                fixture.clock.advance(Duration.ofMinutes(40)) // 20 minutes left
                val uncovered = fixture.service.checkIn(member, SafetyCheckInRequestDto(nextCheckInMinutes = 30))
                assertFalse(uncovered.alertCovered)
            }
        }

        "the partner's area is the 2 km zone with no update time, only when shared" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, partner) = dataSource.linkedSafetyPair()
                dataSource.placeSafetyUser(member, latitude = 43.6712, longitude = -79.4123)
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60, shareArea = true))

                val area =
                    assertNotNull(
                        fixture.service
                            .overview(partner)
                            .watching
                            .single()
                            .areaLabel,
                    )
                assertTrue(area.startsWith("Within about 2 km of 43.6"), area)
                assertFalse("updated" in area, area)
                // The member's own view never carries a location.
                assertTrue(
                    fixture.service
                        .overview(member)
                        .share!!
                        .shareArea,
                )
            }
        }

        "T4b: the partner sees the venue only while the toggle is on, and never after check-out" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, partner) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60))
                val venue = dataSource.insertVenue("Club Nyx Velvet", 48.8566, 2.3522, "active")
                val session = dataSource.insertLiveSafetySession(member, fixture.clock.instant())
                dataSource.insertSafetyVenueCheckIn(session, venue, member, fixture.clock.instant())

                suspend fun areaLine(): String? =
                    fixture.service
                        .overview(partner)
                        .watching
                        .single()
                        .areaLabel
                assertNull(areaLine(), "checked in, toggle off: nothing")

                dataSource.setSafetyVenueShare(session, true)
                assertEquals("At Club Nyx Velvet", areaLine())

                JdbcTonightCheckInRepository(dataSource).checkOut(member)
                assertNull(areaLine(), "gone the moment the check-in ends")
            }
        }

        "the night expires after 12 hours and is purged a day later" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, _) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 240))

                fixture.clock.advance(Duration.ofHours(12).plusMinutes(1))
                assertNull(fixture.service.overview(member).share)
                assertEquals(1, fixture.alerts.tick().expired)
                fixture.clock.advance(Duration.ofHours(25))
                assertEquals(1, fixture.alerts.tick().purged)
                assertEquals(0, dataSource.countSafetyShares())
            }
        }

        "quick exit ends the Tonight session at once and the shared night keeps running" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, _) = dataSource.linkedSafetyPair()
                val subscriptions = mockk<SubscriptionService>()
                coEvery { subscriptions.getPolicy(any()) } returns safetyTestPolicy()
                val tonight = TonightSessionService(repository = JdbcTonightSessionRepository(dataSource), subscriptionService = subscriptions)
                tonight.propose(member, ProposeTonightSessionRequestDto())
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60))

                assertNull(tonight.quickExit(member).session)
                assertNull(tonight.current(member).session)
                assertNull(tonight.quickExit(member).session) // idempotent
                assertNotNull(fixture.service.overview(member).share)
            }
        }

        "account deletion removes the member's nights" {
            runBlocking {
                val fixture = SafetyFixture(dataSource)
                val (member, partner) = dataSource.linkedSafetyPair()
                fixture.service.start(member, StartSafetyShareRequestDto(checkInMinutes = 60))
                dataSource.connection.use { it.deleteSafetyCheckInDataOf(member) }
                assertEquals(0, dataSource.countSafetyShares())
                assertTrue(
                    fixture.service
                        .overview(partner)
                        .watching
                        .isEmpty(),
                )
            }
        }
    })

private class SafetyFixture(
    dataSource: DataSource,
    val publisher: SafetyRecordingPublisher = SafetyRecordingPublisher(),
) {
    val clock = SafetyTestClock(Instant.parse("2026-11-30T21:00:00Z"))
    private val repository = JdbcSafetyCheckInRepository(dataSource)
    val service = SafetyCheckInService(repository = repository, notificationPublisher = publisher, rateLimitService = null, clock = clock)
    val alerts = SafetyCheckInAlerts(repository = repository, notificationPublisher = publisher, clock = clock)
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

private class SafetyRecordingPublisher(
    var failWrites: Boolean = false,
) : NotificationPublisher {
    val drafts = mutableListOf<NotificationEventDraft>()

    override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
        drafts.add(notification)
        return null
    }

    override suspend fun enqueueOrThrow(notification: NotificationEventDraft): NotificationOutboxRecord? {
        if (failWrites) throw IllegalStateException("outbox unavailable")
        return enqueue(notification)
    }

    fun kinds(recipient: UUID): List<String> = drafts.filter { it.recipientUserId == recipient }.map { it.kind }
}

private fun safetyTestPolicy(): EntitlementPolicy =
    EntitlementPolicy(
        tier = SubscriptionTier.SELECT,
        activityRevealLimit = Int.MAX_VALUE,
        advancedFiltersAllowed = true,
        gridPageLimit = 60,
        gridResultDepthLimit = 60,
        psyncMaxDeckSize = 50,
    )

/** A member with a profile named [name]. */
private fun DataSource.insertSafetyUser(name: String = "Sam"): UUID {
    val userId = UUID.randomUUID()
    connection.use { connection ->
        connection.prepareStatement("INSERT INTO users (id, status) VALUES (?, 'active')").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        connection
            .prepareStatement(
                """
                INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
                VALUES (?, ?, 30, 'single', 'approved', 'visible')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setString(2, name)
                statement.executeUpdate()
            }
    }
    return userId
}

/** Two members with an active partner link: (member "Sam", partner "Alex"). */
private fun DataSource.linkedSafetyPair(): Pair<UUID, UUID> {
    val member = insertSafetyUser("Sam")
    val partner = insertSafetyUser("Alex")
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
                VALUES (?, ?, ?, 'active', now())
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, member)
                statement.setObject(3, partner)
                statement.executeUpdate()
            }
    }
    return member to partner
}

private fun DataSource.placeSafetyUser(
    userId: UUID,
    latitude: Double,
    longitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO user_locations (user_id, geom, location_source) VALUES (?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, 'gps')",
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setDouble(2, longitude)
                statement.setDouble(3, latitude)
                statement.executeUpdate()
            }
    }
}

/** T4b: a live solo Tonight session for [owner] around [now] (the fixture clock). */
private fun DataSource.insertLiveSafetySession(
    owner: UUID,
    now: Instant,
): UUID {
    val sessionId = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, status, created_at, started_at, expires_at
                )
                VALUES (?, ?, 'solo', 'solo', 'public_meet_first', true, 'active', ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, owner)
                statement.setTimestamp(3, Timestamp.from(now))
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setTimestamp(5, Timestamp.from(now.plus(Duration.ofHours(2))))
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                "INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at) VALUES (?, ?, 'owner', 'approved', now())",
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, owner)
                statement.executeUpdate()
            }
    }
    return sessionId
}

/** T4b: a live venue check-in on [sessionId], toggle off. */
private fun DataSource.insertSafetyVenueCheckIn(
    sessionId: UUID,
    venueId: UUID,
    owner: UUID,
    now: Instant,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_venue_check_ins (
                    session_id, venue_id, owner_user_id, status, checked_in_at, visible_from, hard_expires_at, previous_verified_only
                )
                VALUES (?, ?, ?, 'live', ?, ?, ?, false)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, venueId)
                statement.setObject(3, owner)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setTimestamp(5, Timestamp.from(now.plus(Duration.ofMinutes(15))))
                statement.setTimestamp(6, Timestamp.from(now.plus(Duration.ofHours(6))))
                statement.executeUpdate()
            }
    }
}

private fun DataSource.setSafetyVenueShare(
    sessionId: UUID,
    share: Boolean,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE tonight_venue_check_ins SET share_venue_with_partner = ? WHERE session_id = ?").use { statement ->
            statement.setBoolean(1, share)
            statement.setObject(2, sessionId)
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
