package com.pynapli.server.tonight.venues

import com.pynapli.server.location.DirectoryPlaceSearchProvider
import com.pynapli.server.location.JdbcTravelPlaceRepository
import com.pynapli.server.location.PlaceCandidate
import com.pynapli.server.location.PlaceSearchProvider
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TonightVenueIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "the OSM loader upserts without touching live values; admin edits and decisions survive" {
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

                fixture.approve(a.id)
                fixture.moderation.reject(b.id.toString(), "ops-1", "not a club")
                fixture.moderation.edit(a.id.toString(), AdminTonightVenueEditRequestDto(name = "Club A (Lounge)"), "ops-1", "proper name")

                // The same version again is skipped.
                assertNull(fixture.load("v1", "node\t1\tClub A\t43.66\t-79.39"))

                // v2: OSM renames A. The admin's name stays live; OSM's goes to osm_name and A is reviewed.
                val second =
                    fixture.load(
                        "v2",
                        "node\t1\tClub A Renamed\t43.66\t-79.39",
                        "way\t2\tClub B\t43.67\t-79.40",
                        "node\t3\tClub C\t43.68\t-79.41",
                    )
                assertEquals(1, second?.inserted)
                assertEquals(1, second?.changed)
                val renamed = fixture.osmVenue("node", 1)
                assertEquals("Club A (Lounge)", renamed.name)
                assertEquals("Club A Renamed", renamed.osmName)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, renamed.status)
                assertNotNull(renamed.osmChangedAt)
                assertEquals(1, dataSource.auditCount("tonight_venue.osm_changed_review", a.id, TonightVenueRules.LOADER_ACTOR))
                assertEquals(TonightVenueRules.STATUS_REJECTED, fixture.osmVenue("way", 2).status)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, fixture.osmVenue("node", 3).status)

                fixture.approve(a.id)
                fixture.approve(fixture.osmVenue("node", 3).id)
                assertNull(fixture.osmVenue("node", 1).osmChangedAt, "a decision answers the flag")

                // v3: a 1 m nudge keeps A live and unflagged; only the stored OSM point moves.
                val third =
                    fixture.load(
                        "v3",
                        "node\t1\tClub A Renamed\t43.660009\t-79.39",
                        "way\t2\tClub B\t43.67\t-79.40",
                        "node\t3\tClub C\t43.68\t-79.41",
                    )
                assertEquals(1, third?.nudged)
                assertEquals(0, third?.changed)
                val nudged = fixture.osmVenue("node", 1)
                assertEquals(TonightVenueRules.STATUS_ACTIVE, nudged.status)
                assertNull(nudged.osmChangedAt)
                assertEquals(43.660009, nudged.osmLatitude)
                assertEquals(43.66, nudged.latitude)

                // v4: a 100 m move sends it back to review.
                val fourth =
                    fixture.load(
                        "v4",
                        "node\t1\tClub A Renamed\t43.660909\t-79.39",
                        "way\t2\tClub B\t43.67\t-79.40",
                        "node\t3\tClub C\t43.68\t-79.41",
                    )
                assertEquals(1, fourth?.changed)
                assertEquals(TonightVenueRules.STATUS_PENDING_REVIEW, fixture.osmVenue("node", 1).status)
                assertEquals(43.66, fixture.osmVenue("node", 1).latitude, "the live point waits for an admin edit")
                fixture.approve(a.id)

                // v5: A drops out of OSM. It is flagged, not removed and not re-decided.
                val fifth = fixture.load("v5", "way\t2\tClub B\t43.67\t-79.40", "node\t3\tClub C\t43.68\t-79.41")
                assertEquals(1, fifth?.missing)
                assertNotNull(fixture.osmVenue("node", 1).osmMissingAt)
                assertEquals(TonightVenueRules.STATUS_ACTIVE, fixture.osmVenue("node", 1).status)
                assertTrue(fixture.flaggedIds().contains(a.id.toString()))

                // Closing it answers the flag: it leaves the flagged list and later loads do not re-flag it.
                fixture.moderation.close(a.id.toString(), "ops-1", "closed for good")
                assertFalse(fixture.flaggedIds().contains(a.id.toString()))
                assertNull(fixture.osmVenue("node", 1).osmMissingAt)
                assertEquals(0, fixture.load("v6", "way\t2\tClub B\t43.67\t-79.40", "node\t3\tClub C\t43.68\t-79.41")?.missing)
                assertFalse(fixture.flaggedIds().contains(a.id.toString()))

                // An empty dataset is a failed export: nothing is flagged, and the next real dataset still
                // flags a venue that drops out of it (B here).
                assertEquals(0, fixture.load("v7")?.missing)
                assertEquals(1, fixture.load("v8", "node\t3\tClub C\t43.68\t-79.41")?.missing)
                assertNotNull(fixture.osmVenue("way", 2).osmMissingAt)

                // B comes back: the flag clears.
                assertEquals(1, fixture.load("v9", "way\t2\tClub B\t43.67\t-79.40", "node\t3\tClub C\t43.68\t-79.41")?.reappeared)
                assertNull(fixture.osmVenue("way", 2).osmMissingAt)
            }
        }

        "two loaders racing on the same version end with one copy and no error" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val rows = arrayOf("node\t1\tClub A\t43.66\t-79.39", "node\t2\tClub B\t43.67\t-79.40")
                val outcomes = List(2) { async(Dispatchers.IO) { fixture.load("race", *rows) } }.awaitAll()
                assertEquals(1, outcomes.count { it != null })
                assertEquals(2, fixture.repository.list(null, false, null, 50).size)
            }
        }

        "TSV escapes from jq are undone" {
            assertEquals("Club\\Lounge", TonightVenueDatasetLoader.unescapeTsv("Club\\\\Lounge"))
            assertEquals("Club  Lounge", TonightVenueDatasetLoader.unescapeTsv("Club\\t\\nLounge"))
            assertEquals("Club A", TonightVenueDatasetLoader.parseRow("node\t1\tClub A\t43.66\t-79.39")?.name)
        }

        "the flagged list is most recent flag first, with a cursor" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val older = dataSource.insertVenue("Club Old", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                val newer = dataSource.insertVenue("Club New", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                dataSource.insertVenue("Club Quiet", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                dataSource.setClosureFlag(older, Instant.now().minus(2, ChronoUnit.HOURS))
                dataSource.setClosureFlag(newer, Instant.now().minus(1, ChronoUnit.HOURS))

                val first = fixture.moderation.list(null, "true", "1")
                assertEquals(listOf(newer.toString()), first.items.map { it.id })
                val cursor = assertNotNull(first.nextCursor)
                val second = fixture.moderation.list(null, "true", "1", cursor)
                assertEquals(listOf(older.toString()), second.items.map { it.id })
                assertNull(second.nextCursor)
            }
        }

        "nearby lists only active venues in the snapped radius, coarse, and the same for anywhere in one cell" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val viewer = dataSource.insertVenueUser()
                dataSource.placeUser(viewer, 43.6532, -79.3832)
                val near = dataSource.insertVenue("Near Club", 43.6520, -79.3870, TonightVenueRules.STATUS_ACTIVE)
                dataSource.insertVenue("Mid Club", 43.7000, -79.4000, TonightVenueRules.STATUS_ACTIVE)
                dataSource.insertVenue("Pending Club", 43.6600, -79.3900, TonightVenueRules.STATUS_PENDING_REVIEW)
                dataSource.insertVenue("Closed Club", 43.6600, -79.3900, TonightVenueRules.STATUS_CLOSED)
                dataSource.insertVenue("Montreal Club", 45.5017, -73.5673, TonightVenueRules.STATUS_ACTIVE)

                val response = fixture.service.nearby(viewer, TonightVenueNearbyRequestDto(radiusMeters = 1_000_000))
                assertEquals(50_000, response.radiusMeters)
                assertEquals(near.toString(), response.items.first().venueId)
                assertEquals(2, response.items.size)
                val item = response.items.first()
                // About 0.8 km cell to cell reads as the smallest public bucket.
                assertEquals("1.0 km", item.distanceLabel)
                assertEquals(1_000, item.distanceBucketMeters)
                assertTrue(response.attribution.contains("OpenStreetMap"))
                val json = Json.encodeToString(TonightVenueNearbyResponseDto.serializer(), response)
                assertFalse(json.contains("43.65"), "the viewer's point is never echoed")
                assertFalse(json.contains("-79.38"), "the viewer's point is never echoed")
                assertFalse(json.contains("43.652"), "the venue's exact point is not sent either")

                // Another point in the same 0.01-degree cell gets exactly the same answer.
                val neighbour = dataSource.insertVenueUser()
                dataSource.placeUser(neighbour, 43.6548, -79.3815)
                assertEquals(response.items, fixture.service.nearby(neighbour, TonightVenueNearbyRequestDto(radiusMeters = 1_000_000)).items)

                // A radius below 2 km snaps up to the 2 km step; a member with no location gets nothing.
                assertEquals(2_000, fixture.service.nearby(viewer, TonightVenueNearbyRequestDto(radiusMeters = 10)).radiusMeters)
                val nowhere = dataSource.insertVenueUser()
                assertTrue(
                    fixture.service
                        .nearby(nowhere, TonightVenueNearbyRequestDto())
                        .items
                        .isEmpty(),
                )
            }
        }

        "a suggestion takes no coordinates, no map links, no nightclub kind, and resolves the city server-side" {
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

                fun withField(
                    key: String,
                    value: String,
                ): JsonObject = JsonObject(valid + mapOf(key to JsonPrimitive(value)))
                val refused =
                    listOf(
                        JsonObject(valid + mapOf("latitude" to JsonPrimitive(43.66))),
                        withField("kind", "nightclub"),
                        withField("osmUrl", "https://www.openstreetmap.org/#map=18/43.66/-79.39"),
                        withField("website", "https://maps.google.com/?q=club"),
                        withField("website", "https://www.google.com/maps/place/Club+Eden"),
                        withField("website", "https://goo.gl/maps/abc123"),
                        withField("website", "https://maps.app.goo.gl/abc123"),
                        withField("website", "https://www.openstreetmap.org/node/1"),
                        withField("website", "https://osm.org/go/abc"),
                        withField("website", "https://maps.apple.com/?ll=1,2"),
                        withField("website", "https://www.bing.com/maps?cp=1"),
                        withField("website", "https://waze.com/ul?navigate=yes"),
                        withField("website", "https://clubeden.example.com/find-us/43.6532,-79.3832"),
                        withField("note", "Ring at 43.6532, -79.3832"),
                        withField("name", "Club 43.6532 -79.3832"),
                    )
                refused.forEach { body ->
                    assertEquals(
                        "INVALID_TONIGHT_VENUE_SUGGESTION",
                        assertFailsWith<TonightSessionException> { fixture.service.suggest(member, body) }.code,
                        body.toString(),
                    )
                }
                assertEquals(
                    "INVALID_TONIGHT_VENUE_SUGGESTION",
                    assertFailsWith<TonightSessionException> {
                        fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club Eden", cityPlaceId = "dir:10.00000,10.00000", kind = "swinger_club"))
                    }.code,
                )
                // Refused bodies spent nothing: the member still has all five suggestions.
                assertTrue(
                    fixture.rateLimits.counts.values
                        .all { it == 0L },
                )

                val accepted = fixture.service.suggest(member, valid)
                assertEquals("pending", accepted.status)
                val stored = assertNotNull(fixture.repository.suggestionById(UUID.fromString(accepted.suggestionId)))
                assertEquals("Toronto", stored.cityName)
                assertEquals("dir:43.65000,-79.38000", stored.cityPlaceId)
                assertEquals(member, stored.suggestedByUserId)
            }
        }

        "a failing place lookup is not the member's error, and suggest and report fail closed without the limiter" {
            runBlocking {
                val member = dataSource.insertVenueUser()
                val broken =
                    object : PlaceSearchProvider {
                        override val attribution: String? = null

                        override suspend fun search(
                            query: String,
                            sessionToken: String?,
                            limit: Int,
                        ): List<PlaceCandidate> = emptyList()

                        override suspend fun resolve(
                            placeId: String,
                            sessionToken: String?,
                        ): PlaceCandidate? = throw IllegalStateException("directory down")
                    }
                val brokenService = VenueFixture(dataSource, placeSearchProvider = broken).service
                assertFailsWith<IllegalStateException> {
                    brokenService.suggest(member, SuggestTonightVenueRequestDto(name = "Club Eden", cityPlaceId = "dir:43.65000,-79.38000", kind = "swinger_club"))
                }

                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val fixture = VenueFixture(dataSource)
                fixture.rateLimits.down = true
                assertFailsWith<IllegalStateException> {
                    fixture.service.suggest(member, SuggestTonightVenueRequestDto(name = "Club Eden", cityPlaceId = "dir:43.65000,-79.38000", kind = "swinger_club"))
                }
                val venue = dataSource.insertVenue("Club Z", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                assertFailsWith<IllegalStateException> { fixture.service.reportClosed(member, ReportTonightVenueClosedRequestDto(venue.toString())) }
                // Listing stays up.
                fixture.service.nearby(member, TonightVenueNearbyRequestDto())
            }
        }

        "the database backstop holds suggestions to five a day even without the limiter" {
            runBlocking {
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val fixture = VenueFixture(dataSource, rateLimited = false)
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
            }
        }

        "closure reports: per-member tokens, by the day, flag at three, swept after 90 days, erased with the account" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                val venue = dataSource.insertVenue("Club Z", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                val other = dataSource.insertVenue("Club Y", 43.66, -79.39, TonightVenueRules.STATUS_ACTIVE)
                val members = List(3) { dataSource.insertVenueUser() }

                // Tokens are per member and per venue.
                assertNotEquals(fixture.tokens.reporterToken(members[0], venue), fixture.tokens.reporterToken(members[0], other))
                assertNotEquals(fixture.tokens.reporterToken(members[0], venue), fixture.tokens.reporterToken(members[1], venue))

                fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(venue.toString()))
                fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(venue.toString()))
                fixture.service.reportClosed(members[1], ReportTonightVenueClosedRequestDto(venue.toString()))
                assertEquals(2, fixture.repository.byId(venue)?.closedReportCount)
                assertNull(fixture.repository.byId(venue)?.closureFlaggedAt)
                assertTrue(dataSource.closureReportsAreByTheDay(venue))

                fixture.service.reportClosed(members[2], ReportTonightVenueClosedRequestDto(venue.toString()))
                val flagged = assertNotNull(fixture.repository.byId(venue))
                assertEquals(3, flagged.closedReportCount)
                assertNotNull(flagged.closureFlaggedAt)
                assertEquals(TonightVenueRules.STATUS_ACTIVE, flagged.status)
                assertTrue(fixture.flaggedIds().contains(venue.toString()))

                // Account deletion recomputes the member's token per venue and drops their report.
                fixture.service.reportClosed(members[0], ReportTonightVenueClosedRequestDto(other.toString()))
                dataSource.connection.use { it.eraseTonightVenueDataOf(members[0], fixture.tokens) }
                assertEquals(2, fixture.repository.byId(venue)?.closedReportCount)
                assertEquals(0, fixture.repository.byId(other)?.closedReportCount)
                assertFalse(dataSource.closureTokens(venue).contains(fixture.tokens.reporterToken(members[0], venue)))

                // Reports older than 90 days are swept and the count follows.
                dataSource.ageClosureReports(venue, Instant.now().minus(91, ChronoUnit.DAYS))
                assertEquals(2, fixture.service.purgeStaleClosureReports())
                assertEquals(0, fixture.repository.byId(venue)?.closedReportCount)
                assertTrue(dataSource.closureTokens(venue).isEmpty())

                // Only active venues can be reported.
                val pending = dataSource.insertVenue("Club P", 43.66, -79.39, TonightVenueRules.STATUS_PENDING_REVIEW)
                assertEquals(
                    "TONIGHT_VENUE_NOT_FOUND",
                    assertFailsWith<TonightSessionException> { fixture.service.reportClosed(members[1], ReportTonightVenueClosedRequestDto(pending.toString())) }.code,
                )

                // A decision deletes the tokens and writes an audit row.
                fixture.service.reportClosed(members[1], ReportTonightVenueClosedRequestDto(venue.toString()))
                fixture.moderation.close(venue.toString(), "ops-2", "confirmed closed")
                assertTrue(dataSource.closureTokens(venue).isEmpty())
                assertEquals(1, dataSource.auditCount("tonight_venue.close", venue, "ops-2"))
            }
        }

        "admin decisions need a reason and a public-business confirmation, write audit rows, and drop the suggester's text" {
            runBlocking {
                val fixture = VenueFixture(dataSource)
                dataSource.insertCity("Toronto", "CA", 43.65, -79.38)
                val member = dataSource.insertVenueUser()
                val withText =
                    SuggestTonightVenueRequestDto(
                        name = "Club One",
                        cityPlaceId = "dir:43.65000,-79.38000",
                        kind = "sauna_club",
                        website = "https://clubone.example.com",
                        osmUrl = "https://www.openstreetmap.org/node/42",
                        note = "Opens at nine",
                    )
                val first = fixture.service.suggest(member, withText)
                val second = fixture.service.suggest(member, withText.copy(name = "Club Two", kind = "party_venue"))

                assertEquals(
                    "MODERATION_REASON_REQUIRED",
                    assertFailsWith<ModerationException> {
                        fixture.moderation.approveSuggestion(first.suggestionId, approveBody(), "ops-1", " ")
                    }.code,
                )
                assertEquals(
                    "TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED",
                    assertFailsWith<ModerationException> {
                        fixture.moderation.approveSuggestion(first.suggestionId, approveBody(confirmed = false), "ops-1", "looks fine")
                    }.code,
                )
                assertEquals(
                    "TONIGHT_VENUE_SUGGESTION_NOT_FOUND",
                    assertFailsWith<ModerationException> {
                        fixture.moderation.approveSuggestion(UUID.randomUUID().toString(), approveBody(), "ops-1", "x")
                    }.code,
                )

                val approved = fixture.moderation.approveSuggestion(first.suggestionId, approveBody(), "ops-1", "verified website")
                assertEquals("approved", approved.suggestion.status)
                val venue = assertNotNull(approved.venue)
                assertEquals("active", venue.status)
                assertEquals("pynapli", venue.source)
                assertEquals("Club One", venue.name)
                assertEquals("sauna_club", venue.kind)
                assertEquals("Toronto", venue.cityName)
                val decided = assertNotNull(fixture.repository.suggestionById(UUID.fromString(first.suggestionId)))
                assertNull(decided.suggestedByUserId)
                assertNull(decided.note)
                assertNull(decided.website)
                assertNull(decided.osmUrl)
                assertEquals(1, dataSource.auditCount("tonight_venue_suggestion.approve", UUID.fromString(first.suggestionId), "ops-1"))

                fixture.moderation.rejectSuggestion(second.suggestionId, "ops-1", "private party")
                val rejected = assertNotNull(fixture.repository.suggestionById(UUID.fromString(second.suggestionId)))
                assertNull(rejected.suggestedByUserId)
                assertNull(rejected.note)
                assertEquals(1, dataSource.auditCount("tonight_venue_suggestion.reject", UUID.fromString(second.suggestionId), "ops-1"))
                assertEquals(
                    "TONIGHT_VENUE_SUGGESTION_NOT_PENDING",
                    assertFailsWith<ModerationException> { fixture.moderation.rejectSuggestion(second.suggestionId, "ops-1", "again") }.code,
                )

                // Venue approval needs the confirmation too.
                val pendingVenue = dataSource.insertVenue("Club Pending", 43.66, -79.39, TonightVenueRules.STATUS_PENDING_REVIEW)
                assertEquals(
                    "TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED",
                    assertFailsWith<ModerationException> { fixture.moderation.approve(pendingVenue.toString(), null, "ops-1", "ok") }.code,
                )

                // Close, reopen; rejecting an active venue is a conflict.
                val venueId = UUID.fromString(venue.id)
                assertEquals("closed", fixture.moderation.close(venue.id, "ops-1", "closed for good").status)
                assertEquals("active", fixture.moderation.reopen(venue.id, "ops-1", "reopened").status)
                assertEquals("TONIGHT_VENUE_STATE_CONFLICT", assertFailsWith<ModerationException> { fixture.moderation.reject(venue.id, "ops-1", "nope") }.code)
                assertEquals("TONIGHT_VENUE_NOT_FOUND", assertFailsWith<ModerationException> { fixture.moderation.close(UUID.randomUUID().toString(), "ops-1", "x") }.code)
                assertEquals(1, dataSource.auditCount("tonight_venue.close", venueId, "ops-1"))
                assertEquals(1, dataSource.auditCount("tonight_venue.reopen", venueId, "ops-1"))

                // Account deletion drops a member's still-pending suggestion.
                val third = fixture.service.suggest(member, withText.copy(name = "Club Three"))
                dataSource.connection.use { it.eraseTonightVenueDataOf(member, fixture.tokens) }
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

private fun approveBody(confirmed: Boolean = true): AdminTonightVenueSuggestionApproveRequestDto = AdminTonightVenueSuggestionApproveRequestDto(latitude = 43.66, longitude = -79.39, confirmedPublicBusiness = confirmed)

internal class VenueFixture(
    dataSource: DataSource,
    placeSearchProvider: PlaceSearchProvider = DirectoryPlaceSearchProvider(JdbcTravelPlaceRepository(dataSource)),
    rateLimited: Boolean = true,
) {
    val repository = JdbcTonightVenueRepository(dataSource)
    val rateLimits = CountingRateLimitRepository()
    val tokens = TonightVenueReportTokens("test-venue-report-key")
    val service =
        TonightVenueService(
            repository = repository,
            placeSearchProvider = placeSearchProvider,
            reportTokens = tokens,
            rateLimitService = if (rateLimited) RateLimitService(rateLimits) else null,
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

    suspend fun approve(id: UUID) {
        moderation.approve(id.toString(), AdminTonightVenueApproveRequestDto(confirmedPublicBusiness = true), "ops-1", "checked")
    }

    suspend fun flaggedIds(): List<String> = moderation.list(null, "true", "200").items.map { it.id }

    suspend fun osmVenue(
        osmType: String,
        osmId: Long,
    ): TonightVenueRecord =
        repository
            .list(status = null, flaggedOnly = false, after = null, limit = 200)
            .single { it.osmType == osmType && it.osmId == osmId }
}

internal fun DataSource.insertVenueUser(): UUID {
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

internal fun DataSource.insertCity(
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

internal fun DataSource.insertVenue(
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

private fun DataSource.setClosureFlag(
    venueId: UUID,
    at: Instant,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE tonight_venues SET closure_flagged_at = ? WHERE id = ?").use { statement ->
            statement.setTimestamp(1, Timestamp.from(at))
            statement.setObject(2, venueId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.ageClosureReports(
    venueId: UUID,
    at: Instant,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE tonight_venue_closure_reports SET created_at = ? WHERE venue_id = ?").use { statement ->
            statement.setTimestamp(1, Timestamp.from(at))
            statement.setObject(2, venueId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.closureReportsAreByTheDay(venueId: UUID): Boolean =
    connection.use { connection ->
        connection
            .prepareStatement(
                "SELECT bool_and(created_at = date_trunc('day', created_at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') FROM tonight_venue_closure_reports WHERE venue_id = ?",
            ).use { statement ->
                statement.setObject(1, venueId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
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
    actorId: String,
): Int =
    connection.use { connection ->
        connection
            .prepareStatement("SELECT count(*) FROM admin_audit_log WHERE action = ? AND target_id = ? AND admin_actor_id = ?")
            .use { statement ->
                statement.setString(1, action)
                statement.setObject(2, targetId)
                statement.setString(3, actorId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
    }
