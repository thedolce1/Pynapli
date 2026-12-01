package com.pynapli.server.tonight.venues

import com.pynapli.server.location.DirectoryPlaceSearchProvider
import com.pynapli.server.location.JdbcTravelPlaceRepository
import com.pynapli.server.moderation.ModerationException
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.shared.network.dto.ReportTonightVenueClosedRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyResponseDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TonightVenueIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "the OSM loader upserts: new venues wait for review, changes go back to review, missing ones are flagged, decisions survive" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)

                val first = fixture.load("v1", "node\t1\tClub A\t43.66\t-79.39", "way\t2\tClub B\t43.67\t-79.40")
                assertEquals(2, first?.inserted)
                val a = fixture.osmVenue("node", 1)
                val b = fixture.osmVenue("way", 2)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, a.status)
                assertEquals("Toronto", a.cityName)
                assertEquals("CA", a.countryCode)
                assertEquals("swinger_club", a.kind)

                fixture.moderation.approve(a.id.toString(), "ops-1", "checked the club")
                fixture.moderation.reject(b.id.toString(), "ops-1", "not a club")

                // The same version again is skipped.
                assertNull(fixture.load("v1", "node\t1\tClub A\t43.66\t-79.39"))

                // v2: A renamed in OSM, B unchanged, C new.
                val second =
                    fixture.load(
                        "v2",
                        "node\t1\tClub A Renamed\t43.66\t-79.39",
                        "way\t2\tClub B\t43.67\t-79.40",
                        "node\t3\tClub C\t43.68\t-79.41",
                    )
                assertEquals(1, second?.inserted)
                assertEquals(1, second?.changed)
                val changedA = fixture.osmVenue("node", 1)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, changedA.status)
                assertEquals("Club A Renamed", changedA.name)
                assertNotNull(changedA.osmChangedAt)
                assertEquals(TonightVenueRules.STATUS_REJECTED, fixture.osmVenue("way", 2).status)
                val c = fixture.osmVenue("node", 3)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, c.status)

                // An admin edit is not undone by a dataset that did not change the venue.
                fixture.moderation.approve(c.id.toString(), "ops-1", "checked")
                fixture.moderation.edit(c.id.toString(), AdminTonightVenueEditRequestDto(name = "Club C (Lounge)"), "ops-1", "proper name")

                // v3: A gone from OSM. It is flagged, not removed and not re-decided.
                val third = fixture.load("v3", "way\t2\tClub B\t43.67\t-79.40", "node\t3\tClub C\t43.68\t-79.41")
                assertEquals(1, third?.missing)
                val missingA = fixture.osmVenue("node", 1)
                assertNotNull(missingA.osmMissingAt)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, missingA.status)
                val editedC = fixture.osmVenue("node", 3)
                assertEquals(TonightVenueRules.STATUS_ACTIVE, editedC.status)
                assertEquals("Club C (Lounge)", editedC.name)

                // An empty dataset is a failed export: nothing is marked missing.
                assertEquals(0, fixture.load("v4")?.missing)
                assertNull(fixture.osmVenue("node", 3).osmMissingAt)

                // A comes back: the missing flag clears.
                val fifth = fixture.load("v5", "node\t1\tClub A Renamed\t43.66\t-79.39", "node\t3\tClub C\t43.68\t-79.41")
                assertEquals(1, fifth?.reappeared)
                assertNull(fixture.osmVenue("node", 1).osmMissingAt)
            }
        }

        "nearby lists only active venues within the snapped radius, with a coarse distance and never the viewer's point" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val viewer = dataSource.insertVenueUser()
                dataSource.placeUser(viewer, 43.6532, -79.3832)
                val near = dataSource.insertVenue("Near Club", 43.6520, -79.3870, TonightVenueRules.STATUS_ACTIVE)
                dataSource.insertVenue("Pending Club", 43.6600, -79.3900, TonightVenueRules.STATUS_PENDING_REVIEW)
                dataSource.insertVenue("Closed Club", 43.6600, -79.3900, TonightVenueRules.STATUS_CLOSED)
                dataSource.insertVenue("Montreal Club", 45.5017, -73.5673, TonightVenueRules.STATUS_ACTIVE)

                val response = fixture.service.nearby(viewer, TonightVenueNearbyRequestDto(radiusMeters = 1_000_000))
                assertEquals(50_000, response.radiusMeters)
                assertEquals(listOf(near.toString()), response.items.map { it.venueId })
                val item = response.items.single()
                // About 0.8 km cell to cell reads as the smallest public bucket.
                assertEquals("1.0 km", item.distanceLabel)
                assertTrue(response.attribution.contains("OpenStreetMap"))
                val json = Json.encodeToString(TonightVenueNearbyResponseDto.serializer(), response)
                assertFalse(json.contains("43.65"), "the viewer's point is never echoed")
                assertFalse(json.contains("-79.38"), "the viewer's point is never echoed")
                assertFalse(json.contains("43.652"), "the venue's exact point is not sent either")

                // A radius below 2 km snaps up to the 2 km step; a member with no location gets nothing.
                assertEquals(2_000, fixture.service.nearby(viewer, TonightVenueNearbyRequestDto(radiusMeters = 10)).radiusMeters)
                val nowhere = dataSource.insertVenueUser()
                assertTrue(fixture.service.nearby(nowhere, TonightVenueNearbyRequestDto()).items.isEmpty())
            }
        }

        "a suggestion takes no coordinates and no nightclub kind, and resolves the city server-side" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val member = dataSource.insertVenueUser()
                val valid =
                    buildJsonObject {
                        put("name", "Club Eden")
                        put("cityPlaceId", "dir:43.65000,-79.38000")
                        put("kind", "lifestyle_bar")
                        put("website", "https://clubeden.example.com")
                        put("osmUrl", "https://www.openstreetmap.org/node/123456")
                        put("note", "Couples nights on Fridays")
                    }
                val withPoint = JsonObject(valid + mapOf("latitude" to Json.parseToJsonElement("43.66")))
                assertEquals("INVALID_TONIGHT_VENUE_SUGGESTION", assertFailsWith<TonightSessionException> { fixture.service.suggest(member, withPoint) }.code)
                val nightclub = JsonObject(valid + mapOf("kind" to Json.parseToJsonElement("\"nightclub\"")))
                assertEquals("INVALID_TONIGHT_VENUE_SUGGESTION", assertFailsWith<TonightSessionException> { fixture.service.suggest(member, nightclub) }.code)
                val mapLink = JsonObject(valid + mapOf("osmUrl" to Json.parseToJsonElement("\"https://www.openstreetmap.org/#map=18/43.66/-79.39\"")))
                assertEquals("INVALID_TONIGHT_VENUE_SUGGESTION", assertFailsWith<TonightSessionException> { fixture.service.suggest(member, mapLink) }.code)
                assertEquals(
                    "INVALID_TONIGHT_VENUE_SUGGESTION",
                    assertFailsWith<TonightSessionException> {
                        fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club Eden", cityPlaceId = "dir:10.00000,10.00000", kind = "swinger_club"))
                    }.code,
                )

                val accepted = fixture.service.suggest(member, valid)
                assertEquals("pending", accepted.status)
                val stored = fixture.repository.suggestionById(UUID.fromString(accepted.suggestionId))
                assertNotNull(stored)
                assertEquals("Toronto", stored.cityName)
                assertEquals(member, stored.suggestedByUserId)
            }
        }

        "closure reports dedupe per member and flag the venue at three, without hiding it" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val venue = dataSource.insertVenue("Club Z", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                val members = List(3) { dataSource.insertVenueUser() }

                fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(venue.toString()))
                fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(venue.toString()))
                fixture.service.reportClosed(members[1], ReportTonightVenueClosedRequestDto(venue.toString()))
                assertEquals(2, fixture.repository.byId(venue)?.closedReportCount)
                assertNull(fixture.repository.byId(venue)?.closureFlaggedAt)

                fixture.service.reportClosed(members[2], ReportTonightVenueClosedRequestDto(venue.toString()))
                val flagged = fixture.repository.byId(venue)
                assertEquals(3, flagged?.closedReportCount)
                assertNotNull(flagged?.closureFlaggedAt)
                assertEquals(TonightVenueRules.STATUS_ACTIVE, flagged?.status)
                assertTrue(fixture.moderation.list(null, "true", null).items.any { it.id == venue.toString() })

                // Tokens only: no member id is stored.
                val tokens = dataSource.closureTokens(venue)
                assertEquals(3, tokens.size)
                members.forEach { member -> assertTrue(tokens.none { it.contains(member.toString()) }) }

                // Only active venues can be reported.
                val pending = dataSource.insertVenue("Club P", 43.66, -79.39, TonightVenueRules.STATUS_PENDING_REVIEW)
                assertEquals(
                    "TONIGHT_VENUE_NOT_FOUND",
                    assertFailsWith<TonightSessionException> { fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(pending.toString())) }.code,
                )

                // Closing answers the reports: their tokens go.
                fixture.moderation.close(venue.toString(), "ops-2", "confirmed closed")
                assertTrue(dataSource.closureTokens(venue).isEmpty())
                assertEquals(1, dataSource.auditCount("tonight_venue.close", venue))
            }
        }

        "admin decisions need a reason, write audit rows, and drop the suggester" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val member = dataSource.insertVenueUser()
                val first = fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club One", cityPlaceId = "dir:43.65000,-79.38000", kind = "sauna_club"))
                val second = fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club Two", cityPlaceId = "dir:43.65000,-79.38000", kind = "party_venue"))

                assertEquals(
                    "MODERATION_REASON_REQUIRED",
                    assertFailsWith<ModerationException> {
                        fixture.moderation.approveSuggestion(first.suggestionId, AdminTonightVenueSuggestionApproveRequestDto(43.66, -79.39), "ops-1", " ")
                    }.code,
                )

                val approved =
                    fixture.moderation.approveSuggestion(first.suggestionId, AdminTonightVenueSuggestionApproveRequestDto(43.66, -79.39), "ops-1", "verified website")
                assertEquals("approved", approved.suggestion.status)
                val venue = assertNotNull(approved.venue)
                assertEquals("active", venue.status)
                assertEquals("pynapli", venue.source)
                assertEquals("Club One", venue.name)
                assertEquals("sauna_club", venue.kind)
                assertEquals("Toronto", venue.cityName)
                assertNull(fixture.repository.suggestionById(UUID.fromString(first.suggestionId))?.suggestedByUserId)
                assertEquals(1, dataSource.auditCount("tonight_venue_suggestion.approve", UUID.fromString(first.suggestionId)))

                fixture.moderation.rejectSuggestion(second.suggestionId, "ops-1", "private party")
                assertNull(fixture.repository.suggestionById(UUID.fromString(second.suggestionId))?.suggestedByUserId)
                assertEquals(1, dataSource.auditCount("tonight_venue_suggestion.reject", UUID.fromString(second.suggestionId)))
                assertEquals(
                    "TONIGHT_VENUE_SUGGESTION_NOT_PENDING",
                    assertFailsWith<ModerationException> { fixture.moderation.rejectSuggestion(second.suggestionId, "ops-1", "again") }.code,
                )

                // Close, reopen; a rejected-only transition from active is a conflict.
                val venueId = UUID.fromString(venue.id)
                assertEquals("closed", fixture.moderation.close(venue.id, "ops-1", "closed for good").status)
                assertEquals("active", fixture.moderation.reopen(venue.id, "ops-1", "reopened").status)
                assertEquals("TONIGHT_VENUE_STATE_CONFLICT", assertFailsWith<ModerationException> { fixture.moderation.reject(venue.id, "ops-1", "nope") }.code)
                assertEquals("TONIGHT_VENUE_NOT_FOUND", assertFailsWith<ModerationException> { fixture.moderation.close(UUID.randomUUID().toString(), "ops-1", "x") }.code)
                assertEquals(1, dataSource.auditCount("tonight_venue.close", venueId))
                assertEquals(1, dataSource.auditCount("tonight_venue.reopen", venueId))

                // Account deletion drops a member's still-pending suggestion.
                val third = fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club Three", cityPlaceId = "dir:43.65000,-79.38000", kind = "swinger_club"))
                dataSource.connection.use { it.eraseTonightVenueDataOf(member) }
                assertNull(fixture.repository.suggestionById(UUID.fromString(third.suggestionId)))
                assertNotNull(fixture.repository.suggestionById(UUID.fromString(first.suggestionId)))
            }
        }

        "rate limits: 5 suggestions a day, 10 closure reports a day, 120 nearby lists an hour" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val member = dataSource.insertVenueUser()
                repeat(5) { index ->
                    fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club $index", cityPlaceId = "dir:43.65000,-79.38000", kind = "swinger_club"))
                }
                assertEquals(
                    "RATE_LIMITED",
                    assertFailsWith<TonightSessionException> {
                        fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club 6", cityPlaceId = "dir:43.65000,-79.38000", kind = "swinger_club"))
                    }.code,
                )

                val venue = dataSource.insertVenue("Club R", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                repeat(10) { fixture.service.reportClosed(member, ReportTonightVenueClosedRequestDto(venue.toString())) }
                assertEquals(
                    "RATE_LIMITED",
                    assertFailsWith<TonightSessionException> { fixture.service.reportClosed(member, ReportTonightVenueClosedRequestDto(venue.toString())) }.code,
                )

                repeat(120) { fixture.service.nearby(member, TonightVenueNearbyRequestDto()) }
                assertEquals(
                    "RATE_LIMITED",
                    assertFailsWith<TonightSessionException> { fixture.service.nearby(member, TonightVenueNearbyRequestDto()) }.code,
                )
            }
        }
    })

private class VenueFixture(
    private val dataSource: DataSource,
) {
    val repository = JdbcTonightVenueRepository(dataSource)
    val service =
        TonightVenueService(
            repository = repository,
            placeSearchProvider = DirectoryPlaceSearchProvider(JdbcTravelPlaceRepository(dataSource)),
            reportTokens = TonightVenueReportTokens("test-venue-report-key"),
            rateLimitService = RateLimitService(CountingRateLimitRepository()),
        )
    val moderation = TonightVenueModerationService(repository)
    private val loader = TonightVenueDatasetLoader(repository)

    fun load(
        version: String,
        vararg rows: String,
    ): TonightVenueUpsertSummary? {
        val text = (listOf("#pynapli-tonight-venues version=$version source=OpenStreetMap") + rows).joinToString("\n")
        return loader.load(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
    }

    suspend fun osmVenue(
        osmType: String,
        osmId: Long,
    ): TonightVenueRecord =
        repository
            .list(status = null, flaggedOnly = false, limit = 200)
            .single { it.osmType == osmType && it.osmId == osmId }
}

private fun DataSource.insertVenueUser(): UUID {
    val userId = UUID.randomUUID()
    connection.use { connection ->
        connection.prepareStatement("INSERT INTO users (id, status) VALUES (?, 'active')").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
    return userId
}

private fun DataSource.placeUser(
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

private fun DataSource.insertCity(
    name: String,
    countryCode: String,
    latitude: Double,
    longitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO travel_places (kind, country_code, name, ascii_name, latitude, longitude, population)
                VALUES ('city', ?, ?, ?, ?, ?, 1000000)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, countryCode)
                statement.setString(2, name)
                statement.setString(3, name)
                statement.setDouble(4, latitude)
                statement.setDouble(5, longitude)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertVenue(
    name: String,
    latitude: Double,
    longitude: Double,
    status: String,
): UUID {
    val id = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_venues (id, source, name, kind, latitude, longitude, geom, status)
                VALUES (?, 'pynapli', ?, 'swinger_club', ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setString(2, name)
                statement.setDouble(3, latitude)
                statement.setDouble(4, longitude)
                statement.setDouble(5, longitude)
                statement.setDouble(6, latitude)
                statement.setString(7, status)
                statement.executeUpdate()
            }
    }
    return id
}

private fun DataSource.closureTokens(venueId: UUID): List<String> =
    connection.use { connection ->
        connection.prepareStatement("SELECT reporter_token FROM tonight_venue_closure_reports WHERE venue_id = ?").use { statement ->
            statement.setObject(1, venueId)
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

private fun DataSource.auditCount(
    action: String,
    targetId: UUID,
): Int =
    connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM admin_audit_log WHERE action = ? AND target_id = ?").use { statement ->
            statement.setString(1, action)
            statement.setObject(2, targetId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }
